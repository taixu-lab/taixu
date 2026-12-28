package top.wkbin.taixu.core.network

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrustedRouterAppTitleTest {
    private var sent: Request? = null

    /** 使用应用真实的客户端，由末尾的拦截器直接应答，不访问网络。 */
    private val client = HttpClientProvider().create().newBuilder().addInterceptor { chain ->
        sent = chain.request()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("{}".toResponseBody()).build()
    }.build()

    private fun titleFor(url: String, configured: String? = null): String? {
        val request = Request.Builder().url(url).apply { configured?.let { header("X-Title", it) } }.build()
        client.newCall(request).execute().close()
        return sent!!.header("X-Title")
    }

    @Test
    fun `trustedrouter requests name the app`() {
        assertEquals("TaiXu", titleFor("https://api.trustedrouter.com/v1/models"))
        assertEquals("TaiXu", titleFor("https://api.trustedrouter.com/v1/chat/completions"))
    }

    @Test
    fun `a custom title wins`() {
        assertEquals("Mine", titleFor("https://api.trustedrouter.com/v1/models", configured = "Mine"))
    }

    @Test
    fun `other hosts never get the title`() {
        assertNull(titleFor("https://openrouter.ai/api/v1/models"))
        assertNull(titleFor("https://api.trustedrouter.com.example.org/v1/models"))
    }
}
