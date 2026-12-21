package top.wkbin.taixu.harness.remote

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteOAuthServerTest {

    private fun formBody(vararg pairs: Pair<String, String>): ByteArray =
        pairs.joinToString("&") { (k, v) -> "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}" }
            .toByteArray(Charsets.UTF_8)

    private fun queryParams(location: String): Map<String, String> =
        URI(location).rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { part ->
            val eq = part.indexOf('=')
            URLDecoder.decode(part.substring(0, eq), "UTF-8") to URLDecoder.decode(part.substring(eq + 1), "UTF-8")
        }

    @Test
    fun `full oauth 2_1 pkce flow rotation lockout and gateway router integration`() = runBlocking {
        var now = 1_000_000L
        var persisted: String? = null
        val oauth = RemoteOAuthServer(
            issuer = { "https://taixu.example.com" },
            resourcePath = "/mcp",
            load = { persisted },
            save = { persisted = it },
            clock = { now },
            maxFailures = 2,
            lockMs = 60_000L,
        )

        // Metadata endpoints
        val prm = oauth.handle(RemoteHttpRequest("GET", RemoteOAuthServer.RESOURCE_METADATA))!!
        assertEquals(200, prm.status)
        assertTrue(prm.body.toString(Charsets.UTF_8).contains("https://taixu.example.com/mcp"))

        val asm = oauth.handle(RemoteHttpRequest("GET", RemoteOAuthServer.SERVER_METADATA))!!
        assertEquals(200, asm.status)
        assertTrue(asm.body.toString(Charsets.UTF_8).contains("S256"))

        // Reject insecure redirect URI
        val badReg = oauth.handle(
            RemoteHttpRequest(
                method = "POST",
                path = RemoteOAuthServer.REGISTER,
                body = """{"redirect_uris":["http://evil.example.com/cb"]}""".toByteArray(),
            ),
        )!!
        assertEquals(400, badReg.status)

        // Register valid client
        val reg = oauth.handle(
            RemoteHttpRequest(
                method = "POST",
                path = RemoteOAuthServer.REGISTER,
                body = """{"client_name":"Claude Web","redirect_uris":["https://claude.ai/callback"]}""".toByteArray(),
            ),
        )!!
        assertEquals(201, reg.status)
        val clientId = Json.parseToJsonElement(reg.body.toString(Charsets.UTF_8))
            .jsonObject["client_id"]!!.jsonPrimitive.content

        val verifier = "v".repeat(48)
        val challenge = RemoteOAuthServer.pkceS256(verifier)

        // Consent HTML (zh)
        val consent = oauth.handle(
            RemoteHttpRequest(
                method = "GET",
                path = RemoteOAuthServer.AUTHORIZE,
                headers = mapOf("Accept-Language" to "zh-CN"),
                query = "client_id=$clientId&redirect_uri=https://claude.ai/callback&response_type=code&code_challenge=$challenge&code_challenge_method=S256&state=xyz",
            ),
        )!!
        assertEquals(200, consent.status)
        val consentHtml = consent.body.toString(Charsets.UTF_8)
        assertTrue(consentHtml.contains("no-referrer"))
        assertTrue(consentHtml.contains("Claude Web"))

        // Wrong code lockout after 2 failures
        val wrongBody = formBody(
            "client_id" to clientId,
            "redirect_uri" to "https://claude.ai/callback",
            "response_type" to "code",
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "action" to "allow",
            "code" to "000000",
        )
        assertEquals(400, oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, body = wrongBody))!!.status)
        assertEquals(400, oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, body = wrongBody))!!.status)
        val lockedResp = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.AUTHORIZE,
                body = formBody(
                    "client_id" to clientId,
                    "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code",
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                    "action" to "allow",
                    "code" to oauth.code.value,
                ),
            ),
        )!!
        assertEquals(400, lockedResp.status)

        // Advance past lockout and approve with current code
        now += 61_000L
        val oldPhoneCode = oauth.code.value
        val approveResp = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.AUTHORIZE,
                body = formBody(
                    "client_id" to clientId,
                    "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code",
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                    "state" to "xyz",
                    "action" to "allow",
                    "code" to oldPhoneCode,
                ),
            ),
        )!!
        assertEquals(302, approveResp.status)
        assertNotEquals(oldPhoneCode, oauth.code.value)
        val redirectParams = queryParams(approveResp.headers["Location"]!!)
        assertEquals("xyz", redirectParams["state"])
        assertEquals("https://taixu.example.com", redirectParams["iss"])
        val authCode = redirectParams["code"]!!

        // Bad PKCE verifier rejected
        val badToken = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.TOKEN,
                body = formBody(
                    "grant_type" to "authorization_code",
                    "client_id" to clientId,
                    "code" to authCode,
                    "redirect_uri" to "https://claude.ai/callback",
                    "code_verifier" to "wrong-verifier-".repeat(4),
                ),
            ),
        )!!
        assertEquals(400, badToken.status)

        // Fresh auth code + valid verifier succeeds
        val approve2 = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.AUTHORIZE,
                body = formBody(
                    "client_id" to clientId,
                    "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code",
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                    "action" to "allow",
                    "code" to oauth.code.value,
                ),
            ),
        )!!
        val code2 = queryParams(approve2.headers["Location"]!!)["code"]!!
        val tokenResp = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.TOKEN,
                body = formBody(
                    "grant_type" to "authorization_code",
                    "client_id" to clientId,
                    "code" to code2,
                    "redirect_uri" to "https://claude.ai/callback",
                    "code_verifier" to verifier,
                ),
            ),
        )!!
        assertEquals(200, tokenResp.status)
        val tokenJson = Json.parseToJsonElement(tokenResp.body.toString(Charsets.UTF_8)).jsonObject
        val accessToken = tokenJson["access_token"]!!.jsonPrimitive.content
        val refreshToken = tokenJson["refresh_token"]!!.jsonPrimitive.content
        assertNotNull(persisted)
        assertFalse(persisted!!.contains(accessToken)) // Only SHA-256 hash persisted

        // Gateway router accepts OAuth bearer token & rejects unknown token with resource_metadata
        val router = RemoteGatewayRouter(
            oauth = oauth,
            staticTokenProvider = { "static-secret" },
            mcpHandler = { body, _ -> """{"echo":$body}""" },
        )
        val unauth = router.route(RemoteHttpRequest("POST", "/mcp", body = "{}".toByteArray()))
        assertEquals(401, unauth.status)
        assertTrue(unauth.headers["WWW-Authenticate"]!!.contains(RemoteOAuthServer.RESOURCE_METADATA))

        val okMcp = router.route(
            RemoteHttpRequest(
                method = "POST",
                path = "/mcp",
                headers = mapOf("Authorization" to "Bearer $accessToken"),
                body = """{"jsonrpc":"2.0","id":1}""".toByteArray(),
            ),
        )
        assertEquals(200, okMcp.status)

        // Refresh token rotates and invalidates old refresh token
        val refreshed = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.TOKEN,
                body = formBody("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken),
            ),
        )!!
        assertEquals(200, refreshed.status)
        val replayRefresh = oauth.handle(
            RemoteHttpRequest(
                "POST",
                RemoteOAuthServer.TOKEN,
                body = formBody("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refreshToken),
            ),
        )!!
        assertEquals(400, replayRefresh.status)

        // Revoke all clears approved clients
        oauth.revokeAll()
        assertTrue(oauth.clients.value.isEmpty())
        assertNull(oauth.clientFor(accessToken))
    }
}
