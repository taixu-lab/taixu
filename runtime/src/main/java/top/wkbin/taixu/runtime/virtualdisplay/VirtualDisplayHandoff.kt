package top.wkbin.taixu.runtime.virtualdisplay

import top.wkbin.taixu.core.model.ExecutionMode
import top.wkbin.taixu.runtime.privilege.PrivilegeManager

/**
 * 虚拟屏 -> 主屏原位交接（对齐 Eta `present_to_user`）：
 * 1. 先通过 [VirtualDisplayGuard] 确认虚拟屏仍然存活；
 * 2. 解析当前虚拟屏承载的应用包名，尝试把任务无缝切回主屏（`displayId=0`）；
 * 3. 可选立即销毁并释放虚拟屏，让用户在真机主屏继续后续支付/验证/发送等敏感步骤。
 */
object VirtualDisplayHandoff {

    suspend fun presentToUser(
        coordinator: VirtualDisplayCoordinator,
        privilegeManager: PrivilegeManager? = null,
        sessionId: String = VirtualDisplayCoordinator.DEFAULT_SESSION_ID,
        targetPackage: String? = null,
        releaseDisplay: Boolean = true,
    ): Result<String> {
        val displayId = VirtualDisplayGuard.requireLiveVirtualDisplay(coordinator, sessionId)
            .getOrElse { return Result.failure(it) }

        val pkg = targetPackage?.trim()?.takeIf { it.isNotEmpty() }
            ?: coordinator.resolveForegroundAppPackage(sessionId)

        val migratedViaRootTask = if (pkg != null && privilegeManager != null) {
            tryMoveRootTaskToDefaultDisplay(privilegeManager, displayId, pkg)
        } else {
            false
        }

        val movedPackage = if (migratedViaRootTask && pkg != null) {
            pkg
        } else {
            coordinator.bringCurrentAppToMainDisplay(sessionId).getOrElse { err ->
                if (pkg == null) return Result.failure(err)
                return Result.failure(err)
            }
        }

        if (releaseDisplay) {
            coordinator.closeSession(sessionId)
            TwinPhonePresence.unpinMini()
        }

        return Result.success(
            buildString {
                append("已将应用「$movedPackage」交接至主屏前台")
                if (migratedViaRootTask) append("（原位任务栈迁移 display=$displayId -> 0）")
                if (releaseDisplay) append("，并释放虚拟屏 session=$sessionId")
                append("。请用户直接在主屏继续操作。")
            },
        )
    }

    private suspend fun tryMoveRootTaskToDefaultDisplay(
        privilegeManager: PrivilegeManager,
        displayId: Int,
        packageName: String,
    ): Boolean {
        val info = privilegeManager.getPrivilegeInfo()
        if (info.mode == ExecutionMode.PROOT || !info.modeActive) return false
        val safePkg = packageName.replace("'", "")
        val taskProbe = privilegeManager.executeShellCommand(
            "dumpsys activity activities | grep -E 'Task\\{|topActivity=.*$safePkg|mDisplayId=$displayId' | head -n 40",
        )
        if (!taskProbe.success || taskProbe.stdout.isBlank()) return false
        val taskId = parseTaskIdForDisplay(taskProbe.stdout, displayId, safePkg) ?: return false
        val move = privilegeManager.executeShellCommand("am display move-stack $taskId 0")
        return move.success
    }

    internal fun parseTaskIdForDisplay(dumpsysOutput: String, displayId: Int, packageName: String): Int? {
        val taskIdRegex = Regex("""Task\{[0-9a-fA-F]+\s+#(\d+)""")
        val lines = dumpsysOutput.lines()
        for (i in lines.indices) {
            val match = taskIdRegex.find(lines[i]) ?: continue
            val window = lines.subList(i, minOf(lines.size, i + 8)).joinToString("\n")
            if (window.contains(packageName) || window.contains("display#$displayId") || window.contains("mDisplayId=$displayId")) {
                return match.groupValues[1].toIntOrNull()
            }
        }
        return null
    }
}
