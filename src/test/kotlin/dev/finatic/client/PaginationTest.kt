package dev.finatic.client

import mockwebserver3.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PaginationTest {
    private val server = MockWebServer()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private fun client() = FinaticClient(server.baseUrl(), maxRetries = 0).apply { setSession("sess_1") }

    private fun order(id: String) = """{"orderId":"$id","accountId":"$ACCT","status":"filled"}"""
    private fun fill(id: String) =
        """{"fillId":"$id","orderId":"ord_1","securityId":"AAPL","securityIdType":"ticker","assetType":"equity","side":"buy","quantity":"1","price":"10","executedAt":"2026-12-12T15:00:00Z"}"""

    @Test fun ordersFollowPageToken() {
        server.enqueue(json(envelope("[${order("o1")},${order("o2")}]", """{"has_more":true,"next_page_token":"p2"}""")))
        server.enqueue(json(envelope("[${order("o3")}]", """{"has_more":false}""")))
        val ids = client().orders(ACCT, limit = 2).map { it.orderId }.toList()
        assertEquals(listOf("o1", "o2", "o3"), ids)
        val first = server.takeRequest()
        assertNull(first.url.queryParameter("pageToken"))
        assertEquals("2", first.url.queryParameter("limit"))
        assertEquals("p2", server.takeRequest().url.queryParameter("pageToken"))
    }

    @Test fun repeatedTokenStops() {
        repeat(3) { server.enqueue(json(envelope("""[{"id":"t"}]""", """{"has_more":true,"next_page_token":"same"}"""))) }
        assertEquals(2, client().transactions(ACCT).count())
        assertEquals(2, server.requestCount)
    }

    @Test fun lazyEarlyStop() {
        server.enqueue(json(envelope("""[{"a":"1"},{"b":"1"}]""", """{"has_more":true,"next_page_token":"n1"}""")))
        assertEquals(1, client().balances(ACCT).take(1).count())
        assertEquals(1, server.requestCount)
        server.enqueue(json(envelope("""[{"r":1}]""")))
        assertEquals(1, client().accountResource(ACCT, "lots").count())
    }

    @Test fun orderFillsFollowOffset() {
        server.enqueue(json(envelope("[${fill("f1")},${fill("f2")}]", """{"has_more":true,"next_offset":2}""")))
        server.enqueue(json(envelope("[${fill("f3")}]", """{"has_more":false}""")))
        assertEquals(listOf("f1", "f2", "f3"), client().orderFills(ACCT, "ord_1", 2).map { it.fillId }.toList())
        assertNull(server.takeRequest().url.queryParameter("offset"))
        assertEquals("2", server.takeRequest().url.queryParameter("offset"))
    }

    @Test fun envelopeErrorSurfaces() {
        server.enqueue(json("""{"error":{"message":"no grant","code":"forbidden"},"trace_id":"t"}""", 403))
        val e = assertFailsWith<FinaticApiException> { client().positions(ACCT).toList() }
        assertEquals("forbidden", e.code)
        assertFailsWith<IllegalArgumentException> { client().orders("not-a-uuid").toList() }
    }
}
