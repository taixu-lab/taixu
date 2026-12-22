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

    private fun extractCsrf(html: String): String =
        Regex("""name="csrf_token" value="([^"]+)"""").find(html)!!.groupValues[1]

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

        // Consent HTML (zh) with anti-clickjacking headers + CSRF token
        val consent = oauth.handle(
            RemoteHttpRequest(
                method = "GET",
                path = RemoteOAuthServer.AUTHORIZE,
                source = "relay|attacker",
                headers = mapOf("Accept-Language" to "zh-CN"),
                query = "client_id=$clientId&redirect_uri=https://claude.ai/callback&response_type=code&code_challenge=$challenge&code_challenge_method=S256&state=xyz",
            ),
        )!!
        assertEquals(200, consent.status)
        assertEquals("DENY", consent.headers["X-Frame-Options"])
        assertTrue(consent.headers["Content-Security-Policy"]!!.contains("frame-ancestors 'none'"))
        val consentHtml = consent.body.toString(Charsets.UTF_8)
        assertTrue(consentHtml.contains("no-referrer"))
        assertTrue(consentHtml.contains("Claude Web"))
        val fetchCsrf = { src: String ->
            extractCsrf(
                oauth.handle(
                    RemoteHttpRequest(
                        method = "GET", path = RemoteOAuthServer.AUTHORIZE, source = src,
                        query = "client_id=$clientId&redirect_uri=https://claude.ai/callback&response_type=code&code_challenge=$challenge&code_challenge_method=S256&state=xyz",
                    ),
                )!!.body.toString(Charsets.UTF_8),
            )
        }

        // Missing CSRF token is rejected with 403 and does not count as lockout failure.
        val noCsrf = formBody(
            "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
            "response_type" to "code", "code_challenge" to challenge,
            "code_challenge_method" to "S256", "action" to "allow", "code" to "000000",
        )
        assertEquals(403, oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, source = "relay|attacker", body = noCsrf))!!.status)

        // Wrong code lockout after 2 failures for attacker bucket only (victim unaffected).
        val wrongBody = { csrf: String ->
            formBody(
                "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
                "response_type" to "code", "code_challenge" to challenge,
                "code_challenge_method" to "S256", "csrf_token" to csrf,
                "action" to "allow", "code" to "000000",
            )
        }
        assertEquals(400, oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, source = "relay|attacker", body = wrongBody(fetchCsrf("relay|attacker"))))!!.status)
        assertEquals(400, oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, source = "relay|attacker", body = wrongBody(fetchCsrf("relay|attacker"))))!!.status)
        val lockedResp = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.AUTHORIZE, source = "relay|attacker",
                body = formBody(
                    "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code", "code_challenge" to challenge,
                    "code_challenge_method" to "S256", "csrf_token" to fetchCsrf("relay|attacker"),
                    "action" to "allow", "code" to oauth.code.value,
                ),
            ),
        )!!
        assertEquals(400, lockedResp.status)

        // Victim source is NOT locked out by attacker!
        val oldPhoneCode = oauth.code.value
        val approveResp = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.AUTHORIZE, source = "relay|victim",
                body = formBody(
                    "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code", "code_challenge" to challenge,
                    "code_challenge_method" to "S256", "csrf_token" to fetchCsrf("relay|victim"),
                    "state" to "xyz", "action" to "allow", "code" to oldPhoneCode,
                ),
            ),
        )!!
        assertEquals(302, approveResp.status)
        assertNotEquals(oldPhoneCode, oauth.code.value)
        val redirectParams = queryParams(approveResp.headers["Location"]!!)
        assertEquals("xyz", redirectParams["state"])
        assertEquals("https://taixu.example.com", redirectParams["iss"])
        val authCode = redirectParams["code"]!!

        // Omitting redirect_uri in /oauth/token must fail with 400 invalid_grant.
        val missingRedirect = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.TOKEN,
                body = formBody("grant_type" to "authorization_code", "client_id" to clientId, "code" to authCode, "code_verifier" to verifier),
            ),
        )!!
        assertEquals(400, missingRedirect.status)

        // Bad PKCE verifier rejected (needs fresh code since missingRedirect consumed authCode)
        val approveBadPkce = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.AUTHORIZE, source = "relay|victim",
                body = formBody(
                    "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code", "code_challenge" to challenge,
                    "code_challenge_method" to "S256", "csrf_token" to fetchCsrf("relay|victim"),
                    "action" to "allow", "code" to oauth.code.value,
                ),
            ),
        )!!
        val codeBadPkce = queryParams(approveBadPkce.headers["Location"]!!)["code"]!!
        val badToken = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.TOKEN,
                body = formBody(
                    "grant_type" to "authorization_code", "client_id" to clientId,
                    "code" to codeBadPkce, "redirect_uri" to "https://claude.ai/callback",
                    "code_verifier" to "wrong-verifier-".repeat(4),
                ),
            ),
        )!!
        assertEquals(400, badToken.status)

        // Fresh auth code + valid verifier succeeds
        val approve2 = oauth.handle(
            RemoteHttpRequest(
                "POST", RemoteOAuthServer.AUTHORIZE, source = "relay|victim",
                body = formBody(
                    "client_id" to clientId, "redirect_uri" to "https://claude.ai/callback",
                    "response_type" to "code", "code_challenge" to challenge,
                    "code_challenge_method" to "S256", "csrf_token" to fetchCsrf("relay|victim"),
                    "action" to "allow", "code" to oauth.code.value,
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

    @Test
    fun `persist failures propagate on revoke and roll back token issuance`() {
        var failSave = false
        val oauth = RemoteOAuthServer(
            issuer = { "https://taixu.example.com" },
            save = { if (failSave) error("disk full") },
        )
        val reg = oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.REGISTER, body = """{"redirect_uris":["https://claude.ai/cb"]}""".toByteArray()))!!
        val cid = Json.parseToJsonElement(reg.body.toString(Charsets.UTF_8)).jsonObject["client_id"]!!.jsonPrimitive.content
        val verifier = "w".repeat(48)
        val challenge = RemoteOAuthServer.pkceS256(verifier)
        val csrf = extractCsrf(oauth.handle(RemoteHttpRequest("GET", RemoteOAuthServer.AUTHORIZE, query = "client_id=$cid&redirect_uri=https://claude.ai/cb&response_type=code&code_challenge=$challenge&code_challenge_method=S256"))!!.body.toString(Charsets.UTF_8))
        val authCode = queryParams(oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.AUTHORIZE, body = formBody("client_id" to cid, "redirect_uri" to "https://claude.ai/cb", "response_type" to "code", "code_challenge" to challenge, "code_challenge_method" to "S256", "csrf_token" to csrf, "action" to "allow", "code" to oauth.code.value)))!!.headers["Location"]!!)["code"]!!

        failSave = true
        var threwToken = false
        try {
            oauth.handle(RemoteHttpRequest("POST", RemoteOAuthServer.TOKEN, body = formBody("grant_type" to "authorization_code", "client_id" to cid, "code" to authCode, "redirect_uri" to "https://claude.ai/cb", "code_verifier" to verifier)))
        } catch (_: IllegalStateException) {
            threwToken = true
        }
        assertTrue(threwToken)
        assertTrue(oauth.clients.value.isEmpty())

        var threwRevoke = false
        try { oauth.revokeAll() } catch (_: IllegalStateException) { threwRevoke = true }
        assertTrue(threwRevoke)
    }
}
