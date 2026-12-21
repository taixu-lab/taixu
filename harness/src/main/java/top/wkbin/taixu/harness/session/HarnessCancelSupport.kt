package top.wkbin.taixu.harness.session

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.wkbin.taixu.core.common.logging.AppLogger
import top.wkbin.taixu.core.database.HarnessSessionRepository
import top.wkbin.taixu.harness.ApiMessage
import top.wkbin.taixu.harness.AssistantText
import top.wkbin.taixu.harness.HarnessMessage
import top.wkbin.taixu.core.model.SessionRunState
import top.wkbin.taixu.harness.ProviderClient
import top.wkbin.taixu.harness.StopSummaryGenerator
import top.wkbin.taixu.harness.StopSummaryInput
import top.wkbin.taixu.harness.ToolCallMode
import top.wkbin.taixu.harness.UserMessage
import top.wkbin.taixu.harness.operation.OperationCoordinator
import top.wkbin.taixu.harness.projection.SessionMessageProjector
import top.wkbin.taixu.harness.projection.SessionStateMirrors
import top.wkbin.taixu.harness.task.AgentStateMachine

/**
 * 取消收尾与异步 `StopSummary` 发布辅助（自 `HarnessLoop.kt` 抽出，保持主循环紧凑）。
 *
 * 1. 先在 `NonCancellable` 中完成悬空工具修复、任务状态置取消、操作日志收口与 UI 立刻回 IDLE；
 * 2. 若为用户主动停止且本轮产生过工具操作或半截草稿，在进程级 [scope] 中异步生成简洁交代，
 *    校验会话末尾未漂移后作为普通 `AssistantText` 落库，供用户阅读及下一轮「继续」承接上下文。
 */
internal class HarnessCancelSupport(
    private val scope: CoroutineScope,
    private val sessionDao: HarnessSessionRepository,
    private val providerClient: ProviderClient,
    private val messageStore: SessionTreeStore,
    private val messageProjector: SessionMessageProjector,
    private val operationCoordinator: OperationCoordinator,
    private val agentTaskStateMachine: AgentStateMachine,
    private val stateMirrors: SessionStateMirrors,
    private val logger: AppLogger,
    private val tombstonedSessions: Set<String>,
) {
    suspend fun settleCancellation(
        sessId: String,
        taskId: String?,
        userInitiated: Boolean,
        repairDanglingToolCalls: suspend () -> Unit,
        isSessionBusy: () -> Boolean,
    ) {
        withContext(NonCancellable) {
            repairDanglingToolCalls()
            taskId?.let { agentTaskStateMachine.markCancelled(it) }
            operationCoordinator.finish(sessId, "aborted", details = "cancelled")
        }
        logger.logAgent(
            sessId,
            "Cancelled",
            if (userInitiated) "本次运行被用户主动停止" else "本次运行被系统取消（非用户停止）",
        )
        logger.i("Harness loop cancelled for session $sessId")
        stateMirrors.setRunState(sessId, SessionRunState.IDLE)
        if (!userInitiated || sessId in tombstonedSessions) return

        val snapshot = messageProjector.messagesFlow(sessId).value
        val input = buildInput(snapshot) ?: return
        if (!StopSummaryGenerator.worthSummarizing(input)) return
        val expectedTailId = snapshot.lastOrNull()?.id
        scope.launch {
            publishStopSummary(sessId, input, expectedTailId, isSessionBusy)
        }
    }

    private suspend fun publishStopSummary(
        sessId: String,
        input: StopSummaryInput,
        expectedTailId: String?,
        isSessionBusy: () -> Boolean,
    ) {
        val summaryText = runCatching {
            val binding = runCatching { sessionDao.findById(sessId) }.getOrNull()
            val model = runCatching {
                providerClient.resolveConfigured(binding?.modelId, binding?.modelVariant)
            }.getOrNull()?.copy(
                pureChatMode = true,
                toolCallMode = ToolCallMode.DISABLED,
                maxTokens = 512,
            )
            StopSummaryGenerator.summarize(
                input = input,
                callModel = model?.let { target ->
                    { sys, usr ->
                        providerClient.chat(
                            target,
                            listOf(
                                ApiMessage(role = "system", content = sys),
                                ApiMessage(role = "user", content = usr),
                            ),
                        ).content
                    }
                },
            )
        }.getOrElse { StopSummaryGenerator.buildPlainSummary(input) }

        if (sessId in tombstonedSessions || isSessionBusy()) return
        val currentTailId = messageProjector.messagesFlow(sessId).value.lastOrNull()?.id
        if (currentTailId != expectedTailId) return
        val note = AssistantText(
            id = UUID.randomUUID().toString(),
            createdAt = System.currentTimeMillis(),
            text = summaryText,
        )
        runCatching {
            messageStore.append(sessId, note)
            messageProjector.publishPersisted(sessId, note)
        }.onFailure { err ->
            logger.w("Failed to publish stop summary for $sessId: ${err.message}")
        }
    }

    private fun buildInput(messages: List<HarnessMessage>): StopSummaryInput? {
        val lastUserIdx = messages.indexOfLast { it is UserMessage }
        if (lastUserIdx < 0) return null
        val goal = (messages[lastUserIdx] as UserMessage).text
        val roundMessages = messages.subList(lastUserIdx + 1, messages.size)
        val partialDraft = (roundMessages.lastOrNull() as? AssistantText)?.text?.takeIf { it.isNotBlank() }
        return StopSummaryInput(goal = goal, roundMessages = roundMessages, partialDraft = partialDraft)
    }
}
