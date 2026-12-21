// Hand-written (not generated).
package dev.finatic.client

import java.time.Duration

/**
 * The one error type of this SDK: an `{"error": {...}}` envelope, a non-2xx response, or a
 * network failure. [statusCode] is the HTTP status; 0 when the envelope came back on a 2xx
 * response or no response arrived at all.
 */
class FinaticApiException(
    val statusCode: Int,
    val code: String?,
    val apiMessage: String,
    val traceId: String?,
    val details: Map<String, Any?>,
    cause: Throwable? = null,
    /** The request field the error is about, when the API names one. */
    val field: String? = null,
    /**
     * Stable category: AUTHENTICATION, AUTHORIZATION, VALIDATION, RATE_LIMITED, REAUTH_REQUIRED,
     * PROVIDER_ERROR, CONFLICT, NOT_FOUND or INTERNAL (see [normalizeErrorCategory]).
     */
    val category: String? = null,
    /** The server's `Retry-After` hint, when present. */
    val retryAfter: Duration? = null,
) : RuntimeException(buildString {
    append("finatic: ")
    if (!code.isNullOrEmpty()) append(code).append(": ")
    append(apiMessage)
    if (statusCode != 0) append(" (HTTP ").append(statusCode).append(")")
}, cause) {
    /** True for the statuses the transport retries (429, 502, 503, 504): trying again later may succeed. */
    val retryable: Boolean get() = statusCode in FinaticRetry.RETRYABLE_STATUSES
}

internal val ERROR_CATEGORIES = setOf(
    "AUTHENTICATION", "AUTHORIZATION", "VALIDATION", "RATE_LIMITED", "REAUTH_REQUIRED",
    "PROVIDER_ERROR", "CONFLICT", "NOT_FOUND", "INTERNAL",
)

private val LEGACY_CODE_CATEGORIES = mapOf(
    "AUTH_ERROR" to "AUTHENTICATION",
    "ACCESS_DENIED" to "AUTHORIZATION",
    "VALIDATION_ERROR" to "VALIDATION",
    "SESSION_NOT_FOUND" to "NOT_FOUND",
    "ACCOUNT_NOT_FOUND" to "NOT_FOUND",
)

private val STATUS_CATEGORIES = mapOf(
    401 to "AUTHENTICATION", 403 to "AUTHORIZATION", 404 to "NOT_FOUND",
    409 to "CONFLICT", 422 to "VALIDATION", 429 to "RATE_LIMITED",
)

/**
 * The stable category of an error: the category the API sent when valid, else the code when it
 * is a category, else a legacy code, else REAUTH_REQUIRED / PROVIDER_ERROR from the message,
 * else by HTTP status, else INTERNAL.
 */
internal fun normalizeErrorCategory(error: Map<String, Any?>?, status: Int): String {
    fun text(v: Any?): String? = (v as? String)?.takeIf { it.isNotEmpty() }
    (text(error?.get("category")) ?: text(error?.get("type")))?.takeIf { it in ERROR_CATEGORIES }?.let { return it }
    val code = text(error?.get("code"))
    if (code != null) {
        if (code in ERROR_CATEGORIES) return code
        LEGACY_CODE_CATEGORIES[code]?.let { return it }
    }
    val message = (error?.get("message") as? String).orEmpty().lowercase()
    if ("reauth" in message || "re-authoriz" in message) return "REAUTH_REQUIRED"
    if ("provider" in message || "broker" in message) return "PROVIDER_ERROR"
    return STATUS_CATEGORIES[status] ?: "INTERNAL"
}

/** A validation `loc` joined by "."; integral JSON numbers (Long, BigDecimal such as `0.0`, Double) print as integers. */
private fun joinLoc(loc: List<*>): String = loc.joinToString(".") {
    when {
        it is java.math.BigDecimal && it.stripTrailingZeros().scale() <= 0 -> it.toBigInteger().toString()
        it is Double && it % 1.0 == 0.0 -> it.toLong().toString()
        else -> it.toString()
    }
}

/** field = error.field, else error.details.field, else first error.fields[].path, else first error.details.errors[].loc joined by ".", else first 422 detail[].loc joined by ".". */
internal fun extractErrorField(error: Map<String, Any?>?, body: Map<String, Any?>?): String? {
    fun text(v: Any?): String? = (v as? String)?.takeIf { it.isNotEmpty() }
    text(error?.get("field"))?.let { return it }
    (error?.get("details") as? Map<*, *>)?.let { text(it["field"])?.let { f -> return f } }
    (error?.get("fields") as? List<*>)?.forEach { item ->
        text((item as? Map<*, *>)?.get("path"))?.let { return it }
    }
    val errLoc = (((error?.get("details") as? Map<*, *>)?.get("errors") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("loc") as? List<*>
    errLoc?.let(::joinLoc)?.takeIf { it.isNotEmpty() }?.let { return it }
    val detail = (body?.get("detail") ?: error?.get("detail")) as? List<*>
    val loc = (detail?.firstOrNull() as? Map<*, *>)?.get("loc") as? List<*>
    return loc?.let(::joinLoc)?.takeIf { it.isNotEmpty() }
}
