package dev.finatic.client

import dev.finatic.client.models.FDXAccountGrantBatchRevoke
import dev.finatic.client.models.FDXAccountGrantUpdate
import mockwebserver3.MockWebServer
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Account grants (permission scope): request shape and response decoding, no real network. */
class AccountGrantsApiTest {
    private val server = MockWebServer()
    private val grantId = UUID.fromString("11111111-2222-4333-8444-555555555555")

    @BeforeTest fun start() { server.start() }
    @AfterTest fun stop() { server.close() }

    private fun client() = FinaticClient(server.baseUrl()).apply { setSession("sess_secret") }

    private fun grant(status: String = "active", canTrade: Boolean = false) =
        """{"brokerAccountId":"b1","brokerId":"alpaca","canRead":true,"canTrade":$canTrade,"companyAccountId":"c1","id":"$grantId","status":"$status"}"""

    @Test fun listDecodesGrantsAndUsesGet() {
        server.enqueue(json(envelope("[${grant()}]")))
        val out = client().accountGrants.listAccountGrants()
        val g = out.success!!.data!!.single()
        assertEquals("alpaca", g.brokerId)
        assertEquals(false, g.canTrade)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertTrue(req.url.encodedPath.endsWith("/account-grants"), req.url.encodedPath)
        assertEquals("sess_secret", req.headers["x-session-id"])
    }

    @Test fun getEncodesTheGrantIdInThePath() {
        server.enqueue(json(envelope(grant())))
        val out = client().accountGrants.getAccountGrant(grantId)
        assertEquals(grantId.toString(), out.success!!.data!!.id)
        assertTrue(server.takeRequest().url.encodedPath.endsWith("/account-grants/$grantId"))
    }

    @Test fun updateSendsOnlyTheFieldsSet() {
        server.enqueue(json(envelope(grant(canTrade = true))))
        val out = client().accountGrants.updateAccountGrant(grantId, FDXAccountGrantUpdate(canTrade = true))
        assertEquals(true, out.success!!.data!!.canTrade)
        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        val body = req.body!!.utf8()
        assertTrue(body.contains("\"canTrade\":true"), body)
        assertTrue(!body.contains("canRead") && !body.contains("expiresAt"), body)
    }

    @Test fun revokeSendsIdempotencyKeyWhenGiven() {
        server.enqueue(json(envelope(grant(status = "revoked"))))
        val out = client().accountGrants.revokeAccountGrant(grantId, idempotencyKey = "idem-1")
        assertEquals("revoked", out.success!!.data!!.status)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.url.encodedPath.endsWith("/account-grants/$grantId/revoke"), req.url.encodedPath)
        assertEquals("idem-1", req.headers["Idempotency-Key"])
    }

    @Test fun batchRevokeSendsConfirmationCountAndIds() {
        server.enqueue(json("{}"))
        client().accountGrants.batchRevokeAccountGrants(
            "idem-2",
            FDXAccountGrantBatchRevoke(FDXAccountGrantBatchRevoke.Confirmation.REVOKE_LISTED_GRANTS, 1, listOf(grantId)),
        )
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("idem-2", req.headers["Idempotency-Key"])
        val body = req.body!!.utf8()
        assertTrue(body.contains("revoke-listed-grants") && body.contains("\"declaredCount\":1") && body.contains(grantId.toString()), body)
    }

    @Test fun serverErrorSurfacesAsException() {
        server.enqueue(json("""{"error":{"code":"not_found"}}""", 404))
        assertFailsWith<Exception> { client().accountGrants.getAccountGrant(grantId) }
    }
}
