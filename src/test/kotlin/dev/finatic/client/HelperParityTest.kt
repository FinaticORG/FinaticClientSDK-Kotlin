package dev.finatic.client

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelperParityTest {
    private val server = MockWebServer()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private fun client(maxRetries: Int = 0, env: Environment? = null) =
        FinaticClient(server.baseUrl(), env, maxRetries).apply { setSession("s") }

    // errors

    @Test fun fieldFromErrorField() {
        server.enqueue(json("""{"error":{"type":"validation_error","code":"bad","message":"m","field":"symbol"},"trace_id":"t"}""", 400))
        val e = assertFailsWith<FinaticApiException> { client().positions(ACCT).toList() }
        assertEquals("symbol", e.field)
        assertEquals("validation_error", e.category)
        assertEquals("t", e.traceId)
    }

    @Test fun fieldFromDetailsThenFieldsThenDetailLoc() {
        assertEquals("a", extractErrorField(mapOf("details" to mapOf("field" to "a")), null))
        assertEquals("b", extractErrorField(mapOf("fields" to listOf(mapOf("path" to "b"))), null))
        assertEquals("body.qty", extractErrorField(null, mapOf("detail" to listOf(mapOf("loc" to listOf("body", "qty"))))))
        assertNull(extractErrorField(mapOf("code" to "x"), null))
    }

    @Test fun unprocessableDetailLoc() {
        server.enqueue(json("""{"detail":[{"loc":["query","limit"],"msg":"bad"}]}""", 422))
        val e = assertFailsWith<FinaticApiException> { client().positions(ACCT).toList() }
        assertEquals(422, e.statusCode)
        assertEquals("query.limit", e.field)
    }

    @Test fun retryAfterCarried() {
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "7").body("slow").build())
        val e = assertFailsWith<FinaticApiException> { client().positions(ACCT).toList() }
        assertEquals(Duration.ofSeconds(7), e.retryAfter)
    }

    @Test fun networkFailureIsTyped() {
        val url = java.net.ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        val e = assertFailsWith<FinaticApiException> {
            FinaticClient(url, maxRetries = 0).apply { setSession("s") }.positions(ACCT).toList()
        }
        assertEquals(0, e.statusCode)
        assertEquals("network_error", e.code)
    }

    // environment

    @Test fun explicitEnvironmentSentAndExposed() {
        server.enqueue(json(envelope("[]")))
        val c = client(env = Environment.SANDBOX)
        c.positions(ACCT).toList()
        assertEquals(Environment.SANDBOX, c.environment)
        assertEquals("sandbox", server.takeRequest().headers["X-Finatic-Environment"])
    }

    @Test fun sandboxTokenPrefixDetected() {
        server.enqueue(json(envelope("""{"session_id":"s1","company_id":"c","status":"active","user_id":"u","expires_at":"2026-12-12T13:00:00Z"}""")))
        server.enqueue(json(envelope("[]")))
        val c = FinaticClient(server.baseUrl(), maxRetries = 0)
        assertNull(c.environment)
        c.startSession("fntc_sandbox_abc")
        assertEquals(Environment.SANDBOX, c.environment)
        c.positions(ACCT).toList()
        server.takeRequest()
        assertEquals("sandbox", server.takeRequest().headers["X-Finatic-Environment"])
    }

    @Test fun explicitLiveBeatsSandboxPrefixAndLiveTokenStaysUnset() {
        server.enqueue(json(envelope("""{"session_id":"s1","company_id":"c","status":"active","user_id":"u","expires_at":"2026-12-12T13:00:00Z"}""")))
        val c = FinaticClient(server.baseUrl(), Environment.LIVE, 0)
        c.startSession("fntc_sandbox_abc")
        assertEquals(Environment.LIVE, c.environment)
        server.enqueue(json(envelope("""{"session_id":"s1","company_id":"c","status":"active","user_id":"u","expires_at":"2026-12-12T13:00:00Z"}""")))
        val d = FinaticClient(server.baseUrl(), maxRetries = 0)
        d.startSession("ott_live")
        assertNull(d.environment)
    }

    // pagination (generic closures)

    @Test fun offsetStopsWhenNotAdvancing() {
        var calls = 0
        val rows = Pages.byOffset { _ ->
            calls++
            Pages.Page(listOf(calls), mapOf("has_more" to true, "next_offset" to 0))
        }.toList()
        assertEquals(listOf(1), rows)
    }

    @Test fun errorMidwaySurfaces() {
        var calls = 0
        val seq = Pages.byToken<Int> { _ ->
            calls++
            if (calls == 2) Pages.page(mapOf("code" to "boom", "message" to "m"), "tr", null, null)
            else Pages.Page(listOf(1), mapOf("has_more" to true, "next_page_token" to "n$calls"))
        }
        val it = seq.iterator()
        assertEquals(1, it.next())
        val e = assertFailsWith<FinaticApiException> { it.next() }
        assertEquals("boom", e.code)
    }

    // idempotency

    @Test fun cancelOrderSendsKeyAndRetriesOn503() {
        val ok = envelope("""{"action":"CANCEL","accepted":true,"order":{"orderId":"o1","accountId":"$ACCT","status":"canceled"}}""")
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(json(ok))
        val c = FinaticClient(server.baseUrl(), null, 1, base = okhttp3.OkHttpClient.Builder().build()).apply { setSession("s") }
        c.cancelOrder(ACCT, "o1", "key-1")
        assertEquals("key-1", server.takeRequest().headers["Idempotency-Key"])
        assertEquals("key-1", server.takeRequest().headers["Idempotency-Key"])
    }

    @Test fun emptyKeyRejectedLocally() {
        assertFailsWith<IllegalArgumentException> { client().cancelOrder(ACCT, "o1", "") }
        assertEquals(0, server.requestCount)
    }

    @Test fun newKeyIsUnique() {
        assertTrue(newIdempotencyKey() != newIdempotencyKey())
    }
}
