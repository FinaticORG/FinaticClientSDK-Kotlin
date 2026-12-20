// Hand-written (not generated).
package dev.finatic.client

import com.squareup.moshi.JsonReader
import com.squareup.moshi.Types
import dev.finatic.client.infrastructure.Serializer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import java.math.BigDecimal
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/*
 * Realtime event stream (beta): realtime is rolling out and may not be enabled on every
 * environment yet. Use it for live screens; keep webhooks for your backend and REST for the
 * first load and for recovery after onResumeGap. Port of the TypeScript client.
 */

/** Connection state: `IDLE` until the first subscription, `ERROR` after a close that is not retried. */
enum class RealtimeStatus { IDLE, CONNECTING, OPEN, RECONNECTING, CLOSED, ERROR }

/** A one-time WebSocket ticket, valid for 30 seconds and for one connection. */
data class RealtimeTicket(val ticket: String, val url: String, val expiresAt: String) {
    /** The ticket is a credential (and the URL may carry it): never print either. */
    override fun toString(): String = "RealtimeTicket(ticket=[redacted], url=[redacted], expiresAt=$expiresAt)"
}

/** Failure reported by the realtime client (fatal close, ticket failure, server error frame, handler exception). */
class RealtimeError(message: String, val code: Any? = null, val subscriptionId: String? = null, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** The event body is the exact webhook payload (`schemaVersion: "v1"`) as a JSON map. */
data class RealtimeMessage(val sequence: Long, val subscriptionId: String, val event: Map<String, Any?>) {
    val eventId: String? get() = event["eventId"] as? String ?: event["event_id"] as? String
    val eventType: String? get() = event["eventType"] as? String ?: event["event_type"] as? String
}

/**
 * The server could not replay everything since the last processed sequence: reload state through REST.
 * [earliestSequence] is null when nothing is buffered.
 */
data class RealtimeResumeGap(val fromSequence: Long, val earliestSequence: Long?, val latestSequence: Long) {
    val action: String = "refresh_via_rest"
}

/** Filters for one [RealtimeClient.subscribe] call. Null = all. */
data class RealtimeSubscribeOptions(val events: List<String>? = null, val accounts: List<String>? = null)

/** Returned by [RealtimeClient.subscribe]. */
class RealtimeSubscription internal constructor(val id: String, private val onUnsubscribe: () -> Unit) {
    fun unsubscribe() = onUnsubscribe()
}

/** The socket the client uses; inject a fake in tests. */
interface RealtimeSocket {
    fun send(text: String)
    fun close(code: Int)
}

interface RealtimeSocketListener {
    fun onMessage(text: String)
    /** Called once when the socket ends; connection failures report 1006. */
    fun onClose(code: Int)
}

fun interface RealtimeSocketFactory {
    fun open(url: String, listener: RealtimeSocketListener): RealtimeSocket
}

/** Default socket: OkHttp WebSocket on the client's own OkHttp stack. */
class OkHttpRealtimeSocketFactory(private val client: OkHttpClient) : RealtimeSocketFactory {
    override fun open(url: String, listener: RealtimeSocketListener): RealtimeSocket {
        val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClose(code)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.onClose(1006)
        })
        return object : RealtimeSocket {
            override fun send(text: String) { ws.send(text) }
            override fun close(code: Int) { ws.close(code, null) }
        }
    }
}

/** Runs the client's state machine on one thread and owns its timers; inject a manual one in tests. */
interface RealtimeScheduler {
    fun post(task: () -> Unit)
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
    fun every(periodMs: Long, task: () -> Unit): () -> Unit
}

internal class ExecutorRealtimeScheduler : RealtimeScheduler {
    private val ex: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "finatic-realtime").apply { isDaemon = true }
    }
    override fun post(task: () -> Unit) { ex.execute(task) }
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit = cancel(ex.schedule(task, delayMs, TimeUnit.MILLISECONDS))
    override fun every(periodMs: Long, task: () -> Unit): () -> Unit =
        cancel(ex.scheduleWithFixedDelay(task, periodMs, periodMs, TimeUnit.MILLISECONDS))
    private fun cancel(f: ScheduledFuture<*>): () -> Unit = { f.cancel(false) }
}

/**
 * One shared socket per [FinaticClient]; get it with [FinaticClient.realtime]. Opens on the
 * first subscription and closes with the last. Handlers, listeners and errors run on the
 * client's own thread: keep them short.
 */
class RealtimeClient @JvmOverloads constructor(
    /** Fetches a fresh one-time ticket; called on every connect. Throw [FinaticApiException] for ticket failures. */
    private val getTicket: () -> RealtimeTicket,
    private val socketFactory: RealtimeSocketFactory,
    private val scheduler: RealtimeScheduler = ExecutorRealtimeScheduler(),
    /** Runs the (blocking) ticket fetch off the state-machine thread. */
    private val ticketExecutor: Executor = Executor { Thread(it, "finatic-realtime-ticket").apply { isDaemon = true }.start() },
    private val random: () -> Double = { Random.nextDouble() },
    /** Milliseconds clock for send pacing; inject a manual one in tests. */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val PING_INTERVAL_MS = 30_000L
        const val MAX_MISSED_PONGS = 2
        const val BACKOFF_BASE_MS = 500L
        const val BACKOFF_MAX_MS = 30_000L
        const val DEDUPE_CAPACITY = 1_000
        /** The server drops frames past `ready.limits.maxMessagesPerSecond`; sends are queued to stay under it. */
        const val DEFAULT_MESSAGES_PER_SECOND = 10
        const val PACING_MARGIN_MS = 50L
        private val FATAL_TICKET_STATUSES = setOf(400, 401, 403, 404, 422)
        private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    }

    private class Active(val id: String, val options: RealtimeSubscribeOptions, val handler: (RealtimeMessage) -> Unit)

    // All state below is touched only on the scheduler thread.
    private val subscriptions = LinkedHashMap<String, Active>()
    private val statusListeners = java.util.concurrent.CopyOnWriteArrayList<(RealtimeStatus, RealtimeError?) -> Unit>()
    private val errorListeners = java.util.concurrent.CopyOnWriteArrayList<(RealtimeError) -> Unit>()
    private val gapListeners = java.util.concurrent.CopyOnWriteArrayList<(RealtimeResumeGap) -> Unit>()
    private val seen = LinkedHashSet<String>()
    private var socket: RealtimeSocket? = null
    private var ready = false
    private var generation = 0
    private var attempt = 0
    private var nextId = 1
    private var lastSequence: Long? = null
    private var pendingPings = 0
    private var cancelReconnect: (() -> Unit)? = null
    private var cancelPing: (() -> Unit)? = null
    private val outbox = ArrayDeque<Map<String, Any?>>()
    private val sentAt = ArrayDeque<Long>()
    private var rateLimit = DEFAULT_MESSAGES_PER_SECOND
    private var cancelDrain: (() -> Unit)? = null

    @Volatile var status: RealtimeStatus = RealtimeStatus.IDLE
        private set
    @Volatile var lastError: RealtimeError? = null
        private set

    /**
     * Subscribe for the signed-in end user. [events] and [accounts] are optional filters
     * (null = all). Opens the socket if it is not open.
     */
    @JvmOverloads
    fun subscribe(events: List<String>? = null, accounts: List<String>? = null, handler: (RealtimeMessage) -> Unit): RealtimeSubscription {
        val id = synchronized(this) { "s${nextId++}" }
        scheduler.post {
            val sub = Active(id, RealtimeSubscribeOptions(events, accounts), handler)
            subscriptions[id] = sub
            if (ready) sendSubscribe(sub)
            else if (status == RealtimeStatus.IDLE || status == RealtimeStatus.CLOSED || status == RealtimeStatus.ERROR) connect()
        }
        return RealtimeSubscription(id) { scheduler.post { unsubscribe(id) } }
    }

    fun onStatusChange(listener: (RealtimeStatus, RealtimeError?) -> Unit): () -> Unit {
        statusListeners += listener
        return { statusListeners -= listener }
    }

    /** Server error frames (`invalid_subscription`, `rate_limited`, ...) and handler exceptions. */
    fun onError(listener: (RealtimeError) -> Unit): () -> Unit {
        errorListeners += listener
        return { errorListeners -= listener }
    }

    /** Emitted when missed events cannot be replayed: reload state through REST. */
    fun onResumeGap(listener: (RealtimeResumeGap) -> Unit): () -> Unit {
        gapListeners += listener
        return { gapListeners -= listener }
    }

    /** Close the socket and drop every subscription. */
    fun close() {
        scheduler.post {
            subscriptions.clear()
            shutdown()
        }
    }

    private fun unsubscribe(id: String) {
        if (subscriptions.remove(id) == null) return
        if (subscriptions.isEmpty()) shutdown() else if (ready) send(mapOf("type" to "unsubscribe", "subscriptionId" to id))
    }

    private fun shutdown() {
        teardown()
        attempt = 0
        lastSequence = null
        seen.clear()
        setStatus(RealtimeStatus.CLOSED)
    }

    private fun teardown() {
        generation++
        ready = false
        cancelReconnect?.invoke(); cancelReconnect = null
        stopPing()
        clearOutbox()
        dropSocket()
    }

    private fun dropSocket() {
        val s = socket ?: return
        socket = null
        try { s.close(1000) } catch (_: Exception) {}
    }

    private fun setStatus(next: RealtimeStatus, error: RealtimeError? = null) {
        lastError = error
        if (next == status && error == null) return
        status = next
        statusListeners.forEach { l -> safely("status listener") { l(next, error) } }
    }

    private fun connect() {
        val gen = ++generation
        setStatus(if (attempt == 0) RealtimeStatus.CONNECTING else RealtimeStatus.RECONNECTING)
        ticketExecutor.execute {
            val result = try { Result.success(getTicket()) } catch (e: Throwable) { Result.failure(e) }
            scheduler.post {
                if (gen != generation) return@post
                result.fold({ openSocket(it, gen) }, { handleTicketFailure(it) })
            }
        }
    }

    private fun openSocket(ticket: RealtimeTicket, gen: Int) {
        val base = ticket.url
        val url = base + (if (base.contains('?')) "&" else "?") + "ticket=" + percentEncode(ticket.ticket)
        try {
            socket = socketFactory.open(url, object : RealtimeSocketListener {
                override fun onMessage(text: String) = scheduler.post { if (gen == generation) handleMessage(text) }
                override fun onClose(code: Int) = scheduler.post { if (gen == generation) { socket = null; handleClose(code) } }
            })
        } catch (e: Exception) {
            fail(RealtimeError(e.message ?: "WebSocket open failed", cause = e))
        }
    }

    /** Everything outside the unreserved set is escaped (`encodeURIComponent`-like, UTF-8): never a raw `+`, `&`, `#`, `?`, `=` or space. */
    private fun percentEncode(value: String): String {
        val out = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') out.append(ch)
            else out.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
        return out.toString()
    }

    private fun handleTicketFailure(e: Throwable) {
        val status = (e as? FinaticApiException)?.statusCode
        if (status != null && status in FATAL_TICKET_STATUSES) {
            fail(RealtimeError(e.message ?: "Realtime ticket request failed", status, cause = e))
        } else {
            scheduleReconnect(false)
        }
    }

    private fun handleClose(code: Int) {
        ready = false
        stopPing()
        clearOutbox()
        when (code) {
            4400, 4403 -> fail(
                RealtimeError(
                    if (code == 4403) "No granted account left; run Finatic Connect again" else "Realtime connection closed for a malformed message",
                    code,
                ),
            )
            1000 -> setStatus(RealtimeStatus.CLOSED)
            // 4401/4410 get a new ticket at once; everything else (including 4429) backs off.
            else -> scheduleReconnect((code == 4401 || code == 4410) && attempt == 0)
        }
    }

    private fun fail(error: RealtimeError) {
        teardown()
        attempt = 0
        setStatus(RealtimeStatus.ERROR, error)
    }

    private fun scheduleReconnect(immediate: Boolean) {
        teardown()
        val ceiling = min(BACKOFF_MAX_MS, BACKOFF_BASE_MS shl min(attempt, 16))
        val delay = if (immediate) 0L else (random() * ceiling).toLong()
        attempt++
        setStatus(RealtimeStatus.RECONNECTING)
        cancelReconnect = scheduler.schedule(delay) { cancelReconnect = null; connect() }
    }

    private fun handleMessage(text: String) {
        val frame: Map<String, Any?> = try {
            parseFrame(text) ?: return
        } catch (_: Exception) {
            return
        }
        when (frame["type"]) {
            "ready" -> handleReady(frame)
            "event" -> handleEvent(frame)
            "pong" -> pendingPings = 0
            "resume_gap" -> handleResumeGap(frame)
            "error" -> handleServerError(frame)
        }
    }

    /**
     * Parses a frame without passing numbers through binary floating point: a whole number that fits is a
     * [Long]; any other number is a [BigDecimal] (so an 18-decimal quantity or price keeps every digit).
     */
    private fun parseFrame(text: String): Map<String, Any?>? {
        val reader = JsonReader.of(Buffer().writeUtf8(text))
        @Suppress("UNCHECKED_CAST")
        val value = readValue(reader) as? Map<String, Any?>
        return value
    }

    private fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
        JsonReader.Token.BEGIN_OBJECT -> {
            val map = LinkedHashMap<String, Any?>()
            reader.beginObject()
            while (reader.hasNext()) map[reader.nextName()] = readValue(reader)
            reader.endObject()
            map
        }
        JsonReader.Token.BEGIN_ARRAY -> {
            val list = ArrayList<Any?>()
            reader.beginArray()
            while (reader.hasNext()) list += readValue(reader)
            reader.endArray()
            list
        }
        JsonReader.Token.STRING -> reader.nextString()
        JsonReader.Token.BOOLEAN -> reader.nextBoolean()
        JsonReader.Token.NUMBER -> {
            val raw = reader.nextString()
            raw.toLongOrNull() ?: BigDecimal(raw)
        }
        JsonReader.Token.NULL -> reader.nextNull<Any?>()
        else -> throw IllegalStateException("unexpected JSON token")
    }

    private fun long(v: Any?): Long? = (v as? Number)?.toLong()

    /** A stream position: an integer >= 0 (booleans and fractions are not). */
    private fun sequence(v: Any?): Long? {
        val d = (v as? Number)?.toDouble() ?: return null
        return if (d >= 0 && d == Math.floor(d) && !d.isInfinite()) d.toLong() else null
    }

    private fun handleReady(frame: Map<String, Any?>) {
        ready = true
        attempt = 0
        val perSecond = ((frame["limits"] as? Map<*, *>)?.get("maxMessagesPerSecond") as? Number)?.toDouble()
        rateLimit = if (perSecond != null && perSecond == Math.floor(perSecond) && perSecond > 0) perSecond.toInt() else DEFAULT_MESSAGES_PER_SECOND
        subscriptions.values.toList().forEach { sendSubscribe(it) }
        val last = lastSequence
        if (last == null) lastSequence = long(frame["latestSequence"]) ?: 0L
        else send(mapOf("type" to "resume", "fromSequence" to last))
        val seconds = (frame["heartbeatSeconds"] as? Number)?.toDouble()
        startPing(if (seconds != null && seconds > 0) maxOf((seconds * 1000).toLong(), 1L) else PING_INTERVAL_MS)
        setStatus(RealtimeStatus.OPEN)
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleEvent(frame: Map<String, Any?>) {
        // A malformed frame is ignored whole: it must not move the resume position.
        val sequence = sequence(frame["sequence"]) ?: return
        val subscriptionId = frame["subscriptionId"] as? String ?: return
        val event = frame["event"] as? Map<String, Any?> ?: return
        val sub = subscriptions[subscriptionId]
        lastSequence = maxOf(lastSequence ?: 0L, sequence)
        val message = RealtimeMessage(sequence, subscriptionId, event)
        if (sub == null || isDuplicate(sub.id, message.eventId)) return
        try {
            sub.handler(message)
        } catch (e: Exception) {
            emitError(RealtimeError(e.message ?: "Realtime handler threw", "handler_error", sub.id, e))
        }
    }

    /** At-least-once delivery: skip an event already handled for this subscription. */
    private fun isDuplicate(subscriptionId: String, eventId: String?): Boolean {
        if (eventId.isNullOrEmpty()) return false
        val key = "$subscriptionId:$eventId"
        if (!seen.add(key)) return true
        if (seen.size > DEDUPE_CAPACITY) seen.remove(seen.first())
        return false
    }

    private fun handleResumeGap(frame: Map<String, Any?>) {
        val from = sequence(frame["fromSequence"]) ?: return
        val latest = sequence(frame["latestSequence"]) ?: return
        val earliest = if (frame["earliestSequence"] == null) null else (sequence(frame["earliestSequence"]) ?: return)
        val gap = RealtimeResumeGap(from, earliest, latest)
        // The app reloads state now; later resumes start from the live position.
        lastSequence = maxOf(lastSequence ?: 0L, gap.latestSequence)
        gapListeners.forEach { l -> safely("resume-gap listener") { l(gap) } }
    }

    private fun handleServerError(frame: Map<String, Any?>) {
        val code = frame["code"].toString()
        val requestId = frame["requestId"] as? String
        val rejected = requestId != null && subscriptions.containsKey(requestId)
        emitError(RealtimeError((frame["message"] as? String) ?: code, code, requestId))
        // It would be rejected again on every reconnect.
        if (rejected && code == "invalid_subscription") unsubscribe(requestId!!)
    }

    private fun emitError(error: RealtimeError) = errorListeners.forEach { l ->
        // An error listener that throws has nowhere left to report to; it must not stop the client.
        try { l(error) } catch (_: Exception) {}
    }

    /**
     * Runs app code. A throwing listener must not abort the state change that called it (a reconnect
     * would never be scheduled) or kill the realtime thread; it is reported to the error listeners.
     */
    private inline fun safely(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            emitError(RealtimeError(e.message ?: "Realtime $what threw", "listener_error", null, e))
        }
    }

    private fun sendSubscribe(sub: Active) {
        val m = linkedMapOf<String, Any?>("type" to "subscribe", "requestId" to sub.id, "subscriptionId" to sub.id)
        sub.options.events?.let { m["eventTypes"] = it }
        sub.options.accounts?.let { m["accountIds"] = it }
        send(m)
    }

    /** Send now if the one-second window has room, else queue (in order) behind it. */
    private fun send(message: Map<String, Any?>) {
        if (socket == null) return
        if (outbox.isEmpty() && windowWait() == 0L) {
            write(message)
            return
        }
        outbox.addLast(message)
        scheduleDrain()
    }

    /** Milliseconds until a frame may be sent without exceeding the per-second limit. */
    private fun windowWait(): Long {
        if (sentAt.size < rateLimit) return 0L
        val oldest = sentAt[sentAt.size - rateLimit]
        return maxOf(oldest + 1000 + PACING_MARGIN_MS - clock(), 0L)
    }

    private fun write(message: Map<String, Any?>) {
        sentAt.addLast(clock())
        while (sentAt.size > rateLimit) sentAt.removeFirst()
        socket?.send(Serializer.moshi.adapter<Map<String, Any?>>(mapType).toJson(message))
    }

    private fun scheduleDrain() {
        if (cancelDrain != null || outbox.isEmpty()) return
        cancelDrain = scheduler.schedule(windowWait()) {
            cancelDrain = null
            while (outbox.isNotEmpty() && windowWait() == 0L) write(outbox.removeFirst())
            scheduleDrain()
        }
    }

    private fun clearOutbox() {
        outbox.clear()
        sentAt.clear()
        cancelDrain?.invoke(); cancelDrain = null
    }

    private fun startPing(intervalMs: Long) {
        stopPing()
        pendingPings = 0
        cancelPing = scheduler.every(intervalMs) {
            if (pendingPings >= MAX_MISSED_PONGS) {
                scheduleReconnect(false)
            } else {
                pendingPings++
                send(mapOf("type" to "ping"))
            }
        }
    }

    private fun stopPing() {
        cancelPing?.invoke(); cancelPing = null
    }
}
