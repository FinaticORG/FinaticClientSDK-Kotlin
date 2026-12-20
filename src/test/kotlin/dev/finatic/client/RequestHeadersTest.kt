package dev.finatic.client

import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** COV15-31: x-request-id on every request; x-session-id only to the API host. */
class RequestHeadersTest {
    private val server = MockWebServer()
    private val other = MockWebServer()

    @BeforeTest fun start() { server.start(); other.start() }
    @AfterTest fun stop() { server.close(); other.close() }

    private fun client() = FinaticClient(server.baseUrl()).apply { setSession("sess_secret") }

    @Test fun everyRequestGetsAFreshRequestId() {
        val c = client()
        repeat(2) {
            server.enqueue(json(envelope("[]")))
            c.balances(ACCT).toList()
        }
        val a = server.takeRequest().headers["x-request-id"]
        val b = server.takeRequest().headers["x-request-id"]
        assertTrue(a != null && Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(a), "uuid v4: $a")
        assertNotEquals(a, b)
    }

    @Test fun aCallerSuppliedRequestIdIsKept() {
        val c = client()
        server.enqueue(json("{}"))
        c.http.newCall(Request.Builder().url(server.url("/x")).header("x-request-id", "mine").build()).execute().close()
        assertEquals("mine", server.takeRequest().headers["x-request-id"])
    }

    @Test fun sessionIdGoesToTheApiHostOnly() {
        val c = client()
        server.enqueue(json("{}")); other.enqueue(json("{}"))
        c.http.newCall(Request.Builder().url(server.url("/api")).build()).execute().close()
        assertEquals("sess_secret", server.takeRequest().headers["x-session-id"])
        // same port, different host name: a realtime ticket URL may point anywhere
        val elsewhere = server.url("/ws").newBuilder().host("127.0.0.1").build()
        assertNotEquals(server.url("/").host, elsewhere.host)
        server.enqueue(json("{}"))
        c.http.newCall(Request.Builder().url(elsewhere).build()).execute().close()
        val r = server.takeRequest()
        assertNull(r.headers["x-session-id"])
        assertTrue(r.headers["x-request-id"] != null)
        // another port on the same host is another origin too
        c.http.newCall(Request.Builder().url(other.url("/ws")).build()).execute().close()
        assertNull(other.takeRequest().headers["x-session-id"])
    }

    @Test fun aWebSocketUpgradeUrlOnTheApiHostKeepsTheSessionId() {
        val c = client()
        server.enqueue(json("{}"))
        val ws = server.url("/ws").toString().replaceFirst("http", "ws")
        c.http.newCall(Request.Builder().url(ws).build()).execute().close()
        assertEquals("sess_secret", server.takeRequest().headers["x-session-id"])
    }
}
