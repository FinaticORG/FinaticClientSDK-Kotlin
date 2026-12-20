package dev.finatic.client

import com.squareup.moshi.Moshi
import dev.finatic.client.infrastructure.Serializer
import dev.finatic.client.models.FDXOrderLeg
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/*
 * The decimal rule (COV15-04, vectors: conformance/decimal.json). Every parse vector runs through the real
 * decoders (typed REST model, untyped REST row, realtime event) and every serialize vector through the order
 * body writer. No value may pass through a binary float.
 */
class DecimalConformanceTest {
    private class Sched : RealtimeScheduler {
        override fun post(task: () -> Unit) = task()
        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit = {}
        override fun every(periodMs: Long, task: () -> Unit): () -> Unit = {}
    }

    private class Sock(val listener: RealtimeSocketListener) : RealtimeSocket {
        override fun send(text: String) {}
        override fun close(code: Int) {}
    }

    @Suppress("UNCHECKED_CAST")
    private fun vectors(key: String): List<Map<String, Any?>> {
        val text = DecimalConformanceTest::class.java.getResource("/conformance/decimal.json")!!.readText()
        val root = Moshi.Builder().build().adapter(Any::class.java).fromJson(text) as Map<String, Any?>
        return root[key] as List<Map<String, Any?>>
    }

    /** path -> expected decimal string for one vector. */
    @Suppress("UNCHECKED_CAST")
    private fun expectations(v: Map<String, Any?>): Map<List<Any>, String> = when {
        v.containsKey("fields") -> (v["fields"] as Map<String, String>).mapKeys { listOf<Any>(it.key) }
        v.containsKey("path") -> mapOf((v["path"] as List<Any>).map { if (it is Double) it.toInt() else it } to v["expect"] as String)
        else -> mapOf(listOf<Any>(v["field"] as String) to v["expect"] as String)
    }

    private fun walk(root: Any?, path: List<Any>): Any? = path.fold(root) { cur, step ->
        if (step is Int) (cur as List<*>)[step] else (cur as Map<*, *>)[step]
    }

    private fun assertDecimal(expect: String, actual: Any?, name: String) {
        assertTrue(actual != null, "$name: missing")
        assertFalse(actual is Double || actual is Float, "$name: went through a binary float")
        val got = if (actual is BigDecimal) actual else BigDecimal(actual.toString())
        assertEquals(0, BigDecimal(expect).compareTo(got), "$name: $got != $expect")
    }

    @TestFactory fun realtimeEventDecode(): List<DynamicTest> = vectors("parse").map { v ->
        dynamicTest(v["name"] as String) {
            var listener: RealtimeSocketListener? = null
            val c = RealtimeClient(
                getTicket = { RealtimeTicket("tk", "wss://rt.example/ws", "x") },
                socketFactory = { _, l -> listener = l; Sock(l) },
                scheduler = Sched(), ticketExecutor = Executor { it.run() }, random = { 1.0 }, clock = { 0L },
            )
            val got = mutableListOf<RealtimeMessage>()
            c.subscribe { got += it }
            listener!!.onMessage("""{"type":"ready"}""")
            val body = (v["json"] as String).trim().removePrefix("{")
            listener!!.onMessage("""{"type":"event","sequence":1,"subscriptionId":"s1","event":{"eventId":"e1",$body}""" + "}")
            assertEquals(1, got.size)
            expectations(v).forEach { (path, expect) -> assertDecimal(expect, walk(got.single().event, path), v["name"] as String) }
        }
    }

    @TestFactory fun untypedRestRowDecode(): List<DynamicTest> = vectors("parse").map { v ->
        dynamicTest(v["name"] as String) {
            val server = MockWebServer().also { it.start() }
            try {
                server.enqueue(json(envelope("""[${v["json"]}]""")))
                val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
                val row = client.balances(ACCT).first()
                expectations(v).forEach { (path, expect) -> assertDecimal(expect, walk(row, path), v["name"] as String) }
            } finally {
                server.close()
            }
        }
    }

    @TestFactory fun typedRestModelDecode(): List<DynamicTest> = vectors("parse")
        .filter { expectations(it).keys.all { p -> p.size == 1 && p[0] in setOf("quantity", "limitPrice", "stopPrice") } }
        .map { v ->
            dynamicTest(v["name"] as String) {
                val has = (v["json"] as String).contains("\"quantity\"")
                val extra = if (has) "" else ""","quantity":"1""""
                val body = (v["json"] as String).trim().removeSuffix("}") + extra +
                    ""","assetType":"EQUITY","legIndex":0,"securityId":"X","securityIdType":"SYMBOL","side":"BUY"}"""
                val leg = Serializer.moshi.adapter(FDXOrderLeg::class.java).fromJson(body)!!
                expectations(v).forEach { (path, expect) ->
                    val value = when (path[0]) { "quantity" -> leg.quantity; "limitPrice" -> leg.limitPrice; else -> leg.stopPrice }
                    assertDecimal(expect, value, v["name"] as String)
                }
            }
        }

    @TestFactory fun orderBodyWritesExactDigits(): List<DynamicTest> = vectors("serialize").map { v ->
        dynamicTest(v["name"] as String) {
            val server = MockWebServer().also { it.start() }
            try {
                server.enqueue(json(envelope("""{"action":"PLACE","accepted":true,"order":{"orderId":"o1","accountId":"$ACCT","status":"submitted"}}""")))
                val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
                val value = BigDecimal(v["value"] as String)
                client.placeOrder(ACCT, mapOf("symbol" to "AAPL", "orderQty" to value, "price" to value), "idem-1")
                val wire = server.takeRequest().body!!.utf8()
                val want = v["expect_wire_number"] as String
                assertTrue(wire.contains("\"orderQty\":$want"), "${v["name"]}: $wire")
                assertTrue(wire.contains("\"price\":$want"), "${v["name"]}: $wire")
            } finally {
                server.close()
            }
        }
    }

    @TestFactory fun orderBodyWritesAFloatAsItsShortestDigits(): List<DynamicTest> = vectors("serialize_float").map { v ->
        dynamicTest(v["name"] as String) {
            val server = MockWebServer().also { it.start() }
            try {
                server.enqueue(json(envelope("""{"action":"PLACE","accepted":true,"order":{"orderId":"o1","accountId":"$ACCT","status":"submitted"}}""")))
                val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
                val d = (v["double"] as String).toDouble()
                client.placeOrder(ACCT, mapOf("symbol" to "AAPL", "orderQty" to d, "price" to d, "legs" to listOf(mapOf("quantity" to d))), "idem-1")
                val wire = server.takeRequest().body!!.utf8()
                val want = v["expect_wire_number"] as String
                assertTrue(wire.contains("\"orderQty\":$want,"), "${v["name"]}: $wire")
                assertTrue(wire.contains("\"price\":$want"), "${v["name"]}: $wire")
                assertTrue(wire.contains("\"quantity\":$want}"), "${v["name"]}: $wire")
            } finally {
                server.close()
            }
        }
    }

    @Test fun nonFiniteFloatsAreRejected() {
        val text = DecimalConformanceTest::class.java.getResource("/conformance/decimal.json")!!.readText()
        @Suppress("UNCHECKED_CAST")
        val rejects = (Moshi.Builder().build().adapter(Any::class.java).fromJson(text) as Map<String, Any?>)["serialize_float_reject"] as List<String>
        for (name in rejects) {
            val d = name.toDouble()
            assertFailsWith<IllegalArgumentException> { Decimals.of(d) }
            assertFailsWith<IllegalArgumentException> { Decimals.of(d.toFloat()) }
        }
        assertEquals("0.1", Decimals.of(0.1).toPlainString())
        assertEquals("0.1", Decimals.of(0.1f).toPlainString())
    }
}
