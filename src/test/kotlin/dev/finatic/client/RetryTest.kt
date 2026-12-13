package dev.finatic.client

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetryTest {
    private val server = MockWebServer()
    private val slept = mutableListOf<Long>()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private fun client(maxRetries: Int = 3, now: Long = 0) = OkHttpClient.Builder()
        .addInterceptor(FinaticRetryInterceptor(maxRetries, sleep = { slept += it }, random = { 0.5 }, now = { now }))
        .build()

    private fun status(code: Int, retryAfter: String? = null) =
        MockResponse.Builder().code(code).apply { retryAfter?.let { addHeader("Retry-After", it) } }.build()

    private fun get(c: OkHttpClient = client()) =
        c.newCall(Request.Builder().url(server.url("/x")).build()).execute().use { it.code }

    @Test fun retriesGetOnRetryableStatuses() {
        for (code in listOf(429, 502, 503, 504)) {
            slept.clear()
            server.enqueue(status(code)); server.enqueue(status(code)); server.enqueue(status(200))
            assertEquals(200, get())
            assertEquals(listOf(250L, 500L), slept, "full jitter for $code")
        }
    }

    @Test fun otherStatusesNotRetried() {
        server.enqueue(status(500))
        assertEquals(500, get())
        assertEquals(1, server.requestCount)
    }

    @Test fun writesRetriedOnlyWithIdempotencyKey() {
        server.enqueue(status(503))
        val post = Request.Builder().url(server.url("/o")).post("""{"a":1}""".toRequestBody())
        assertEquals(503, client().newCall(post.build()).execute().use { it.code })
        assertEquals(1, server.requestCount)

        server.enqueue(status(503)); server.enqueue(status(200))
        assertEquals(200, client().newCall(post.header("Idempotency-Key", "k1").build()).execute().use { it.code })
        server.takeRequest()
        assertEquals("""{"a":1}""", server.takeRequest().body!!.utf8())
        assertEquals("""{"a":1}""", server.takeRequest().body!!.utf8(), "body replayed on retry")

        server.enqueue(status(503))
        val blank = Request.Builder().url(server.url("/d")).delete().header("Idempotency-Key", "  ").build()
        assertEquals(503, client().newCall(blank).execute().use { it.code })
    }

    @Test fun honorsRetryAfter() {
        server.enqueue(status(429, "2")); server.enqueue(status(200))
        assertEquals(200, get())
        assertEquals(listOf(2000L), slept)
        slept.clear()
        server.enqueue(status(429, "61"))
        assertEquals(429, get(), "Retry-After over 60s returns the response")
        assertTrue(slept.isEmpty())
    }

    @Test fun parseRetryAfterHttpDate() {
        val at = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }.parse("Sat, 12 Dec 2026 15:00:05 GMT").time
        assertEquals(5000L, FinaticRetry.parseRetryAfter("Sat, 12 Dec 2026 15:00:05 GMT", at - 5000))
        assertNull(FinaticRetry.parseRetryAfter("soon"))
        assertNull(FinaticRetry.parseRetryAfter(null))
    }

    @Test fun maxRetriesAndDisable() {
        repeat(5) { server.enqueue(status(503)) }
        assertEquals(503, get())
        assertEquals(4, server.requestCount, "1 + 3 attempts")
        server.enqueue(status(503))
        assertEquals(503, get(client(maxRetries = 0)))
        assertEquals(5, server.requestCount)
    }

    @Test fun retriesConnectionErrors() {
        val port = ServerSocket(0).use { it.localPort }
        val req = Request.Builder().url("http://127.0.0.1:$port/").build()
        assertFailsWith<IOException> { client(maxRetries = 2).newCall(req).execute() }
        assertEquals(2, slept.size)
    }

    @Test fun backoffCapAndPolicy() {
        assertTrue(FinaticRetry.backoffDelayMillis(10) { 0.999999 } <= FinaticRetry.MAX_BACKOFF_MS)
        assertFalse(FinaticRetry.isRetryableRequest("POST", okhttp3.Headers.headersOf()))
        assertTrue(FinaticRetry.isRetryableRequest("GET", okhttp3.Headers.headersOf()))
    }
}
