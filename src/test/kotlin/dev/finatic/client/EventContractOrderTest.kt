package dev.finatic.client

import com.squareup.moshi.Types
import dev.finatic.client.infrastructure.Serializer
import mockwebserver3.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** COV15-23: Event Contract intent validation, same rule as the Node SDK (prepareEventContractOrderBody). */
class EventContractOrderTest {
    private val server = MockWebServer()

    @BeforeTest fun start() = server.start()
    @AfterTest fun stop() = server.close()

    private val result = envelope(
        """{"action":"PLACE","accepted":true,"order":{"orderId":"o1","accountId":"$ACCT","status":"submitted"}}"""
    )

    private fun order(assetType: Any, effect: Any? = null) = buildMap<String, Any> {
        put("assetType", assetType); put("orderType", "limit"); put("action", "buy"); put("symbol", "EVT-YES-42")
        put("orderQty", 2); put("price", "0.42")
        if (effect != null) put("positionEffect", effect)
    }

    @Test fun normalizesAssetTypeAndEffectOnTheWire() {
        for (asset in listOf("EVENT_CONTRACT", "event_contract", " Event_Contract ")) {
            server.enqueue(json(result))
            val client = FinaticClient(server.baseUrl()).apply { setSession("s") }
            client.placeOrder(ACCT, order(asset, "OPEN"), "idem")
            @Suppress("UNCHECKED_CAST")
            val sent = Serializer.moshi.adapter<Map<String, Any?>>(Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))
                .fromJson(server.takeRequest().body!!.utf8())!!["order"] as Map<String, Any?>
            assertEquals("event_contract", sent["assetType"], asset)
            assertEquals("open", sent["positionEffect"], asset)
        }
    }

    @Test fun rejectsMissingOrInvalidIntentBeforeAnyRequest() {
        val client = FinaticClient(server.baseUrl()).apply { setSession("s") }
        for (effect in listOf(null, "hold", "", 1)) {
            assertFailsWith<EventContractOrderValidationException>("$effect") { client.placeOrder(ACCT, order("EVENT_CONTRACT", effect), "idem") }
            assertFailsWith<EventContractOrderValidationException>("$effect") { client.modifyOrder(ACCT, "o1", order("event_contract", effect), "idem") }
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun snakeCaseKeysAreHonoured() {
        assertEquals(
            mapOf("asset_type" to "event_contract", "position_effect" to "close"),
            prepareEventContractOrder(mapOf("asset_type" to "EVENT_CONTRACT", "position_effect" to " Close ")),
        )
        assertFailsWith<EventContractOrderValidationException> { prepareEventContractOrder(mapOf("asset_type" to "event_contract")) }
    }

    @Test fun otherAssetTypesPassThroughUntouched() {
        val equity = mapOf<String, Any>("assetType" to "equity", "symbol" to "AAPL")
        assertSame(equity, prepareEventContractOrder(equity))
        val none = mapOf<String, Any>("symbol" to "AAPL")
        assertSame(none, prepareEventContractOrder(none))
    }

    @Test fun theCallersMapIsNotMutated() {
        val input = order("EVENT_CONTRACT", "OPEN")
        val copy = input.toMap()
        prepareEventContractOrder(input)
        assertEquals(copy, input)
    }
}
