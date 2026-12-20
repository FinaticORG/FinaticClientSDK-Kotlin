// Hand-written (not generated).
package dev.finatic.client

import com.squareup.moshi.Types
import dev.finatic.client.infrastructure.Serializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8

/** Connect URL options (same query parameters as every Finatic SDK). */
data class PortalOptions @JvmOverloads constructor(
    /** Preset theme name. */
    val theme: String? = null,
    /** Custom theme, sent as base64 JSON (`theme=custom&themeObject=...`). */
    val customTheme: Map<String, Any?>? = null,
    /** Limit the list to these broker ids. */
    val brokers: List<String>? = null,
    /** "broker" or "exchange". */
    val kind: String? = null,
    /** Asset classes (AND). */
    val assetClasses: List<String>? = null,
    /** Functional capabilities (AND). */
    val capabilities: List<String>? = null,
    /** Show brokers in any of "production", "beta", "alpha". */
    val stage: List<String>? = null,
    /** Prefill the sign-in email. */
    val email: String? = null,
    /** "light" or "dark". */
    val mode: String? = null,
    /** Alias of [assetClasses]; both are merged (classes first) and de-duplicated. */
    val assetTypes: List<String>? = null,
)

object PortalUrls {
    private val listType = Types.newParameterizedType(List::class.java, String::class.java)
    private val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)

    /** Apply [options] to a portal URL returned by the API. */
    fun build(portalUrl: String, options: PortalOptions): String {
        val url = portalUrl.toHttpUrlOrNull()
            // The portal URL is a secret: never put it in the message.
            ?: throw IllegalArgumentException("Invalid portal URL received from API")
        val b = url.newBuilder()
        when {
            options.customTheme != null -> {
                val json = Serializer.moshi.adapter<Map<String, Any?>>(mapType).toJson(options.customTheme)
                b.setQueryParameter("theme", "custom")
                b.setQueryParameter("themeObject", json.encodeUtf8().base64())
            }
            !options.theme.isNullOrEmpty() -> b.setQueryParameter("theme", options.theme)
        }
        if (!options.brokers.isNullOrEmpty()) {
            val json = Serializer.moshi.adapter<List<String>>(listType).toJson(options.brokers)
            b.setQueryParameter("brokers", json.encodeUtf8().base64())
        }
        if (!options.kind.isNullOrEmpty()) b.setQueryParameter("type", options.kind)
        dedupe(options.assetClasses.orEmpty() + options.assetTypes.orEmpty()).takeIf { it.isNotEmpty() }?.let { b.setQueryParameter("asset_classes", it.joinToString(",")) }
        dedupe(options.capabilities).takeIf { it.isNotEmpty() }?.let { b.setQueryParameter("functional_capabilities", it.joinToString(",")) }
        if (!options.stage.isNullOrEmpty()) b.setQueryParameter("stage", options.stage.joinToString(","))
        if (!options.email.isNullOrEmpty()) b.setQueryParameter("email", options.email)
        if (!options.mode.isNullOrEmpty()) b.setQueryParameter("mode", options.mode)
        return b.build().toString()
    }

    private fun dedupe(values: List<String>?): List<String> =
        values.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}
