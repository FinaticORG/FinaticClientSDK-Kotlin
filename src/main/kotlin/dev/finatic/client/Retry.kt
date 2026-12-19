// Hand-written (not generated).
package dev.finatic.client

import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.min
import kotlin.random.Random

/** Retry policy shared by every Finatic SDK. */
object FinaticRetry {
    /** Retries after the first attempt. */
    const val DEFAULT_MAX_RETRIES = 3
    const val BASE_DELAY_MS = 500L
    const val MAX_BACKOFF_MS = 8_000L
    /** A Retry-After longer than this ends retrying; the response is returned as is. */
    const val RETRY_AFTER_MAX_MS = 60_000L

    val RETRYABLE_STATUSES = setOf(429, 502, 503, 504)

    /**
     * True when the request may be sent again without risking a duplicate effect:
     * GET/HEAD/OPTIONS always, POST/PUT/PATCH/DELETE only with a non-blank Idempotency-Key.
     */
    fun isRetryableRequest(method: String, headers: Headers): Boolean = when (method.uppercase(Locale.US)) {
        "GET", "HEAD", "OPTIONS" -> true
        "POST", "PUT", "PATCH", "DELETE" -> !headers["Idempotency-Key"].isNullOrBlank()
        else -> false
    }

    /** Milliseconds a Retry-After value asks for (delta-seconds or HTTP-date); null if absent/unparseable. */
    fun parseRetryAfter(value: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return (maxOf(0.0, it) * 1000).toLong() }
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val at = try { format.parse(text)?.time } catch (_: java.text.ParseException) { null } ?: return null
        return maxOf(0L, at - nowMillis)
    }

    /** Full-jitter exponential backoff for retry number [attempt] (0-based). */
    fun backoffDelayMillis(attempt: Int, random: () -> Double = { Random.nextDouble() }): Long {
        val ceiling = if (attempt >= 5) MAX_BACKOFF_MS else min(MAX_BACKOFF_MS, BASE_DELAY_MS shl attempt)
        return (random() * ceiling).toLong()
    }
}

/**
 * OkHttp application interceptor that retries idempotent requests on 429/502/503/504
 * and connection errors. Writes without an Idempotency-Key are never retried.
 */
class FinaticRetryInterceptor(
    maxRetries: Int = FinaticRetry.DEFAULT_MAX_RETRIES,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val random: () -> Double = { Random.nextDouble() },
    private val now: () -> Long = System::currentTimeMillis,
) : Interceptor {
    val maxRetries: Int = maxOf(0, maxRetries)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body
        val retryable = maxRetries > 0 &&
            FinaticRetry.isRetryableRequest(request.method, request.headers) &&
            (body == null || !body.isOneShot())
        var attempt = 0
        while (true) {
            val response: Response
            try {
                response = chain.proceed(request)
            } catch (e: IOException) {
                // No response at all: connection refused/reset, DNS, timeout. A cancelled
                // call surfaces as an IOException too; do not retry it.
                if (!retryable || attempt >= maxRetries || chain.call().isCanceled() ||
                    (e is InterruptedIOException && Thread.currentThread().isInterrupted)
                ) throw e
                pause(FinaticRetry.backoffDelayMillis(attempt, random))
                attempt++
                continue
            }
            if (!retryable || attempt >= maxRetries || response.code !in FinaticRetry.RETRYABLE_STATUSES) {
                return response
            }
            val retryAfter = FinaticRetry.parseRetryAfter(response.header("Retry-After"), now())
            val delay = when {
                retryAfter == null -> FinaticRetry.backoffDelayMillis(attempt, random)
                retryAfter <= FinaticRetry.RETRY_AFTER_MAX_MS -> retryAfter
                else -> return response
            }
            response.close()
            pause(delay)
            attempt++
        }
    }

    private fun pause(ms: Long) {
        try {
            sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("retry wait interrupted")
        }
    }
}
