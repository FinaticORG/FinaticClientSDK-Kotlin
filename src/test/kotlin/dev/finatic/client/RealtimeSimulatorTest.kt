package dev.finatic.client

import com.squareup.moshi.Moshi
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/*
 * The realtime client against the shared protocol simulator (a real WebSocket server on localhost).
 *
 * Scenarios live in src/test/resources/conformance/realtime-sim.json and the simulator in
 * realtime_sim.py (python3, standard library only); both are byte-identical copies from FinaticORG/.github
 * `sdk-conformance/` (spec: realtime-protocol.md). A failure here is a behaviour difference from the
 * other SDKs' realtime clients: fix the client, never loosen the scenario.
 */
@Suppress("UNCHECKED_CAST")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealtimeSimulatorTest {
    private val adapter = Moshi.Builder().build().adapter(Any::class.java)
    private val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    private lateinit var proc: Process
    private var port = 0
    private val dir = File(RealtimeSimulatorTest::class.java.getResource("/conformance/realtime_sim.py")!!.toURI()).parentFile

    private fun parse(text: String): Map<String, Any?> = adapter.fromJson(text) as Map<String, Any?>

    @BeforeAll fun startSimulator() {
        proc = ProcessBuilder("python3", File(dir, "realtime_sim.py").path, "--exit-on-stdin-close")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val line = proc.inputStream.bufferedReader().readLine() ?: fail("simulator exited early")
        port = (parse(line)["port"] as Number).toInt()
    }

    @AfterAll fun stopSimulator() {
        runCatching { proc.outputStream.close() }
        if (!proc.waitFor(3, TimeUnit.SECONDS)) proc.destroyForcibly()
    }

    private fun report(id: String): Map<String, Any?> =
        http.newCall(Request.Builder().url("http://127.0.0.1:$port/scenarios/$id/report").build()).execute().use { parse(it.body!!.string()) }

    /** JSON numbers are Doubles; compare whole ones as Longs. */
    private fun norm(v: Any?): Any? = when (v) {
        is Number -> if (v.toDouble() == Math.floor(v.toDouble())) v.toLong() else v.toDouble()
        is List<*> -> v.map { norm(it) }
        is Map<*, *> -> v.mapValues { norm(it.value) }
        else -> v
    }

    private fun until(what: () -> String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!check()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for ${what()}")
            Thread.sleep(10)
        }
    }

    private fun subsequence(wanted: List<String>, seen: List<String>): Boolean {
        var i = 0
        for (s in seen) if (i < wanted.size && s == wanted[i]) i++
        return i == wanted.size
    }

    @TestFactory fun scenarios(): List<DynamicTest> {
        val sim = parse(File(dir, "realtime-sim.json").readText())
        val all = sim["scenarios"] as List<Map<String, Any?>>
        assertTrue(all.isNotEmpty())
        return all.map { dynamicTest(it["id"] as String) { run(it) } }
    }

    private fun run(scenario: Map<String, Any?>) {
        val id = scenario["id"] as String
        val base = "http://127.0.0.1:$port/scenarios/$id"
        val getTicket = {
            http.newCall(Request.Builder().url("$base/ticket").post(ByteArray(0).toRequestBody()).build()).execute().use { res ->
                if (res.code != 200) throw FinaticApiException(res.code, null, "ticket request failed", null, emptyMap())
                val body = parse(res.body!!.string())
                RealtimeTicket(body["ticket"] as String, body["url"] as String, body["expiresAt"] as? String ?: "")
            }
        }
        val client = RealtimeClient(getTicket, OkHttpRealtimeSocketFactory(http))
        val delivered = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<RealtimeError>()
        val gaps = CopyOnWriteArrayList<RealtimeResumeGap>()
        val subs = HashMap<String, RealtimeSubscription>()
        client.onStatusChange { s, _ -> statuses += s.name.lowercase() }
        client.onError { errors += it }
        client.onResumeGap { gaps += it }
        try {
            val steps = ((scenario["client"] as Map<String, Any?>)["steps"] as List<Map<String, Any?>>)
            for (step in steps) {
                val (kind, arg) = step.entries.first()
                when (kind) {
                    "subscribe" -> {
                        val a = arg as Map<String, Any?>
                        repeat(((a["count"] as? Number) ?: 1).toInt()) {
                            val sub = client.subscribe(a["events"] as? List<String>, a["accounts"] as? List<String>) { m ->
                                delivered += "${m.subscriptionId}:${m.event["eventId"]}"
                            }
                            subs[sub.id] = sub
                        }
                    }
                    "unsubscribe" -> subs[arg as String]!!.unsubscribe()
                    "sleep_ms" -> Thread.sleep((arg as Number).toLong())
                    "await" -> {
                        val (what, value) = (arg as Map<String, Any?>).entries.first()
                        val n = (value as? Number)?.toInt() ?: 0
                        val check: () -> Boolean = when (what) {
                            "status" -> { { client.status.name.lowercase() == value } }
                            "delivered" -> { { delivered.size >= n } }
                            "gaps" -> { { gaps.size >= n } }
                            "errors" -> { { errors.size >= n } }
                            "sockets_opened" -> { { (report(id)["sockets_opened"] as Number).toInt() >= n } }
                            "sim_done" -> { { report(id)["done"] == true } }
                            else -> fail("unknown await $what")
                        }
                        until({ "$what=$value (statuses $statuses, delivered ${delivered.size})" }, check)
                    }
                    else -> fail("unknown client step $step")
                }
            }
            Thread.sleep(50)
            val simReport = report(id)
            val expected = scenario["expect"] as Map<String, Any?>
            assertEquals(emptyList<Any?>(), simReport["violations"], "simulator violations")
            assertEquals(true, simReport["done"], "simulator done")
            (expected["delivered"] as? List<*>)?.let { assertEquals(it, delivered.toList()) }
            (expected["delivered_count"] as? Number)?.let { assertEquals(it.toInt(), delivered.size) }
            (expected["delivered_last"] as? List<*>)?.let { assertEquals(it, delivered.takeLast(it.size)) }
            (expected["final_status"] as? String)?.let { assertEquals(it, client.status.name.lowercase()) }
            (expected["error"] as? Map<String, Any?>)?.let { assertEquals(norm(it["code"]), norm(client.lastError?.code)) }
            (expected["errors"] as? List<Map<String, Any?>>)?.let { want ->
                val got = errors.map { e -> buildMap<String, Any?> { put("code", norm(e.code)); e.subscriptionId?.let { put("subscriptionId", it) } } }
                assertEquals(norm(want), got)
            }
            (expected["gaps"] as? List<Map<String, Any?>>)?.let { want ->
                val got = gaps.map { g -> mapOf("action" to g.action, "fromSequence" to g.fromSequence, "earliestSequence" to g.earliestSequence, "latestSequence" to g.latestSequence) }
                assertEquals(norm(want), got)
            }
            (expected["statuses_in_order"] as? List<String>)?.let { assertTrue(subsequence(it, statuses.toList()), "statuses $statuses do not contain $it in order") }
            val delays = simReport["reconnect_delays_ms"] as? List<Any?> ?: emptyList()
            ((expected["max_reconnect_delay_ms"] as? List<Any?>) ?: emptyList()).forEachIndexed { i, ceiling ->
                val delay = delays.getOrNull(i)
                if (ceiling != null && delay != null) assertTrue((delay as Number).toDouble() <= (ceiling as Number).toDouble(), "reconnect delay $i: $delay > $ceiling")
            }
            for ((k, v) in (expected["sim"] as? Map<String, Any?> ?: emptyMap())) assertEquals(norm(v), norm(simReport[k]), "sim.$k")
        } finally {
            client.close()
        }
    }

    companion object { private const val WAIT_MS = 8000L }
}
