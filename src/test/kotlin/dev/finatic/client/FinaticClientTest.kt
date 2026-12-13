package dev.finatic.client

import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.decodeBase64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FinaticClientTest {
    private val server = MockWebServer()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private fun startBody(userId: String?) = envelope(
        """{"session_id":"sess_1","company_id":"co_1","status":"active","expires_at":"2026-12-12T13:00:00Z"${userId?.let { ",\"user_id\":\"$it\"" } ?: ""}}"""
    )

    @Test fun startSessionSendsTokenAndHeaders() {
        server.enqueue(json(startBody("user_1")))
        val client = FinaticClient(server.baseUrl(), environment = Environment.SANDBOX, maxRetries = 0)
        val s = client.startSession("ott_1", "user_1")
        assertEquals("sess_1", s.sessionId)
        assertTrue(s.authenticated)
        assertEquals("user_1", s.userId)
        assertEquals("sess_1", client.sessionId)
        val req = server.takeRequest()
        assertEquals("/api/v1/session/start", req.url.encodedPath)
        assertEquals("ott_1", req.headers["One-Time-Token"])
        assertEquals(FinaticSdk.HEADER_VALUE, req.headers[FinaticSdk.HEADER_NAME])
        assertEquals(FinaticSdk.HEADER_VALUE, req.headers["User-Agent"])
        assertEquals("sandbox", req.headers["X-Finatic-Environment"])
        assertNull(req.headers["x-api-key"])
        assertTrue(req.body!!.utf8().contains("user_1"))
    }

    @Test fun portalOnlySessionIsNotAuthenticated() {
        server.enqueue(json(startBody(null)))
        val s = FinaticClient(server.baseUrl()).startSession("ott_1")
        assertFalse(s.authenticated)
        assertNull(s.userId)
    }

    @Test fun sessionIdAndStableUserAgentOnLaterCalls() {
        server.enqueue(json(startBody(null)))
        server.enqueue(json(envelope("""[{"accountId":"a1"}]""")))
        val client = FinaticClient(server.baseUrl(), userAgent = "MyApp/1.0 (Android 15)")
        client.startSession("ott_1")
        client.accounts.listAccounts()
        server.takeRequest()
        val req = server.takeRequest()
        assertEquals("sess_1", req.headers["x-session-id"])
        assertEquals("MyApp/1.0 (Android 15)", req.headers["User-Agent"])
        assertEquals(FinaticSdk.HEADER_VALUE, req.headers[FinaticSdk.HEADER_NAME])
    }

    @Test fun portalUrlAppliesOptions() {
        val client = FinaticClient(server.baseUrl())
        assertFailsWith<IllegalStateException> { client.getPortalUrl() }
        client.setSession("sess_1")
        server.enqueue(json(envelope("""{"portal_url":"https://connect.finatic.dev/portal/tok?x=1"}""")))
        val url = client.getPortalUrl(
            PortalOptions(
                theme = "default", brokers = listOf("alpaca"), kind = "broker",
                assetClasses = listOf("equity", "crypto", "equity"), capabilities = listOf("trading"),
                stage = listOf("production", "beta"), email = "a@b.co", mode = "dark",
            )
        ).toHttpUrl()
        val req = server.takeRequest()
        assertEquals("sess_1", req.headers["x-session-id"])
        assertEquals("sess_1", req.headers["session-id"])
        val expected = mapOf(
            "x" to "1", "theme" to "default", "type" to "broker", "asset_classes" to "equity,crypto",
            "functional_capabilities" to "trading", "stage" to "production,beta", "email" to "a@b.co", "mode" to "dark",
        )
        expected.forEach { (k, v) -> assertEquals(v, url.queryParameter(k), k) }
        assertEquals("""["alpaca"]""", url.queryParameter("brokers")!!.decodeBase64()!!.utf8())
    }

    @Test fun customThemeAndInvalidUrl() {
        val url = PortalUrls.build("https://connect.finatic.dev/p", PortalOptions(customTheme = mapOf("primary" to "#000"))).toHttpUrl()
        assertEquals("custom", url.queryParameter("theme"))
        assertEquals("""{"primary":"#000"}""", url.queryParameter("themeObject")!!.decodeBase64()!!.utf8())
        assertFailsWith<IllegalArgumentException> { PortalUrls.build("not a url", PortalOptions()) }
    }

    @Test fun sessionUser() {
        val client = FinaticClient(server.baseUrl())
        client.setSession("sess_1")
        server.enqueue(json(envelope("""{"user_id":"user_9","company_id":"co_1","session_id":"sess_1"}""")))
        assertEquals("user_9", client.getSessionUser())
        assertEquals("/api/v1/session/sess_1/user", server.takeRequest().url.encodedPath)
    }

    @Test fun apiErrorsAreTyped() {
        server.enqueue(json("""{"error":{"message":"token expired","code":"invalid_token"},"trace_id":"tr_1"}""", 401))
        val e = assertFailsWith<FinaticApiException> { FinaticClient(server.baseUrl()).startSession("ott_x") }
        assertEquals(401, e.statusCode)
        assertEquals("invalid_token", e.code)
        assertEquals("tr_1", e.traceId)
        assertTrue(e.message!!.contains("invalid_token") && e.message!!.contains("401"))
    }

    @Test fun serverErrorWithoutEnvelope() {
        server.enqueue(json("oops", 500))
        val client = FinaticClient(server.baseUrl(), maxRetries = 0)
        client.setSession("s")
        val e = assertFailsWith<FinaticApiException> { client.positions(ACCT).toList() }
        assertEquals(500, e.statusCode)
    }

    @Test fun blankTokenRejected() {
        assertFailsWith<IllegalArgumentException> { FinaticClient(server.baseUrl()).startSession(" ") }
    }
}
