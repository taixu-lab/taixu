package top.wkbin.taixu.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wkbin.taixu.harness.core.TurnOutcome

class LeakedToolCallDetectorTest {

    @Test
    fun `detects common leaked markers with known tool names`() {
        assertEquals("read", LeakedToolCallDetector.find("""<|tool_call|> read {"path":"a.kt"}"""))
        assertEquals("base", LeakedToolCallDetector.find("""<|call|>{"name":"base","command":"ls"}"""))
        assertEquals("write", LeakedToolCallDetector.find("""[TOOL_CALLS] [{"name":"write","arguments":{}}]"""))
        assertEquals("search_web", LeakedToolCallDetector.find("""functions.search_web({"query":"kotlin"})"""))
        assertEquals(
            "edit",
            LeakedToolCallDetector.find("```json\n{\"name\":\"edit\",\"arguments\":{\"path\":\"a.kt\"}}\n```"),
        )
        assertEquals("fetch_url", LeakedToolCallDetector.find("tool_call: fetch_url https://example.com"))
    }

    @Test
    fun `ignores ordinary prose discussing markers or unrelated words`() {
        assertNull(LeakedToolCallDetector.find("请先 read 一下这个文件，再决定下一步操作。"))
        assertNull(LeakedToolCallDetector.find("网关有时会漏出 <tool_call> 标签，这是协议层的问题。"))
        assertNull(LeakedToolCallDetector.find("I asked you to read the doc before seeing <tool_call> unknown_tool."))
        assertNull(LeakedToolCallDetector.find("```json\n{\"name\":\"user\",\"arguments\":{}}\n```"))
    }

    @Test
    fun `turn runner retries leaked tool call once then succeeds`() = runBlocking {
        val runner = TurnRunner(ProviderResponseNormalizer(Json { ignoreUnknownKeys = true }))
        var calls = 0
        var retryPrompt: String? = null
        val outcome = runner.run(
            toolsEnabled = true,
            callProvider = {
                calls++
                if (calls == 1) {
                    TurnProviderOutcome.Success(
                        ChatResult(content = null, toolCalls = emptyList()),
                        "<|tool_call|> read {\"path\":\"README.md\"}",
                    )
                } else {
                    TurnProviderOutcome.Success(
                        ChatResult(content = "已整理完成", toolCalls = emptyList()),
                        "已整理完成",
                    )
                }
            },
            persistAssistant = {},
            consumeFollowUps = { 0 },
            enforceToolLimit = { list, _ -> list },
            executeTools = { _, _ -> true },
            onLeakedToolCallRetry = { _, prompt -> retryPrompt = prompt },
        )
        assertEquals(TurnOutcome.Complete, outcome)
        assertEquals(2, calls)
        assertNotNull(retryPrompt)
        assertTrue(retryPrompt!!.contains("read"))
    }

    @Test
    fun `turn runner fails closed when leaked tool call persists after single retry`() = runBlocking {
        val runner = TurnRunner(ProviderResponseNormalizer(Json { ignoreUnknownKeys = true }))
        var calls = 0
        var retryCount = 0
        val outcome = runner.run(
            toolsEnabled = true,
            callProvider = {
                calls++
                TurnProviderOutcome.Success(
                    ChatResult(content = null, toolCalls = emptyList()),
                    "<|tool_call|> base ls",
                )
            },
            persistAssistant = {},
            consumeFollowUps = { 0 },
            enforceToolLimit = { list, _ -> list },
            executeTools = { _, _ -> false },
            onLeakedToolCallRetry = { _, _ -> retryCount++ },
        )
        assertTrue(outcome is TurnOutcome.Failed)
        assertEquals(2, calls)
        assertEquals(1, retryCount)
        assertFalse((outcome as TurnOutcome.Failed).message.isBlank())
    }
}
