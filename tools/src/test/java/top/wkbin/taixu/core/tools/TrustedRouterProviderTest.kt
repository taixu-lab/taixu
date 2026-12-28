package top.wkbin.taixu.core.tools

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class TrustedRouterProviderTest {
    private val provider = Json.parseToJsonElement(File("src/main/assets/agent_providers.json").readText())
        .jsonObject.getValue("providers")
        .let { Json.decodeFromJsonElement<List<AgentProviderDefinition>>(it) }
        .single { it.id == "trustedrouter" }
    private val server = MockWebServer()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `preset points at the public endpoints`() {
        assertEquals(ProviderGroup.AGGREGATOR, provider.group)
        assertEquals(ProviderProtocol.OPENAI, provider.protocol)
        assertEquals("https://api.trustedrouter.com/v1", provider.baseUrl)
        assertEquals("https://api.trustedrouter.com/v1/models?output_modalities=text&view=compact", provider.modelsUrl)
        assertEquals(listOf("trustedrouter/auto"), provider.recommendedModels)
    }

    @Test
    fun `live list keeps chat models only`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[
                    {"id":"trustedrouter/auto","context_length":1050000,"pricing":{"prompt":"0.0000001"},"trustedrouter":{"provider":"trustedrouter"}},
                    {"id":"anthropic/claude-sonnet-4.6","context_length":1000000,"top_provider":{"max_completion_tokens":null}},
                    {"id":"google/gemini-3-pro-image"},
                    {"id":"openai/text-embedding-3-small"}
                ]}""",
            ),
        )

        val models = AgentModelDiscovery(OkHttpClient()).discover(provider, server.url("/v1").toString(), "sk-tr-test")

        assertEquals(listOf("anthropic/claude-sonnet-4.6", "trustedrouter/auto"), models)
        val request = server.takeRequest()
        assertEquals("/v1/models", request.path)
        assertEquals("Bearer sk-tr-test", request.getHeader("Authorization"))
    }
}
