package top.wkbin.taixu.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import top.wkbin.taixu.harness.diagnostics.PromptCacheBoundary

class ResponsesPromptCacheKeyTest {

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `responsesPromptCacheKey stays within 64 chars and hashes long or unsafe keys`() {
        assertNull(responsesPromptCacheKey(null))
        assertNull(responsesPromptCacheKey("   "))

        val shortKey = responsesPromptCacheKey("session-123")
        assertEquals("taixu:session-123", shortKey)
        assertTrue(shortKey!!.length <= 64)

        val longKey = responsesPromptCacheKey("会话-" + "x".repeat(120))
        assertTrue(longKey!!.startsWith("taixu:"))
        assertTrue(longKey.length <= 64)
        assertEquals(longKey, responsesPromptCacheKey("会话-" + "x".repeat(120)))
    }

    @Test
    fun `provider transport injects prompt_cache_key and strips dynamic boundary marker`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"object":"response","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}""",
            ),
        )
        val transport = ProviderTransport(OkHttpClient(), json)
        val model = ModelConfig(
            name = "测试",
            provider = "OpenAI",
            model = "gpt-5",
            baseUrl = server.url("/v1").toString().removeSuffix("/"),
            apiKey = "sk-test",
            responseApiEnabled = true,
        )

        transport.chat(
            model = model,
            messages = listOf(
                ApiMessage(
                    role = "system",
                    content = "静态规则${PromptCacheBoundary.DYNAMIC_MARKER}动态尾巴",
                ),
                ApiMessage(role = "user", content = "你好"),
            ),
            sessionKey = "sess-abc-42",
        )

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("taixu:sess-abc-42", body["prompt_cache_key"]?.jsonPrimitive?.content)
        val instructions = body["instructions"]?.jsonPrimitive?.content.orEmpty()
        assertFalse(instructions.contains(PromptCacheBoundary.DYNAMIC_MARKER))
        assertTrue(instructions.contains("静态规则"))
        assertTrue(instructions.contains("动态尾巴"))
    }

    @Test
    fun `chat completions strips dynamic boundary marker from system messages`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""))
        val transport = ProviderTransport(OkHttpClient(), json)
        val model = ModelConfig(
            name = "测试",
            provider = "OpenAI",
            model = "gpt-4o",
            baseUrl = server.url("/v1").toString().removeSuffix("/"),
            apiKey = "sk-test",
            responseApiEnabled = false,
        )

        transport.chat(
            model = model,
            messages = listOf(
                ApiMessage(role = "system", content = "head${PromptCacheBoundary.DYNAMIC_MARKER}tail"),
                ApiMessage(role = "user", content = "hi"),
            ),
            sessionKey = "sess-chat-1",
        )

        val raw = server.takeRequest().body.readUtf8()
        assertFalse(raw.contains(PromptCacheBoundary.DYNAMIC_MARKER))
        assertTrue(raw.contains("head\\n\\ntail"))
    }
}
