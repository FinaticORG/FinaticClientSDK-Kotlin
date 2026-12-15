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
    var closedWith: Int? = null
    override fun send(text: String) { sent += text }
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
    ).also { c -> c.onStatusChange { s, _ -> statuses += s } }

    private val ready = """{"type":"ready","latestSequence":5,"heartbeatSeconds":30}"""
    private fun event(seq: Int, id: String, sub: String = "s1") =
        """{"type":"event","sequence":$seq,"subscriptionId":"$sub","event":{"eventId":"$id","eventType":"order.filled"}}"""

    @Test fun readySubscribeEventAndDedupe() {
        val c = rt()
        val got = mutableListOf<RealtimeMessage>()
        c.subscribe(listOf("order.filled"), listOf("a1")) { got += it }
        assertEquals("wss://rt.example/ws?ticket=tk1", sockets[0].url)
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
}
