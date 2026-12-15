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
    /** The envelope's `error.type`, when present. */
    val category: String? = null,
    /** The server's `Retry-After` hint, when present. */
    val retryAfter: Duration? = null,
) : RuntimeException(buildString {
    append("finatic: ")
    if (!code.isNullOrEmpty()) append(code).append(": ")
    append(apiMessage)
    if (statusCode != 0) append(" (HTTP ").append(statusCode).append(")")
}, cause)

/** field = error.field, else error.details.field, else first error.fields[].path, else first error.details.errors[].loc joined by ".", else first 422 detail[].loc joined by ".". */
internal fun extractErrorField(error: Map<String, Any?>?, body: Map<String, Any?>?): String? {
    fun text(v: Any?): String? = (v as? String)?.takeIf { it.isNotEmpty() }
    text(error?.get("field"))?.let { return it }
    (error?.get("details") as? Map<*, *>)?.let { text(it["field"])?.let { f -> return f } }
    ((error?.get("fields") as? List<*>)?.firstOrNull() as? Map<*, *>)?.let { text(it["path"])?.let { f -> return f } }
    val errLoc = (((error?.get("details") as? Map<*, *>)?.get("errors") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("loc") as? List<*>
    errLoc?.joinToString(".")?.takeIf { it.isNotEmpty() }?.let { return it }
    val detail = (body?.get("detail") ?: error?.get("detail")) as? List<*>
    val loc = (detail?.firstOrNull() as? Map<*, *>)?.get("loc") as? List<*>
    return loc?.joinToString(".")?.takeIf { it.isNotEmpty() }
}
