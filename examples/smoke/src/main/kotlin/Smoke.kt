// Smoke test against the Prism mock (mock/run.sh client). CI runs it.
import dev.finatic.client.FinaticClient
import dev.finatic.client.PortalOptions
import kotlin.system.exitProcess

fun main() {
    val base = System.getenv("FINATIC_BASE_URL") ?: "http://127.0.0.1:4010"
    // In an app the one-time token comes from your backend (server SDK getToken()).
    val finatic = FinaticClient(base, maxRetries = 0)
    val session = finatic.startSession("ott_mock_123")
    val portal = finatic.getPortalUrl(PortalOptions(mode = "dark"))
    val accounts = finatic.accounts.listAccounts().success?.`data`.orEmpty()
    accounts.forEach { println("account ${it["accountId"]} (${it["brokerId"]})") }
    if (session.sessionId != "sess_mock_123" || !portal.contains("mode=dark") || accounts.size != 2) {
        println("SMOKE FAIL: ${session.sessionId} $portal ${accounts.size}")
        exitProcess(1)
    }
    println("SMOKE OK kotlin")
}
