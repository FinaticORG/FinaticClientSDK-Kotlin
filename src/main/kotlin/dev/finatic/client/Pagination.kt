// Hand-written (not generated).
package dev.finatic.client

/** Lazy pagination over list envelopes. Each page is fetched when iteration reaches it. */
object Pages {
    data class Page<T>(val rows: List<T>, val meta: Map<String, Any?>?)

    /**
     * Builds a [Page] from the parts of any generated list envelope
     * (`e.error`, `e.traceId`, `e.success?.data`, `e.success?.meta`), throwing the typed
     * [FinaticApiException] when the envelope carries an error.
     */
    fun <T> page(error: Map<String, Any?>?, traceId: String?, rows: List<T>?, meta: Map<String, Any?>?): Page<T> {
        error?.let { throw envelopeException(it, traceId) }
        return Page(rows.orEmpty(), meta)
    }

    /** Follows `meta.next_page_token` while `meta.has_more`; a repeated token stops. */
    fun <T> byToken(fetch: (pageToken: String?) -> Page<T>): Sequence<T> = sequence {
        var token: String? = null
        while (true) {
            val page = fetch(token)
            yieldAll(page.rows)
            val next = page.meta?.get("next_page_token") as? String
            if (page.meta?.get("has_more") != true || next.isNullOrEmpty() || next == token) break
            token = next
        }
    }

    /** Follows `meta.next_offset` while `meta.has_more`; a non-advancing offset stops. */
    fun <T> byOffset(fetch: (offset: Int) -> Page<T>): Sequence<T> = sequence {
        var offset = 0
        while (true) {
            val page = fetch(offset)
            yieldAll(page.rows)
            val next = (page.meta?.get("next_offset") as? Number)?.toInt()
            if (page.meta?.get("has_more") != true || next == null || next <= offset) break
            offset = next
        }
    }
}
