// Hand-written (not generated).
package dev.finatic.client

/**
 * An API error: either an `{"error": {...}}` envelope or a non-2xx response.
 * [statusCode] is 0 when the envelope came back on a 2xx response.
 */
class FinaticApiException(
    val statusCode: Int,
    val code: String?,
    val apiMessage: String,
    val traceId: String?,
    val details: Map<String, Any?>,
    cause: Throwable? = null,
) : RuntimeException(buildString {
    append("finatic: ")
    if (!code.isNullOrEmpty()) append(code).append(": ")
    append(apiMessage)
    if (statusCode != 0) append(" (HTTP ").append(statusCode).append(")")
}, cause)
