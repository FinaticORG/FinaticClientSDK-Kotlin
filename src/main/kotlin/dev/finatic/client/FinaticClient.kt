// Hand-written (not generated).
package dev.finatic.client

import com.squareup.moshi.Types
import dev.finatic.client.apis.AccountGrantsApi
import dev.finatic.client.apis.AccountsApi
import dev.finatic.client.apis.IntegrationsApi
import dev.finatic.client.apis.RealtimeApi
import dev.finatic.client.apis.SessionApi
import dev.finatic.client.infrastructure.ClientError
import dev.finatic.client.infrastructure.ClientException
import dev.finatic.client.infrastructure.Serializer
import dev.finatic.client.infrastructure.ServerError
import dev.finatic.client.infrastructure.ServerException
import dev.finatic.client.models.AccountOrderCommandRequest
import dev.finatic.client.models.FDXBrokerOrderCommandResult
import dev.finatic.client.models.FinaticEnvironment
import dev.finatic.client.models.SessionStartRequest
import dev.finatic.client.models.SessionStatus
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.time.Duration

/** Live or sandbox data (`X-Finatic-Environment`). Broker paper/sim accounts stay live. */
enum class Environment(val wire: String) { LIVE("live"), SANDBOX("sandbox") }

/** Result of [FinaticClient.startSession]. */
data class FinaticSession(
    val sessionId: String,
    val companyId: String,
    /** Set only when [authenticated]. */
    val userId: String?,
    val status: SessionStatus,
    /** True for an `active` session carrying the server-authoritative user id; account reads need it. */
    val authenticated: Boolean,
    val providedUserIdRejected: Boolean,
    val portalConnectionManagementPending: Boolean,
) {
    /** The session id is a bearer credential: never print it. */
    override fun toString(): String =
        "FinaticSession(sessionId=[redacted], companyId=$companyId, userId=$userId, status=$status, " +
            "authenticated=$authenticated, providedUserIdRejected=$providedUserIdRejected, " +
            "portalConnectionManagementPending=$portalConnectionManagementPending)"
}

/**
 * Finatic mobile client. Session-based: your backend mints a one-time token with its
 * company API key (server SDK `getToken`) and hands it to the app. No API key ever
 * lives in the app.
 *
 * Calls are blocking; run them off the main thread (for example
 * `withContext(Dispatchers.IO)`).
 *
 * [userAgent] must stay stable for the life of a session: sessions are device-bound
 * (User-Agent, Accept-Language, Sec-CH-UA, Sec-CH-UA-Platform).
 */
class FinaticClient @JvmOverloads constructor(
    baseUrl: String = DEFAULT_BASE_URL,
    environment: Environment? = null,
    maxRetries: Int = FinaticRetry.DEFAULT_MAX_RETRIES,
    val userAgent: String = FinaticSdk.HEADER_VALUE,
    base: OkHttpClient = OkHttpClient(),
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://api.finatic.dev"
    }

    val baseUrl: String = baseUrl.trimEnd('/')

    /**
     * The explicit constructor option, or null: no `X-Finatic-Environment` header is sent and the
     * API uses the session's own environment (set by the company API key that created it).
     * One-time tokens are opaque UUIDs, so the environment is never guessed from them.
     */
    val environment: Environment? = environment

    private val apiBase: HttpUrl? = this.baseUrl.toHttpUrlOrNull()

    @Volatile
    var sessionId: String? = null
        private set

    @Volatile
    var companyId: String? = null
        private set

    @Volatile
    var userId: String? = null
        private set

    /**
     * OkHttp client used by every generated API: adds X-Finatic-SDK, the stable
     * User-Agent, x-session-id and X-Finatic-Environment, and retries idempotent requests.
     */
    val http: OkHttpClient = base.newBuilder()
        .addInterceptor { chain ->
            val original = chain.request()
            val builder = original.newBuilder()
                .header(FinaticSdk.HEADER_NAME, FinaticSdk.HEADER_VALUE)
                .header("User-Agent", userAgent)
            // The session id is a bearer credential: only the API host gets it. A realtime ticket URL or any
            // redirect may point elsewhere.
            if (sameOrigin(original.url, apiBase)) {
                sessionId?.let { builder.header("x-session-id", it) }
            }
            if (original.header("x-request-id") == null) {
                builder.header("x-request-id", java.util.UUID.randomUUID().toString())
            }
            val env = this.environment
            if (env != null && original.header("X-Finatic-Environment") == null) {
                builder.header("X-Finatic-Environment", env.wire)
            }
            chain.proceed(builder.build())
        }
        .addInterceptor(FinaticRetryInterceptor(maxRetries))
        .build()

    /** Generated account, order, position, balance and transaction operations. */
    val accounts: AccountsApi by lazy { AccountsApi(this.baseUrl, http) }
    val accountGrants: AccountGrantsApi by lazy { AccountGrantsApi(this.baseUrl, http) }
    val session: SessionApi by lazy { SessionApi(this.baseUrl, http) }
    val integrations: IntegrationsApi by lazy { IntegrationsApi(this.baseUrl, http) }
    private val realtimeApi: RealtimeApi by lazy { RealtimeApi(this.baseUrl, http) }

    private fun sessionEnvironment(): FinaticEnvironment? = when (environment) {
        Environment.LIVE -> FinaticEnvironment.LIVE
        Environment.SANDBOX -> FinaticEnvironment.SANDBOX
        null -> null
    }

    /**
     * Exchange the one-time token from your backend (90-second TTL) for a session.
     * Pass the portal user id to resume an authenticated session for account reads.
     */
    @JvmOverloads
    fun startSession(oneTimeToken: String, userId: String? = null): FinaticSession {
        require(oneTimeToken.isNotBlank()) { "oneTimeToken is required (mint it on your backend)" }
        val envelope = finaticCall {
            session.startSession(
                oneTimeToken,
                xFinaticEnvironment = sessionEnvironment(),
                sessionStartRequest = userId?.let { SessionStartRequest(userId = it) },
            )
        }
        envelope.error?.let { throw envelopeException(it, envelope.traceId) }
        val data = envelope.success?.`data` ?: throw FinaticApiException(0, "INTERNAL", "start session returned no data", envelope.traceId, emptyMap(), category = "INTERNAL")
        val authenticated = data.status == SessionStatus.ACTIVE && !data.userId.isNullOrEmpty()
        val result = FinaticSession(
            sessionId = data.sessionId,
            companyId = data.companyId,
            userId = if (authenticated) data.userId else null,
            status = data.status,
            authenticated = authenticated,
            providedUserIdRejected = data.providedUserIdRejected == true,
            portalConnectionManagementPending = data.portalConnectionManagementPending == true,
        )
        this.sessionId = result.sessionId
        this.companyId = result.companyId
        this.userId = result.userId
        return result
    }

    /** Reuse a session id you persisted (for example in EncryptedSharedPreferences). */
    fun setSession(sessionId: String) {
        this.sessionId = sessionId
    }

    /** Forget the session. */
    @Synchronized
    fun clearSession() {
        realtimeClient?.close()
        realtimeClient = null
        sessionId = null
        companyId = null
        userId = null
    }

    private fun requireSession(): String =
        sessionId ?: throw IllegalStateException("Session not started. Call startSession() first.")

    /** Hosted Connect URL for the current session. Open it in a Custom Tab / ASWebAuthenticationSession; treat it as secret. */
    @JvmOverloads
    fun getPortalUrl(options: PortalOptions = PortalOptions()): String {
        val id = requireSession()
        val envelope = finaticCall { session.getPortalUrl(id, sessionEnvironment()) }
        envelope.error?.let { throw envelopeException(it, envelope.traceId) }
        val url = envelope.success?.`data`?.portalUrl
            ?: throw FinaticApiException(0, "INTERNAL", "Invalid portal URL response: missing portal_url", envelope.traceId, emptyMap(), category = "INTERNAL")
        return PortalUrls.build(url, options)
    }

    /** The user id bound to the current session (after Connect completes). */
    fun getSessionUser(): String {
        val id = requireSession()
        val envelope = finaticCall { session.getSessionUser(id, sessionEnvironment()) }
        envelope.error?.let { throw envelopeException(it, envelope.traceId) }
        val user = envelope.success?.`data`?.userId
            ?: throw FinaticApiException(0, "INTERNAL", "session has no user yet", envelope.traceId, emptyMap(), category = "INTERNAL")
        userId = user
        return user
    }

    /**
     * Place an order. [order] is the broker order payload (standard fields such as
     * `symbol`, `assetType`, `orderType`, `action`, `orderQty`, `timeInForce` plus any provider-specific fields; see
     * `accounts.getOrderSchemas`). It is sent as `{"order": ...}`. [idempotencyKey] is
     * required and makes the call safe to retry.
     */
    @JvmOverloads
    fun placeOrder(accountId: String, order: Map<String, Any>, idempotencyKey: String, broker: String? = null): FDXBrokerOrderCommandResult {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey is required" }
        val e = finaticCall { accounts.placeOrder(uuid(accountId), idempotencyKey, AccountOrderCommandRequest(order = prepareEventContractOrder(normalizeOrderAssetType(order)), broker = broker)) }
        e.error?.let { throw envelopeException(it, e.traceId) }
        return e.success?.`data` ?: throw FinaticApiException(0, "INTERNAL", "place order returned no data", e.traceId, emptyMap(), category = "INTERNAL")
    }

    /** Modify an order (cancel-replace where the broker has no native modify). Same payload rules as [placeOrder]. */
    @JvmOverloads
    fun modifyOrder(accountId: String, orderId: String, order: Map<String, Any>, idempotencyKey: String, broker: String? = null): FDXBrokerOrderCommandResult {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey is required" }
        val e = finaticCall { accounts.modifyOrder(uuid(accountId), orderId, idempotencyKey, AccountOrderCommandRequest(order = prepareEventContractOrder(normalizeOrderAssetType(order)), broker = broker)) }
        e.error?.let { throw envelopeException(it, e.traceId) }
        return e.success?.`data` ?: throw FinaticApiException(0, "INTERNAL", "modify order returned no data", e.traceId, emptyMap(), category = "INTERNAL")
    }

    /** Cancel an order. [idempotencyKey] is required and makes the call safe to retry. */
    @JvmOverloads
    fun cancelOrder(accountId: String, orderId: String, idempotencyKey: String, broker: String? = null): FDXBrokerOrderCommandResult {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey is required" }
        val e = finaticCall { accounts.cancelOrder(uuid(accountId), orderId, idempotencyKey, broker = broker) }
        e.error?.let { throw envelopeException(it, e.traceId) }
        return e.success?.`data` ?: throw FinaticApiException(0, "INTERNAL", "cancel order returned no data", e.traceId, emptyMap(), category = "INTERNAL")
    }

    private var realtimeClient: RealtimeClient? = null

    /**
     * Realtime event stream (beta) for the signed-in end user; needs a started session. One
     * shared client per [FinaticClient]; it opens its socket on the first subscription.
     */
    @Synchronized
    fun realtime(): RealtimeClient {
        requireSession()
        return realtimeClient ?: RealtimeClient(
            getTicket = {
                val e = finaticCall { realtimeApi.createRealtimeTicket() }
                e.error?.let { throw envelopeException(it, e.traceId) }
                val t = e.success?.`data` ?: throw FinaticApiException(0, "INTERNAL", "realtime ticket returned no data", e.traceId, emptyMap(), category = "INTERNAL")
                RealtimeTicket(t.ticket, t.url, t.expiresAt)
            },
            socketFactory = OkHttpRealtimeSocketFactory(http),
        ).also { realtimeClient = it }
    }

    // Pagination (blocking sequences; each page is fetched lazily).

    /** Every order of an account, following `meta.next_page_token`. */
    @JvmOverloads
    fun orders(accountId: String, limit: Int? = null) = Pages.byToken { token ->
        val e = finaticCall { accounts.listOrders(uuid(accountId), limit = limit, offset = null, pageToken = token) }
        Pages.page(e.error, e.traceId, e.success?.`data`, e.success?.meta)
    }

    /** Every position of an account. */
    @JvmOverloads
    fun positions(accountId: String, limit: Int? = null) = Pages.byToken { token ->
        val e = finaticCall { accounts.listPositions(uuid(accountId), limit = limit, offset = null, pageToken = token) }
        Pages.page(e.error, e.traceId, e.success?.`data`, e.success?.meta)
    }

    /** Every balance row of an account. */
    @JvmOverloads
    fun balances(accountId: String, limit: Int? = null) = Pages.byToken { token ->
        val e = finaticCall { accounts.listBalances(uuid(accountId), limit = limit, offset = null, pageToken = token) }
        Pages.page(e.error, e.traceId, e.success?.`data`, e.success?.meta)
    }

    /** Every transaction of an account. */
    @JvmOverloads
    fun transactions(accountId: String, limit: Int? = null) = Pages.byToken { token ->
        val e = finaticCall { accounts.listTransactions(uuid(accountId), limit = limit, offset = null, pageToken = token) }
        Pages.page(e.error, e.traceId, e.success?.`data`, e.success?.meta)
    }

    /** Every fill of an order, following `meta.next_offset` (limit <= 1000). */
    @JvmOverloads
    fun orderFills(accountId: String, orderId: String, limit: Int? = null) = Pages.byOffset { offset ->
        val e = finaticCall { accounts.listOrderFills(uuid(accountId), orderId, limit = limit, offset = offset.takeIf { it > 0 }) }
        Pages.page(e.error, e.traceId, e.success?.`data`, e.success?.meta)
    }

    private fun uuid(accountId: String): java.util.UUID = try {
        java.util.UUID.fromString(accountId)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("accountId must be a UUID: $accountId", e)
    }
}

/** Same scheme family (http/https, ws/wss normalise to http/https in OkHttp), host and port as the API base. */
internal fun sameOrigin(url: HttpUrl, base: HttpUrl?): Boolean =
    base != null && url.scheme == base.scheme && url.host.equals(base.host, ignoreCase = true) && url.port == base.port

private val errorMapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)

internal fun envelopeException(
    error: Map<String, Any?>,
    traceId: String?,
    statusCode: Int = 0,
    cause: Throwable? = null,
    body: Map<String, Any?>? = null,
    retryAfter: Duration? = null,
): FinaticApiException {
    // An error envelope inside an HTTP 2xx: the envelope's own status is the real one.
    val status = if (statusCode != 0) statusCode else envelopeStatus(error["status"])
    val category = normalizeErrorCategory(error, status)
    return FinaticApiException(
        statusCode = status,
        code = (error["code"] as? String)?.takeIf { it.isNotEmpty() } ?: category,
        apiMessage = (error["message"] as? String) ?: "request failed",
        traceId = traceId ?: (error["trace_id"] as? String)?.takeIf { it.isNotEmpty() },
        details = error,
        cause = cause,
        field = extractErrorField(error, body),
        category = category,
        retryAfter = retryAfter,
    )
}

private fun envelopeStatus(value: Any?): Int = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().toIntOrNull() ?: 0
    else -> 0
}

/** FastAPI's `detail`: a string, or a list of `{loc, msg}` whose first `msg` is the useful text. */
private fun detailMessage(parsed: Map<String, Any?>?): String? = when (val d = parsed?.get("detail")) {
    is String -> d.ifBlank { null }
    is List<*> -> ((d.firstOrNull() as? Map<*, *>)?.get("msg") as? String)?.ifBlank { null }
    else -> null
}

/**
 * Runs a generated call, turning generated HTTP exceptions and network failures into
 * [FinaticApiException]. Every generated call, present and future, can be wrapped this way.
 */
fun <T> finaticCall(block: () -> T): T {
    try {
        return block()
    } catch (e: ClientException) {
        throw httpException(e.statusCode, (e.response as? ClientError<*>)?.body as? String, (e.response as? ClientError<*>)?.headers, e)
    } catch (e: ServerException) {
        throw httpException(e.statusCode, (e.response as? ServerError<*>)?.body as? String, (e.response as? ServerError<*>)?.headers, e)
    } catch (e: IOException) {
        throw FinaticApiException(0, "network_error", e.message ?: "network error", null, emptyMap(), e, category = "INTERNAL")
    }
}

internal fun httpException(status: Int, body: String?, headers: Map<String, List<String>>?, cause: Throwable): FinaticApiException {
    val parsed: Map<String, Any?>? = try {
        body?.let { Serializer.moshi.adapter<Map<String, Any?>>(errorMapType).fromJson(it) }
    } catch (_: Exception) {
        null
    }
    @Suppress("UNCHECKED_CAST")
    val error = parsed?.get("error") as? Map<String, Any?>
    fun header(name: String) = headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    val traceId = (parsed?.get("trace_id") as? String)?.takeIf { it.isNotEmpty() }
        ?: (error?.get("trace_id") as? String)?.takeIf { it.isNotEmpty() }
        ?: header("X-Trace-Id")?.takeIf { it.isNotBlank() }
        ?: header("X-Request-Id")?.takeIf { it.isNotBlank() }
    val retryAfter = header("Retry-After")
        ?.let { FinaticRetry.parseRetryAfter(it) }
        ?.let { Duration.ofMillis(it) }
    return if (error != null) {
        envelopeException(error, traceId, status, cause, parsed, retryAfter)
    } else {
        val message = (parsed?.get("message") as? String)?.ifBlank { null }
            ?: detailMessage(parsed)
            ?: body?.take(500)?.ifBlank { null } ?: "HTTP $status"
        val category = normalizeErrorCategory(mapOf("message" to message), status)
        FinaticApiException(
            status, category, message, traceId, mapOf("body" to body), cause,
            field = extractErrorField(null, parsed), category = category, retryAfter = retryAfter,
        )
    }
}

/** A fresh Idempotency-Key for an order call. Store it with the order intent so a retry reuses it. */
fun newIdempotencyKey(): String = java.util.UUID.randomUUID().toString()

/** The canonical lowercase asset types the order API accepts (the wire contract). */
internal val ORDER_ASSET_TYPES = setOf("equity", "equity_option", "crypto", "future", "future_option", "forex", "bond", "cfd", "event_contract")

/** Thrown before any request is sent when an Event Contract order lacks required intent. */
class EventContractOrderValidationException(message: String) : IllegalArgumentException(message)

/**
 * Event Contract orders (`assetType` `event_contract`, any case or surrounding spaces) need `positionEffect` /
 * `position_effect` of `open` or `close` (any case); it is sent lowercase and the asset type canonical, and
 * anything else fails locally before a request is made. Other asset types pass through unchanged; the API stays
 * the authority for entitlement, closing-only state and provider enablement. Same rule as the Node SDK
 * (`prepareEventContractOrderBody`). Never mutates the caller's map.
 */
internal fun prepareEventContractOrder(order: Map<String, Any>): Map<String, Any> {
    val assetKey = if ("assetType" in order) "assetType" else "asset_type"
    if ((order[assetKey] as? String)?.trim()?.lowercase() != EVENT_CONTRACT_ASSET_TYPE) return order
    val effectKey = if ("positionEffect" in order) "positionEffect" else "position_effect"
    val effect = (order[effectKey] as? String)?.trim()?.lowercase().orEmpty()
    if (effect != "open" && effect != "close") {
        throw EventContractOrderValidationException(
            "Event Contract orders require positionEffect \"open\" or \"close\"; no request was sent."
        )
    }
    return order.toMutableMap().also { it[assetKey] = EVENT_CONTRACT_ASSET_TYPE; it[effectKey] = effect }
}

private const val EVENT_CONTRACT_ASSET_TYPE = "event_contract"

/** Deprecated uppercase public names (`FDXAssetType` values) and their wire values; `OPTION` is `equity_option`. */
private val ORDER_ASSET_TYPE_ALIASES = mapOf("OPTION" to "equity_option")

/** The wire value for a known asset type (canonical or an uppercase read-model name), else null. */
internal fun toOrderAssetTypeWire(value: Any?): String? {
    val text = (value as? String)?.trim() ?: return null
    ORDER_ASSET_TYPE_ALIASES[text.uppercase()]?.let { return it }
    return text.lowercase().takeIf { it in ORDER_ASSET_TYPES }
}

/**
 * Rewrites a known `assetType` / `asset_type` (for example `EQUITY` copied from a read model) to the lowercase
 * wire value. Unknown values pass through unchanged: the API stays the authority. Never mutates the caller's map.
 */
internal fun normalizeOrderAssetType(order: Map<String, Any>): Map<String, Any> {
    var out: MutableMap<String, Any>? = null
    for (key in listOf("assetType", "asset_type")) {
        val wire = toOrderAssetTypeWire(order[key]) ?: continue
        if (wire != order[key]) { out = (out ?: order.toMutableMap()).also { it[key] = wire } }
    }
    return out ?: order
}
