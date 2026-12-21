package dev.finatic.client

import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakeScheduler : RealtimeScheduler {
    class Timer(var at: Long, val period: Long?, val task: () -> Unit, var cancelled: Boolean = false)
    var now = 0L
    val timers = mutableListOf<Timer>()
    override fun post(task: () -> Unit) = task()
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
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

private class FakeSocket(val url: String, val listener: RealtimeSocketListener) : RealtimeSocket {
    val sent = mutableListOf<String>()
    val auth = mutableListOf<String>()
    var closedWith: Int? = null
    override fun send(text: String) { if (text.contains("\"type\":\"auth\"")) auth += text else sent += text }
    override fun close(code: Int) { closedWith = code }
    fun recv(json: String) = listener.onMessage(json)
}

class RealtimeTest {
    private val sched = FakeScheduler()
    private val sockets = mutableListOf<FakeSocket>()
    private var tickets = 0
    private var ticketFailure: Throwable? = null
    private val statuses = mutableListOf<RealtimeStatus>()

    private fun rt(): RealtimeClient = RealtimeClient(
        getTicket = {
            tickets++
            ticketFailure?.let { throw it }
            RealtimeTicket("tk$tickets", "wss://rt.example/ws", "x")
        },
        socketFactory = { url, l -> FakeSocket(url, l).also { sockets += it } },
        scheduler = sched,
        ticketExecutor = Executor { it.run() },
        random = { 1.0 },
        clock = { sched.now },
    ).also { c -> c.onStatusChange { s, _ -> statuses += s } }

    private val ready = """{"type":"ready","latestSequence":5,"heartbeatSeconds":30}"""
    private fun event(seq: Int, id: String, sub: String = "s1") =
        """{"type":"event","sequence":$seq,"subscriptionId":"$sub","event":{"eventId":"$id","eventType":"order.filled"}}"""

    @Test fun readySubscribeEventAndDedupe() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        c.subscribe(listOf("order.filled"), listOf("a1")) { got += it }
        assertEquals("wss://rt.example/ws", sockets[0].url)
        assertTrue(sockets[0].auth[0].contains("\"ticket\":\"tk1\""))
        assertEquals(RealtimeStatus.CONNECTING, c.status)
        sockets[0].recv(ready)
        assertEquals(RealtimeStatus.OPEN, c.status)
        assertTrue(sockets[0].sent[0].contains("\"type\":\"subscribe\"") && sockets[0].sent[0].contains("eventTypes") && sockets[0].sent[0].contains("accountIds"))
        sockets[0].recv(event(6, "e1")); sockets[0].recv(event(7, "e1")); sockets[0].recv(event(8, "e2"))
        assertEquals(listOf("e1", "e2"), got.map { it.eventId })
    }

    @Test fun reconnectResumesFromLastSequence() {
        val c = rt()
        c.subscribe { }
        sockets[0].recv(ready); sockets[0].recv(event(9, "e1"))
        sockets[0].listener.onClose(1006)
        assertEquals(RealtimeStatus.RECONNECTING, c.status)
        sched.advance(500)
        assertEquals(2, tickets)
        sockets[1].recv(ready)
        assertTrue(sockets[1].sent.any { it.contains("\"resume\"") && it.contains("\"fromSequence\":9") })
    }

    @Test fun throwingListenersDoNotStopTheClient() {
        val c = rt()
        val errors = mutableListOf<RealtimeError>()
        c.onError { throw IllegalStateException("error listener broke") }
        c.onError { errors += it }
        c.onStatusChange { _, _ -> throw NullPointerException("activity is gone") }
        c.onResumeGap { throw IllegalStateException("gap listener broke") }
        c.subscribe { }
        sockets[0].recv(ready)
        assertEquals(RealtimeStatus.OPEN, c.status)
        sockets[0].recv("""{"type":"resume_gap","fromSequence":5,"earliestSequence":20,"latestSequence":30}""")
        sockets[0].listener.onClose(1006)
        assertEquals(RealtimeStatus.RECONNECTING, c.status)
        // The reconnect is still scheduled even though every status listener call threw.
        sched.advance(500)
        assertEquals(2, tickets)
        sockets[1].recv(ready)
        assertEquals(RealtimeStatus.OPEN, c.status)
        assertTrue(errors.isNotEmpty() && errors.all { it.code == "listener_error" })
        assertTrue(errors.any { it.message == "gap listener broke" })
    }

    @Test fun eventsWithoutAnEventIdAreNotDeduplicated() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        c.subscribe { got += it }
        sockets[0].recv(ready)
        sockets[0].recv(event(6, "")); sockets[0].recv(event(7, ""))
        assertEquals(2, got.size)
    }

    @Test fun ticketToStringIsRedacted() {
        val t = RealtimeTicket("tk_secret", "wss://rt.example/ws?ticket=tk_secret", "x")
        assertTrue("tk_secret" !in t.toString())
    }

    @Test fun resumeGapReported() {
        val c = rt()
        val gaps = mutableListOf<RealtimeResumeGap>()
        c.onResumeGap { gaps += it }
        c.subscribe { }
        sockets[0].recv(ready)
        sockets[0].recv("""{"type":"resume_gap","fromSequence":5,"earliestSequence":20,"latestSequence":30}""")
        assertEquals(30L, gaps.single().latestSequence)
        assertEquals("refresh_via_rest", gaps.single().action)
    }

    @Test fun fatalCloseCodes() {
        for (code in listOf(4400, 4403)) {
            val c = rt()
            c.subscribe { }
            sockets.last().listener.onClose(code)
            assertEquals(RealtimeStatus.ERROR, c.status)
            assertEquals(code, c.lastError!!.code)
        }
    }

    @Test fun normalCloseIsClosed() {
        val c = rt()
        c.subscribe { }
        sockets[0].listener.onClose(1000)
        assertEquals(RealtimeStatus.CLOSED, c.status)
    }

    @Test fun retickets4401Immediately() {
        val c = rt()
        c.subscribe { }
        sockets[0].recv(ready)
        sockets[0].listener.onClose(4401)
        sched.advance(0)
        assertEquals(2, tickets)
        assertEquals(2, sockets.size)
    }

    @Test fun ticketFailuresFatalOrBackoff() {
        ticketFailure = FinaticApiException(403, "forbidden", "no", null, emptyMap())
        val c = rt()
        c.subscribe { }
        assertEquals(RealtimeStatus.ERROR, c.status)
        ticketFailure = FinaticApiException(503, null, "down", null, emptyMap())
        val d = rt()
        d.subscribe { }
        assertEquals(RealtimeStatus.RECONNECTING, d.status)
        ticketFailure = null
        sched.advance(500)
        assertEquals(RealtimeStatus.RECONNECTING, d.status)
        assertEquals(1, sockets.size)
    }

    @Test fun pingTimeoutReconnects() {
        val c = rt()
        c.subscribe { }
        sockets[0].recv(ready)
        sched.advance(30_000)
        assertTrue(sockets[0].sent.last().contains("ping"))
        sched.advance(30_000)
        assertEquals(RealtimeStatus.OPEN, c.status)
        sched.advance(30_000)
        assertEquals(RealtimeStatus.RECONNECTING, c.status)
        assertEquals(1000, sockets[0].closedWith)
    }

    @Test fun pongKeepsConnectionAlive() {
        val c = rt()
        c.subscribe { }
        sockets[0].recv(ready)
        repeat(4) { sched.advance(30_000); sockets[0].recv("""{"type":"pong"}""") }
        assertEquals(RealtimeStatus.OPEN, c.status)
    }

    @Test fun handlerExceptionGoesToOnError() {
        val c = rt()
        val errors = mutableListOf<RealtimeError>()
        c.onError { errors += it }
        c.subscribe { throw IllegalStateException("boom") }
        sockets[0].recv(ready); sockets[0].recv(event(6, "e1"))
        assertEquals("handler_error", errors.single().code)
        assertEquals(RealtimeStatus.OPEN, c.status)
    }

    @Test fun invalidSubscriptionDropsIt() {
        val c = rt()
        val errors = mutableListOf<RealtimeError>()
        c.onError { errors += it }
        c.subscribe { }
        sockets[0].recv(ready)
        sockets[0].recv("""{"type":"error","code":"invalid_subscription","message":"bad","requestId":"s1"}""")
        assertEquals("invalid_subscription", errors.single().code)
        assertEquals(RealtimeStatus.CLOSED, c.status)
    }

    @Test fun lastUnsubscribeCloses() {
        val c = rt()
        val s = c.subscribe { }
        sockets[0].recv(ready)
        s.unsubscribe()
        assertEquals(RealtimeStatus.CLOSED, c.status)
        assertEquals(1000, sockets[0].closedWith)
    }

    @Test fun sendsArePacedToTheServerLimitInOrder() {
        val c = rt()
        repeat(12) { c.subscribe { } }
        sockets[0].recv(ready)
        // The auth frame counts toward the window: 9 subscribes go out at once (the default limit is 10), the rest wait
        // for the one-second window plus the 50 ms margin.
        assertEquals(9, sockets[0].sent.size)
        sched.advance(1_000)
        assertEquals(9, sockets[0].sent.size)
        sched.advance(60)
        assertEquals(12, sockets[0].sent.size)
        assertEquals((1..12).map { "s$it" }, sockets[0].sent.map { Regex("\"subscriptionId\":\"(s\\d+)\"").find(it)!!.groupValues[1] })
        c.close()
    }

    @Test fun pacingFollowsReadyLimitsAndResetsPerSocket() {
        val c = rt()
        repeat(3) { c.subscribe { } }
        sockets[0].recv("""{"type":"ready","latestSequence":5,"limits":{"maxMessagesPerSecond":2}}""")
        assertEquals(1, sockets[0].sent.size) // the auth frame used the other slot
        sched.advance(1_060)
        assertEquals(3, sockets[0].sent.size)
        sockets[0].listener.onClose(1006); sched.advance(30_000)
        sockets[1].recv(ready)
        // history is per socket: a new socket starts with a clean window (3 subscribes + resume = 4 <= 10)
        assertEquals(4, sockets[1].sent.size)
        c.close()
    }

    @Test fun malformedFramesAreIgnoredWholeAndKeepThePosition() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        val gaps = mutableListOf<RealtimeResumeGap>()
        c.onResumeGap { gaps += it }
        c.subscribe { got += it }
        sockets[0].recv(ready)
        for (bad in listOf(
            """{"type":"event","sequence":-1,"subscriptionId":"s1","event":{"eventId":"x"}}""",
            """{"type":"event","sequence":1.5,"subscriptionId":"s1","event":{"eventId":"x"}}""",
            """{"type":"event","sequence":true,"subscriptionId":"s1","event":{"eventId":"x"}}""",
            """{"type":"event","sequence":900,"subscriptionId":7,"event":{"eventId":"x"}}""",
            """{"type":"event","sequence":900,"subscriptionId":"s1","event":"nope"}""",
            """{"type":"resume_gap","fromSequence":"1","earliestSequence":2,"latestSequence":900}""",
            """{"type":"resume_gap","fromSequence":1,"earliestSequence":"2","latestSequence":900}""",
            """{"type":"future_frame","x":1}""",
            "not json",
        )) sockets[0].recv(bad)
        assertEquals(0, got.size)
        assertEquals(0, gaps.size)
        sockets[0].listener.onClose(1006); sched.advance(30_000)
        sockets[1].recv(ready)
        assertTrue(sockets[1].sent.last().contains("\"fromSequence\":5"))
        c.close()
    }

    @Test fun resumeGapWithNothingBufferedHasNullEarliest() {
        val c = rt()
        val gaps = mutableListOf<RealtimeResumeGap>()
        c.onResumeGap { gaps += it }
        c.subscribe { }
        sockets[0].recv(ready)
        sockets[0].recv("""{"type":"resume_gap","fromSequence":5,"earliestSequence":null,"latestSequence":30}""")
        assertEquals(RealtimeResumeGap(5, null, 30), gaps.single())
        c.close()
    }

    @Test fun fractionalHeartbeatSecondsAreHonoured() {
        val c = rt()
        c.subscribe { }
        sockets[0].recv("""{"type":"ready","latestSequence":5,"heartbeatSeconds":0.2}""")
        sched.advance(250)
        assertTrue(sockets[0].sent.any { it.contains("\"ping\"") })
        c.close()
    }

    @Test fun eventNumbersKeepEveryDigit() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        c.subscribe { got += it }
        sockets[0].recv(ready)
        sockets[0].recv("""{"type":"event","sequence":6,"subscriptionId":"s1","event":{"eventId":"e1","quantity":0.123456789012345678901,"price":1e-7,"count":3,"nested":[{"v":12345678901234567890.5}]}}""")
        val event = got.single().event
        // A Double would round the quantity to 0.12345678901234568.
        assertEquals(java.math.BigDecimal("0.123456789012345678901"), event["quantity"])
        assertEquals(java.math.BigDecimal("1e-7"), event["price"])
        assertEquals(3L, event["count"])
        assertEquals(java.math.BigDecimal("12345678901234567890.5"), ((event["nested"] as List<*>)[0] as Map<*, *>)["v"])
    }

    @Test fun nonObjectAndMalformedFramesAreIgnored() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        c.subscribe { got += it }
        sockets[0].recv(ready)
        for (bad in listOf("[1,2]", "7", "null", "{\"type\":", "not json")) sockets[0].recv(bad)
        sockets[0].recv(event(6, "e1"))
        assertEquals(listOf("e1"), got.map { it.eventId })
    }
}
