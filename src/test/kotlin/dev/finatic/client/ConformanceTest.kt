package dev.finatic.client

import com.squareup.moshi.Moshi
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Shared cross-SDK conformance vectors (src/test/resources/conformance directory, byte-identical in
 * every SDK; source: FinaticORG/.github sdk-conformance/). A failure here is a behaviour difference
 * from the other SDKs: fix the SDK, never the vector.
 */

@Suppress("UNCHECKED_CAST")
private fun load(name: String): Map<String, Any?> {
    val text = ConformanceTest::class.java.getResource("/conformance/$name")!!.readText()
    return Moshi.Builder().build().adapter(Any::class.java).fromJson(text) as Map<String, Any?>
}

@Suppress("UNCHECKED_CAST")
private fun Any?.map() = this as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
private fun Any?.list() = this as List<Any?>

private fun Any?.int() = (this as Number).toInt()

private val jsonAdapter = Moshi.Builder().build().adapter(Any::class.java)

private fun toJson(v: Any?): String = jsonAdapter.toJson(v)

private fun parseJson(s: String): Any? = jsonAdapter.fromJson(s)

private class ConfScheduler : RealtimeScheduler {
    class Timer(var at: Long, val period: Long?, val task: () -> Unit, var cancelled: Boolean = false)
    var now = 0L
    val timers = mutableListOf<Timer>()
    val scheduledDelays = mutableListOf<Long>()
    override fun post(task: () -> Unit) = task()
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        scheduledDelays += delayMs
        val t = Timer(now + delayMs, null, task); timers += t; return { t.cancelled = true }
    }
    override fun every(periodMs: Long, task: () -> Unit): () -> Unit {
        val t = Timer(now + periodMs, periodMs, task); timers += t; return { t.cancelled = true }
    }
    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = timers.filter { !it.cancelled && it.at <= end }.minByOrNull { it.at } ?: break
            now = next.at
            if (next.period != null) next.at += next.period else timers.remove(next)
            next.task()
        }
        now = end
    }
}

private class ConfSocket(val url: String, val listener: RealtimeSocketListener) : RealtimeSocket {
    val sent = mutableListOf<String>()
    val auth = mutableListOf<String>()
    override fun send(text: String) { if (text.contains("\"type\":\"auth\"")) auth += text else sent += text }
    override fun close(code: Int) {}
    fun recv(frame: Any?) = listener.onMessage(toJson(frame))
}

private class Harness(private val failTickets: Int? = null) {
    val sched = ConfScheduler()
    val sockets = mutableListOf<ConfSocket>()
    var tickets = 0
    val client = RealtimeClient(
        getTicket = {
            tickets++
            failTickets?.let { throw FinaticApiException(it, null, "ticket", null, emptyMap()) }
            RealtimeTicket("tk$tickets", "wss://rt.example/ws", "x")
        },
        socketFactory = { url, l -> ConfSocket(url, l).also { sockets += it } },
        scheduler = sched,
        ticketExecutor = Executor { it.run() },
        random = { 1.0 },
    )
}

class ConformanceTest {
    // portal URL

    private val portal = load("portal-url.json")

    private fun portalOptions(o: Map<String, Any?>) = PortalOptions(
        theme = o["theme"] as String?,
        customTheme = o["custom_theme"] as Map<String, Any?>?,
        brokers = o["brokers"] as List<String>?,
        kind = o["kind"] as String?,
        assetClasses = o["asset_classes"] as List<String>?,
        assetTypes = o["asset_types"] as List<String>?,
        capabilities = o["capabilities"] as List<String>?,
        stage = o["stage"] as List<String>?,
        email = o["email"] as String?,
        mode = o["mode"] as String?,
    )

    @TestFactory fun portalUrl(): List<DynamicTest> = portal["cases"].list().map { c ->
        val case = c.map()
        dynamicTest(case["name"] as String) {
            val url = PortalUrls.build(case["base_url"] as String, portalOptions(case["options"].map())).toHttpUrl()
            val expect = case["expect"].map()
            fun param(k: String) = url.queryParameterValues(k).lastOrNull()
            for ((k, v) in expect["params"].map()) assertEquals(v, param(k), k)
            for (k in (expect["absent"] as? List<*>).orEmpty()) assertNull(param(k as String), k)
            for ((k, v) in expect["preserved"]?.map().orEmpty()) assertEquals(v, param(k), k)
            expect["brokers_json"]?.let {
                assertEquals(it, parseJson(String(Base64.getDecoder().decode(param("brokers")!!))))
            }
            expect["theme_object_json"]?.let {
                assertEquals(it, parseJson(String(Base64.getDecoder().decode(param("themeObject")!!))))
            }
        }
    }

    @TestFactory fun portalUrlRejectsInvalidBase(): List<DynamicTest> = portal["invalid_base_urls"].list().map { c ->
        val case = c.map()
        dynamicTest(case["name"] as String) {
            assertFailsWith<IllegalArgumentException> { PortalUrls.build(case["base_url"] as String, PortalOptions()) }
        }
    }

    // errors

    @TestFactory fun errorNormalization(): List<DynamicTest> = load("errors.json")["cases"].list().map { c ->
        val case = c.map()
        dynamicTest(case["name"] as String) {
            @Suppress("UNCHECKED_CAST")
            val headers = (case["headers"] as Map<String, String>?).orEmpty().mapValues { listOf(it.value) }
            val e = httpException(case["status"].int(), toJson(case["body"]), headers, RuntimeException("http"))
            val actual = mapOf(
                "category" to e.category, "code" to e.code, "status" to e.statusCode,
                "field" to e.field, "trace_id" to e.traceId, "retryable" to e.retryable,
            )
            for ((k, v) in case["expect"].map()) {
                if (k == "message") assertTrue(e.apiMessage.contains(v as String), "message: ${e.apiMessage}")
                else assertEquals(if (v is Number) v.toInt() else v, actual[k], k)
            }
        }
    }

    // retry and idempotency

    private val retry = load("retry.json")

    @TestFactory fun retryConstants(): List<DynamicTest> = listOf(dynamicTest("constants") {
        val c = retry["constants"].map()
        assertEquals(c["max_retries_default"].int(), FinaticRetry.DEFAULT_MAX_RETRIES)
        assertEquals(c["base_delay_ms"].int().toLong(), FinaticRetry.BASE_DELAY_MS)
        assertEquals(c["max_backoff_ms"].int().toLong(), FinaticRetry.MAX_BACKOFF_MS)
        assertEquals(c["retry_after_max_ms"].int().toLong(), FinaticRetry.RETRY_AFTER_MAX_MS)
        assertEquals(c["retryable_statuses"].list().map { it.int() }.toSet(), FinaticRetry.RETRYABLE_STATUSES)
    })

    @TestFactory fun retryableRequests(): List<DynamicTest> = retry["retryable_requests"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["method"]} ${case["headers"]}") {
            @Suppress("UNCHECKED_CAST")
            val headers = (case["headers"] as Map<String, String>).toHeaders()
            assertEquals(case["expect"], FinaticRetry.isRetryableRequest(case["method"] as String, headers))
        }
    }

    @TestFactory fun retryableStatuses(): List<DynamicTest> = retry["retryable_statuses"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["status"]}") {
            assertEquals(case["expect"], case["status"].int() in FinaticRetry.RETRYABLE_STATUSES)
        }
    }

    @TestFactory fun retryAfter(): List<DynamicTest> = retry["retry_after"].list().map { c ->
        val case = c.map()
        dynamicTest("value=${case["value"]}") {
            val now = Instant.parse(retry["now_utc"] as String).toEpochMilli()
            val got = FinaticRetry.parseRetryAfter(case["value"] as String?, now)
            val expected = (case["expect_ms"] as Number?)?.toLong()
            assertEquals(expected, got)
        }
    }

    @TestFactory fun backoff(): List<DynamicTest> = retry["backoff"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["attempt"]}-${case["random"]}") {
            val r = (case["random"] as Number).toDouble()
            assertEquals(case["expect_ms"].int().toLong(), FinaticRetry.backoffDelayMillis(case["attempt"].int()) { r })
        }
    }

    @TestFactory fun idempotency(): List<DynamicTest> = listOf(dynamicTest("keys") {
        val rules = retry["idempotency"].map()
        assertEquals(true, rules["blank_key_rejected"])
        val client = FinaticClient("http://127.0.0.1:1", null, 0).apply { setSession("s") }
        for (blank in listOf("", "   ")) {
            assertFailsWith<IllegalArgumentException> { client.placeOrder(ACCT, mapOf("a" to 1), blank) }
            assertFailsWith<IllegalArgumentException> { client.modifyOrder(ACCT, "o1", mapOf("a" to 1), blank) }
            assertFailsWith<IllegalArgumentException> { client.cancelOrder(ACCT, "o1", blank) }
        }
        val pattern = Regex(rules["generated_key_pattern"] as String)
        val keys = (1..50).map { newIdempotencyKey() }
        assertEquals(50, keys.toSet().size)
        assertTrue(keys.all { pattern.matches(it) })
    })

    // pagination

    private val pagination = load("pagination.json")

    // Each case drives the generic Pages helper with scripted pages. A walk that ends on a page with
    // has_more true and no usable cursor (missing, empty or repeated token; missing or non-advancing
    // offset) is, per the vector, a stop. Kotlin throws PAGINATION_STALLED there instead (COV15-16: a
    // truncated listing must never look complete); rows and cursors still match the vector exactly.
    @TestFactory fun pagination(): List<DynamicTest> = pagination["cases"].list().map { c ->
        c.map().let { case ->
            dynamicTest(case["name"] as String) {
                val offsetMode = case["mode"] == "offset"
                val pages = case["pages"].list().map { it.map() }
                val expect = case["expect"].map()
                val cursors = mutableListOf<Any?>()
                var fetched = 0
                fun fetch(cursor: Any?): Pages.Page<Any?> {
                    cursors += cursor
                    assertTrue(fetched < pages.size, "the walk fetched past the scripted pages")
                    val page = pages[fetched++]
                    @Suppress("UNCHECKED_CAST")
                    return Pages.page(
                        page["error"] as Map<String, Any?>?, "trace_1",
                        page["rows"] as List<Any?>?, page["meta"] as Map<String, Any?>?,
                    )
                }
                val rows = mutableListOf<Any?>()
                var failure: FinaticApiException? = null
                try {
                    val seq = if (offsetMode) {
                        Pages.byOffset { offset -> fetch(if (offset == 0) null else offset) }
                    } else {
                        Pages.byToken { token -> fetch(token) }
                    }
                    for (row in seq) rows += row
                } catch (e: FinaticApiException) {
                    failure = e
                }
                assertEquals(expect["rows"].list(), rows)
                assertEquals(
                    expect["fetch_cursors"].list().map { if (it is Number) it.toInt() else it },
                    cursors,
                )
                val lastMeta = pages[fetched - 1]["meta"]?.map()
                when {
                    expect["error_code"] != null -> assertEquals(expect["error_code"], failure?.code)
                    lastMeta?.get("has_more") == true -> assertEquals(Pages.PAGINATION_STALLED, failure?.code)
                    else -> assertNull(failure)
                }
            }
        }
    }

    // realtime

    private val realtime = load("realtime.json")

    @TestFactory fun realtimeConstants(): List<DynamicTest> = listOf(dynamicTest("constants") {
        val c = realtime["constants"].map()
        assertEquals(c["ping_interval_ms"].int().toLong(), RealtimeClient.PING_INTERVAL_MS)
        assertEquals(c["max_missed_pongs"].int(), RealtimeClient.MAX_MISSED_PONGS)
        assertEquals(c["backoff_base_ms"].int().toLong(), RealtimeClient.BACKOFF_BASE_MS)
        assertEquals(c["backoff_max_ms"].int().toLong(), RealtimeClient.BACKOFF_MAX_MS)
        assertEquals(c["dedupe_capacity"].int(), RealtimeClient.DEDUPE_CAPACITY)
        val h = Harness()
        h.client.subscribe { }
        // The ticket now travels in the first auth message; the vector parameter stays for the deprecated legacy path.
        assertTrue(!h.sockets[0].url.contains("${c["ticket_query_parameter"]}="))
        assertTrue(h.sockets[0].auth[0].contains("\"ticket\":\"tk1\""))
        // every fatal status fails at once; any other status in the table backs off
        for (s in realtime["fatal_ticket_statuses"].list()) {
            val f = Harness(s.int()); f.client.subscribe { }
            assertEquals(RealtimeStatus.ERROR, f.client.status, "fatal $s")
        }
    })

    @TestFactory fun realtimeTicketFailures(): List<DynamicTest> = realtime["ticket_failures"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["status"]}") {
            val h = Harness(case["status"].int())
            h.client.subscribe { }
            if (case["expect"] == "fail") {
                assertEquals(RealtimeStatus.ERROR, h.client.status)
                assertTrue(h.sched.scheduledDelays.isEmpty())
            } else {
                assertEquals(RealtimeStatus.RECONNECTING, h.client.status)
                assertEquals(1, h.sched.scheduledDelays.size)
                assertTrue(h.sched.scheduledDelays[0] > 0)
            }
            h.client.close()
        }
    }

    @TestFactory fun realtimeCloseCodes(): List<DynamicTest> = realtime["close_codes"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["code"]}-${case["attempt"]}") {
            val h = Harness()
            h.client.subscribe { }
            val attempt = case["attempt"].int()
            // Burn `attempt` failed reconnects (no ready frame) so the next close is attempt N.
            repeat(attempt) {
                h.sockets.last().listener.onClose(1006)
                h.sched.advance(30_000)
            }
            if (attempt == 0) h.sockets.last().recv(mapOf("type" to "ready"))
            val ticketsBefore = h.tickets
            val delaysBefore = h.sched.scheduledDelays.size
            h.sockets.last().listener.onClose(case["code"].int())
            when (case["expect"]) {
                "fail" -> { assertEquals(RealtimeStatus.ERROR, h.client.status); assertEquals(ticketsBefore, h.tickets) }
                "closed" -> { assertEquals(RealtimeStatus.CLOSED, h.client.status); assertEquals(ticketsBefore, h.tickets) }
                "reconnect_now" -> {
                    assertEquals(0L, h.sched.scheduledDelays.last()); assertEquals(delaysBefore + 1, h.sched.scheduledDelays.size)
                    h.sched.advance(0); assertEquals(ticketsBefore + 1, h.tickets)
                }
                else -> {
                    assertEquals(delaysBefore + 1, h.sched.scheduledDelays.size)
                    assertTrue(h.sched.scheduledDelays.last() > 0)
                    assertEquals(ticketsBefore, h.tickets)
                    h.sched.advance(30_000); assertEquals(ticketsBefore + 1, h.tickets)
                }
            }
            h.client.close()
        }
    }

    @TestFactory fun realtimeBackoffCeiling(): List<DynamicTest> = realtime["backoff_ceiling_ms"].list().map { c ->
        val case = c.map()
        dynamicTest("${case["attempt"]}") {
            val h = Harness()
            h.client.subscribe { }
            repeat(case["attempt"].int() + 1) {
                h.sockets.last().listener.onClose(1006)
                h.sched.advance(30_000)
            }
            assertEquals(case["expect"].int().toLong(), h.sched.scheduledDelays[case["attempt"].int()]) // random = 1.0
            h.client.close()
        }
    }

    private fun scenario(name: String) = realtime["scenarios"].list().map { it.map() }.first { it["name"] == name }

    private fun Harness.sentFrames(i: Int) = sockets[i].sent.map { parseJson(it) }

    @TestFactory fun realtimeScenarios(): List<DynamicTest> = listOf(
        dynamicTest("dedupe per event id") {
            val s = scenario("ready then event is delivered once per event id")
            val h = Harness()
            val got = mutableListOf<String?>()
            h.client.subscribe { got += it.eventId }
            for (f in s["frames"].list()) h.sockets[0].recv(f)
            val expect = s["expect"].map()
            assertEquals(expect["delivered_event_ids"], got)
            assertEquals(expect["first_sent"].list()[0], h.sentFrames(0)[0])
            // last_sequence: the next resume starts from it
            h.sockets[0].listener.onClose(1006); h.sched.advance(30_000)
            h.sockets[1].recv(mapOf("type" to "ready", "latestSequence" to 99))
            assertEquals(mapOf("type" to "resume", "fromSequence" to expect["last_sequence"]), h.sentFrames(1).last())
            h.client.close()
        },
        dynamicTest("reconnect resumes from the last sequence") {
            val s = scenario("reconnect resumes from the last sequence")
            val h = Harness()
            h.client.subscribe { }
            for (f in s["frames_first_socket"].list()) h.sockets[0].recv(f)
            h.sockets[0].listener.onClose(s["close_code"].int())
            h.sched.advance(30_000)
            for (f in s["frames_second_socket"].list()) h.sockets[1].recv(f)
            assertEquals(s["expect"].map()["second_socket_sent"], h.sentFrames(1))
            h.client.close()
        },
        dynamicTest("resume gap reloads and moves to the live sequence") {
            val s = scenario("resume gap tells the app to reload and moves the position to the live sequence")
            val h = Harness()
            val gaps = mutableListOf<RealtimeResumeGap>()
            h.client.onResumeGap { gaps += it }
            h.client.subscribe { }
            for (f in s["frames"].list()) h.sockets[0].recv(f)
            val expect = s["expect"].map()
            val g = expect["gap"].map()
            val gap = gaps.single()
            assertEquals(g["action"], gap.action)
            assertEquals(g["fromSequence"].int().toLong(), gap.fromSequence)
            assertEquals(g["earliestSequence"].int().toLong(), gap.earliestSequence)
            assertEquals(g["latestSequence"].int().toLong(), gap.latestSequence)
            h.sockets[0].listener.onClose(1006); h.sched.advance(30_000)
            h.sockets[1].recv(mapOf("type" to "ready", "latestSequence" to 99))
            assertEquals(mapOf("type" to "resume", "fromSequence" to expect["last_sequence"]), h.sentFrames(1).last())
            h.client.close()
        },
    )
}
