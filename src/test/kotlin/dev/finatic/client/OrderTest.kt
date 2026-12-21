package dev.finatic.client

import com.squareup.moshi.Types
import dev.finatic.client.infrastructure.Serializer
import dev.finatic.client.models.AccountOrderCommandRequest
import mockwebserver3.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OrderTest {
    private val server = MockWebServer()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private val result = envelope(
        """{"action":"PLACE","accepted":true,"order":{"orderId":"o1","accountId":"$ACCT","status":"submitted"}}"""
    )

    @Suppress("UNCHECKED_CAST")
    private fun body(raw: String): Map<String, Any?> =
        Serializer.moshi.adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        ).fromJson(raw)!!

    private val order = mapOf(
        "symbol" to "AAPL", "action" to "buy", "orderType" to "limit",
        "orderQty" to "1.5", "price" to 187.25, "stopPrice" to "180",
        "tastytradeExtendedHours" to true, "providerLegs" to listOf(mapOf("leg" to 1)),
    )

    @Test fun placeOrderSendsStandardAndProviderFields() {
        server.enqueue(json(result))
        val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
        val r = client.placeOrder(ACCT, order, idempotencyKey = "idem-1", broker = "tastytrade")
        assertTrue(r.accepted)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/accounts/$ACCT/orders", req.url.encodedPath)
        assertEquals("idem-1", req.headers["Idempotency-Key"])
        val sent = body(req.body!!.utf8())
        @Suppress("UNCHECKED_CAST") val o = sent["order"] as Map<String, Any?>
        assertEquals("tastytrade", sent["broker"])
        assertEquals("AAPL", o["symbol"]); assertEquals("buy", o["action"])
        assertEquals("limit", o["orderType"]); assertEquals("180", o["stopPrice"])
        assertEquals("1.5", o["orderQty"]); assertEquals(java.math.BigDecimal("187.25"), o["price"], "read back exactly, not as a Double")
        assertTrue("quantity" !in o && "limitPrice" !in o && "side" !in o)
        assertEquals(true, o["tastytradeExtendedHours"], "unknown provider field preserved")
        assertEquals(listOf(mapOf("leg" to 1L)), o["providerLegs"])
    }

    @Test fun uppercaseAssetTypeFromAReadModelIsSentAsTheWireValue() {
        for ((given, wire) in listOf("EQUITY" to "equity", "OPTION" to "equity_option", "Crypto" to "crypto", "weird" to "weird")) {
            server.enqueue(json(result))
            val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
            val input = mapOf("symbol" to "AAPL", "assetType" to given)
            client.placeOrder(ACCT, input, idempotencyKey = "idem-a")
            @Suppress("UNCHECKED_CAST") val o = body(server.takeRequest().body!!.utf8())["order"] as Map<String, Any?>
            assertEquals(wire, o["assetType"], given)
            assertEquals(given, input["assetType"], "the caller's map is not mutated")
        }
    }

    @Test fun modifyOrderSendsPatchWithFields() {
        server.enqueue(json(result.replace("\"PLACE\"", "\"MODIFY\"")))
        val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
        client.modifyOrder(ACCT, "ord_1", mapOf("orderQty" to "2", "price" to "187.50", "providerTag" to "x"), idempotencyKey = "idem-2")
        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertEquals("/api/v1/accounts/$ACCT/orders/ord_1", req.url.encodedPath)
        @Suppress("UNCHECKED_CAST") val o = body(req.body!!.utf8())["order"] as Map<String, Any?>
        assertEquals(mapOf("orderQty" to "2", "price" to "187.50", "providerTag" to "x"), o)
    }

    @Test fun generatedPlaceOrderKeepsFreeFormFields() {
        server.enqueue(json(result))
        val client = FinaticClient(server.baseUrl()).apply { setSession("sess_1") }
        client.accounts.placeOrder(java.util.UUID.fromString(ACCT), "idem-3", AccountOrderCommandRequest(order = order))
        @Suppress("UNCHECKED_CAST") val o = body(server.takeRequest().body!!.utf8())["order"] as Map<String, Any?>
        assertEquals(true, o["tastytradeExtendedHours"])
        assertEquals("AAPL", o["symbol"])
    }

    @Test fun idempotencyKeyRequired() {
        assertFailsWith<IllegalArgumentException> { FinaticClient(server.baseUrl()).placeOrder(ACCT, order, " ") }
    }
}
