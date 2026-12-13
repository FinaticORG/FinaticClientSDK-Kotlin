package dev.finatic.example

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import dev.finatic.client.FinaticApiException
import dev.finatic.client.FinaticClient
import dev.finatic.client.PortalOptions
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Minimal consumer: get a one-time token from YOUR backend (it holds the API key),
 * start a session, then open hosted Connect. Network calls run off the main thread.
 */
class MainActivity : Activity() {
    // One client per signed-in user; keep the User-Agent stable (sessions are device-bound).
    private val finatic by lazy {
        FinaticClient(userAgent = "FinaticExample/1.0 (Android ${Build.VERSION.RELEASE})")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { text = "Connecting..." }
        setContentView(status)
        thread {
            val message = try {
                val token = fetchOneTimeTokenFromYourBackend()
                finatic.startSession(token)
                val portalUrl = finatic.getPortalUrl(PortalOptions(mode = "dark"))
                runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(portalUrl))) }
                "Opened Connect"
            } catch (e: FinaticApiException) {
                "Finatic error: ${e.code ?: e.statusCode}"
            } catch (e: IOException) {
                "Network error: ${e.message}"
            }
            runOnUiThread { status.text = message }
        }
    }

    /** Replace with a call to your backend, which calls the server SDK's getToken(). */
    private fun fetchOneTimeTokenFromYourBackend(): String =
        throw IOException("wire fetchOneTimeTokenFromYourBackend() to your backend")
}
