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

    /** Error code when `has_more` is true but there is no usable cursor to continue with. */
    const val PAGINATION_STALLED = "PAGINATION_STALLED"

    private fun stalled(why: String) = FinaticApiException(
        0, PAGINATION_STALLED, "listing incomplete: has_more is true but $why", null, emptyMap(),
        category = "INTERNAL",
    )

    /**
     * Follows `meta.next_page_token` while `meta.has_more`. A missing, empty or already-seen token
     * throws [FinaticApiException] with code [PAGINATION_STALLED] rather than ending early, so a
     * truncated listing never looks complete.
     */
    fun <T> byToken(fetch: (pageToken: String?) -> Page<T>): Sequence<T> = sequence {
        var token: String? = null
        val seen = HashSet<String>()
        while (true) {
            val page = fetch(token)
            yieldAll(page.rows)
            if (page.meta?.get("has_more") != true) break
            val next = page.meta?.get("next_page_token") as? String
            if (next.isNullOrEmpty()) throw stalled("next_page_token is missing")
            if (!seen.add(next)) throw stalled("next_page_token repeats an earlier page")
            token = next
        }
    }

    /**
     * Follows `meta.next_offset` while `meta.has_more`. A missing or non-advancing offset throws
     * [FinaticApiException] with code [PAGINATION_STALLED].
     */
    fun <T> byOffset(fetch: (offset: Int) -> Page<T>): Sequence<T> = sequence {
        var offset = 0
        while (true) {
            val page = fetch(offset)
            yieldAll(page.rows)
            if (page.meta?.get("has_more") != true) break
            val next = (page.meta?.get("next_offset") as? Number)?.toInt() ?: throw stalled("next_offset is missing")
            if (next <= offset) throw stalled("next_offset does not advance")
            offset = next
        }
    }
}
