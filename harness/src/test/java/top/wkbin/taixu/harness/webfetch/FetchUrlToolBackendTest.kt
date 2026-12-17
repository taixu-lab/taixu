package top.wkbin.taixu.harness.webfetch

import java.nio.charset.StandardCharsets
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchUrlToolBackendTest {

    @Test
    fun `extracts html markdown and paginates cached snapshot without extra network calls`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val bodyParagraph = "TaiXu runtime pagination verification paragraph. ".repeat(60)
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody(
                        "<html><head><title>TaiXu Docs</title><style>.hidden{}</style></head>" +
                            "<body><h1>Header</h1><p>$bodyParagraph</p><script>secret()</script></body></html>",
                    ),
            )
            val store = WebDocumentSnapshotStore()
            val backend = FetchUrlToolBackend(OkHttpClient(), store)
            val url = server.url("/docs").toString()

            val page1 = backend.execute(
                FetchUrlToolRequest(
                    args = buildJsonObject {
                        put("url", url)
                        put("max_chars", 1000)
                    },
                    sessionId = "s1",
                ),
            )
            assertTrue(page1.first)
            assertTrue(page1.second.contains("title: TaiXu Docs"))
            assertTrue(page1.second.contains("# Header"))
            assertFalse(page1.second.contains("secret()"))
            assertTrue(page1.second.contains("has_more: true"))
            assertEquals(1, server.requestCount)

            val docId = Regex("document_id: (doc_[a-f0-9]+)").find(page1.second)?.groupValues?.get(1)
            val nextOffset = Regex("next_offset_chars: (\\d+)").find(page1.second)?.groupValues?.get(1)?.toInt()
            assertNotNull(docId)
            assertNotNull(nextOffset)

            val page2 = backend.execute(
                FetchUrlToolRequest(
                    args = buildJsonObject {
                        put("document_id", docId!!)
                        put("offset_chars", nextOffset!!)
                        put("max_chars", 1000)
                    },
                    sessionId = "s1",
                ),
            )
            assertTrue(page2.first)
            assertTrue(page2.second.contains("offset_chars: $nextOffset"))
            assertEquals("pagination read must hit cache, not network", 1, server.requestCount)
        }
    }

    @Test
    fun `evicts oldest snapshot past session cap and reports WEB_DOCUMENT_EXPIRED`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = WebDocumentSnapshotStore(maxDocsPerSession = 2)
            val backend = FetchUrlToolBackend(OkHttpClient(), store)
            repeat(3) { idx ->
                server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("doc-$idx"))
            }

            val r1 = backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/1").toString()) }, "s1"))
            val doc1 = Regex("document_id: (doc_[a-f0-9]+)").find(r1.second)!!.groupValues[1]
            backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/2").toString()) }, "s1"))
            backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/3").toString()) }, "s1"))

            val expired = backend.execute(
                FetchUrlToolRequest(buildJsonObject { put("document_id", doc1); put("offset_chars", 0) }, "s1"),
            )
            assertFalse(expired.first)
            assertTrue(expired.second.contains(WebDocumentSnapshotStore.ERROR_WEB_DOCUMENT_EXPIRED))
        }
    }

    @Test
    fun `marks large response over 2 MiB as source_truncated`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val bigPayload = ByteArray(2 * 1024 * 1024 + 4096) { 'A'.code.toByte() }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/plain")
                    .setBody(String(bigPayload, StandardCharsets.US_ASCII)),
            )
            val backend = FetchUrlToolBackend(OkHttpClient(), WebDocumentSnapshotStore())
            val res = backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/big").toString()) }, "s1"))
            assertTrue(res.first)
            assertTrue(res.second.contains("source_truncated: true"))
        }
    }

    @Test
    fun `blocks redirect loops past 5 hops and rejects cloud metadata hosts`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(6) {
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop"))
            }
            val backend = FetchUrlToolBackend(OkHttpClient(), WebDocumentSnapshotStore())
            val loopRes = backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/loop").toString()) }, "s1"))
            assertFalse(loopRes.first)
            assertTrue(loopRes.second.contains("重定向次数超过上限"))

            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://169.254.169.254/latest/meta-data/"))
            val ssrfRedirect = backend.execute(FetchUrlToolRequest(buildJsonObject { put("url", server.url("/ssrf").toString()) }, "s1"))
            assertFalse(ssrfRedirect.first)
            assertTrue(ssrfRedirect.second.contains("169.254.169.254"))
        }
    }
}
