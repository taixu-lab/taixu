package top.wkbin.taixu.harness

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedRouterReasoningTest {
    private fun model(id: String, provider: String = "TrustedRouter", baseUrl: String = "https://api.trustedrouter.com/v1") =
        ModelConfig("test", provider, id, baseUrl, "sk-tr-test")

    /** 网关上的 Gemini / GLM / 豆包模型也用 reasoning_effort，而不是各厂商的直连字段。 */
    @Test
    fun `every model uses reasoning_effort`() {
        for (id in listOf("google/gemini-3.5-flash", "z-ai/glm-5.2", "bytedance/doubao-seed-1.6", "anthropic/claude-sonnet-4.6")) {
            val enabled = model(id).copy(reasoningMode = ReasoningMode.ENABLED, reasoningEffort = ReasoningEffort.LOW)
            assertEquals(mapOf("reasoning_effort" to JsonPrimitive("low")), ReasoningAdapter.openAiFields(enabled))
            val disabled = model(id).copy(reasoningMode = ReasoningMode.DISABLED)
            assertEquals(mapOf("reasoning_effort" to JsonPrimitive("none")), ReasoningAdapter.openAiFields(disabled))
            assertTrue(ReasoningAdapter.openAiFields(model(id)).isEmpty())
            assertTrue(ReasoningAdapter.capabilities(model(id)).supportsEffort)
        }
    }

    @Test
    fun `the address or the provider name is enough`() {
        val byAddress = model("google/gemini-3.5-flash", provider = "OpenAI 兼容接口")
        val byName = model("google/gemini-3.5-flash", baseUrl = "https://proxy.example.com/v1")
        for (config in listOf(byAddress, byName)) {
            val fields = ReasoningAdapter.openAiFields(config.copy(reasoningMode = ReasoningMode.DISABLED))
            assertEquals(setOf("reasoning_effort"), fields.keys)
        }
    }

    @Test
    fun `openrouter keeps its own field`() {
        val config = model("anthropic/claude-sonnet-4.6", "OpenRouter", "https://openrouter.ai/api/v1")
        assertEquals(setOf("reasoning"), ReasoningAdapter.openAiFields(config.copy(reasoningMode = ReasoningMode.DISABLED)).keys)
    }

    @Test
    fun `unknown model falls back to the gateway window`() {
        assertEquals(128_000, ModelContextWindows.resolve("unknown-model-xyz", "TrustedRouter"))
    }
}
