# Finatic Client SDK (Kotlin)

Kotlin SDK for embedding Finatic in **Android and JVM apps**. It is
session-based: your backend keeps the company API key and mints a 90-second
one-time token; the app exchanges it for a session, opens hosted Connect, and
reads the user's granted accounts. No API key ever ships in the app (the SDK
has no API-key surface at all).

## Install

```kotlin
dependencies {
    implementation("dev.finatic:finatic-client:0.10.0")
}
```

JVM 11+ bytecode. Android: minSdk 26, or minSdk 24+ with
[core library desugaring](https://developer.android.com/studio/write/java8-support#library-desugaring)
enabled (the JSON layer references `java.time`). Add the `INTERNET` permission;
OkHttp 5 brings AndroidX artifacts, so keep `android.useAndroidX=true`.

## Create a client

```kotlin
val finatic = FinaticClient(
    baseUrl = FinaticClient.DEFAULT_BASE_URL,
    environment = null,   // Environment.SANDBOX / LIVE, or null to auto-detect
    maxRetries = 3,       // 0 disables retries
    base = OkHttpClient(), // your own OkHttpClient (timeouts, proxies, ...)
)
```

This is a client SDK: it authenticates with a session (one-time token from your
backend), never a company API key. Webhooks are server-side: verify them with a
server SDK.

## Quick start

```kotlin
import dev.finatic.client.FinaticClient
import dev.finatic.client.PortalOptions

// One client per signed-in user. Keep the User-Agent stable: sessions are device-bound.
val finatic = FinaticClient(userAgent = "MyApp/1.4 (Android ${Build.VERSION.RELEASE})")

// Calls are blocking; run them off the main thread.
withContext(Dispatchers.IO) {
    // 1. Your backend calls the server SDK's getToken() and returns the one-time token.
    val token = myBackend.finaticToken()

    // 2. Start a session and open Connect (Custom Tab).
    finatic.startSession(token)
    val portalUrl = finatic.getPortalUrl(PortalOptions(mode = "dark"))
    // CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(portalUrl))

    // 3. Later (new token from your backend), resume as the portal user and read.
    val session = finatic.startSession(myBackend.finaticToken(), userId = portalUserId)
    check(session.authenticated) { "session is ${session.status}" }
    val accounts = finatic.accounts.listAccounts().success?.data.orEmpty()
    for (position in finatic.positions(accounts.first()["accountId"] as String)) {
        println("${position.securityId} ${position.quantity}")
    }
}
```

Runnable examples: [`examples/smoke`](examples/smoke/src/main/kotlin/Smoke.kt)
(JVM) and [`examples/android-app`](examples/android-app) (Android app built in
CI against this checkout).

## Auth model

| Credential | Where it lives | Used for |
|------------|----------------|----------|
| Company API key | Your backend only (server SDK) | Minting one-time tokens |
| One-time token | Fetched by the app from your backend, 90-second TTL | `startSession` |
| Session id (`x-session-id`) | Held by `FinaticClient` after `startSession` | Account reads and orders |

`startSession(token, userId)` reports `authenticated` separately from success:
account reads need an `active` session carrying the server-authoritative user
id. The result also exposes `status`, `providedUserIdRejected` and
`portalConnectionManagementPending`. Persist `sessionId` securely (for example
EncryptedSharedPreferences) and restore it with `setSession(id)`;
`getSessionUser()` returns the user bound to the session after Connect.

See "Sandbox vs live" below.

Every generated operation is on `finatic.accounts`, `finatic.accountGrants`,
`finatic.session` and `finatic.integrations`; they all use `finatic.http`, so
the session, SDK header and retry policy apply.

## Sandbox vs live

`Environment.SANDBOX` (constructor `environment`) sends
`X-Finatic-Environment: sandbox` for Finatic synthetic data. Broker paper/sim
accounts stay live. With no `environment` no header is sent and the API uses
the environment of the session, which the company API key that created it
decides (a sandbox key gives a sandbox session). One-time tokens are opaque, so
the SDK never guesses from them. `finatic.environment` is the option you
passed, or null.

## Place an order (idempotency key)


Fetch the broker's order schema, then send an idempotent command. The order is a
free-form map, so provider-specific fields are sent as given (field names are
camelCase; the schema per account is what `getOrderSchemas` returns):

```kotlin
val schemas = finatic.accounts.getOrderSchemas(UUID.fromString(accountId), action = "place")
val result = finatic.placeOrder(
    accountId,
    mapOf(
        "symbol" to "AAPL", "assetType" to "equity", "orderType" to "market",
        "action" to "buy", "orderQty" to 1, "timeInForce" to "day",
    ),
    idempotencyKey = orderKey, // store it with the order intent: newIdempotencyKey()
)
// Modify sends only what changes, with the same wire names: orderQty, action, price, stopPrice, timeInForce.
finatic.modifyOrder(accountId, result.order.orderId, mapOf("orderQty" to 2, "price" to "187.50"), idempotencyKey = newIdempotencyKey())
finatic.cancelOrder(accountId, result.order.orderId, idempotencyKey = newIdempotencyKey())
```

`placeOrder` / `modifyOrder` wrap the map as `{"order": ...}`. All three
calls require a non-blank `idempotencyKey`, sent as `Idempotency-Key`; it is
what makes them safe to retry.

## Embed Connect

`getPortalUrl(PortalOptions(...))` returns the hosted Connect URL for the
current session. Options: `theme` / `customTheme`, `brokers`, `kind`
(`broker`/`exchange`), `assetClasses`, `capabilities`, `stage`, `email`,
`mode`. Open it in a Custom Tab and treat the full URL as secret. Your backend
learns about new grants from the `account.grant.created` webhook (server SDKs
verify webhooks; this SDK has no webhook surface).

## Errors and retries

API errors throw `FinaticApiException` (`statusCode`, `code`, `apiMessage`,
`field`, `traceId`, `details`, `category`, `retryAfter`), for `{"error": ...}`
envelopes, non-2xx responses and network failures (`statusCode` 0, code
`network_error`). Use `finaticCall { finatic.accounts.getOrder(...) }` to get
the same typed error from any generated call.

Requests are retried on 429/502/503/504 and connection errors: GET/HEAD/OPTIONS
always, writes only when they carry an `Idempotency-Key`. Writes without one
are never retried. Backoff is exponential with full jitter (0.5 s base, 8 s
cap) and `Retry-After` is honored up to 60 seconds; a longer `Retry-After`
returns the response. Configure with `FinaticClient(maxRetries = n)` (default
3; `0` disables). `FinaticRetryInterceptor` is public if you build your own
OkHttp client.

## Pagination

```kotlin
for (order in finatic.orders(accountId)) println(order.orderId)
val firstFill = finatic.orderFills(accountId, orderId).firstOrNull()
```

`orders`, `positions`, `balances` and `transactions` are
lazy `Sequence`s that follow `meta.next_page_token`; `orderFills` follows
`meta.next_offset`. Pages are fetched as iteration reaches them (blocking), and
iteration stops on a repeated token or a non-advancing offset.

For any other generated list call, wrap one page in `Pages.byToken` (or
`Pages.byOffset`) and build the page with `Pages.page`, which throws the typed
error:

```kotlin
val rows = Pages.byToken { token ->
    val e = finaticCall { finatic.accounts.listOrders(UUID.fromString(accountId), pageToken = token) }
    Pages.page(e.error, e.traceId, e.success?.data, e.success?.meta)
}
```

## Realtime (beta)

Beta: realtime is rolling out and may not be enabled on every environment yet.
Use it for live screens; keep webhooks on your backend and REST for the first
load and for recovery after `onResumeGap`. Needs a started session.

```kotlin
val rt = finatic.realtime()
rt.onResumeGap { reloadFromRest() }
rt.onError { println(it.message) }
rt.onStatusChange { status, error -> println(status) }
val sub = rt.subscribe(events = listOf("order.filled")) { m -> println("${m.sequence} ${m.eventId}") }
// later
sub.unsubscribe() // the socket closes with the last subscription
```

A fresh ticket is fetched on every connect, ping/pong detects dead sockets,
reconnects use jittered backoff and resume from the last sequence, and events
are deduplicated per subscription. Handlers run on the client's own thread:
keep them short. The default socket is OkHttp's WebSocket; pass your own
`RealtimeSocketFactory` to `RealtimeClient` to replace it.

## SDK identification

Each request sends `X-Finatic-SDK: finatic-client-kotlin/<version>` so Finatic
can tell which SDK versions are in use. It carries no user data. The default
User-Agent is the same value; pass your own stable `userAgent` if you prefer.

## Package layout

| Path | Role |
|------|------|
| `src/main/kotlin/dev/finatic/client/*.kt` | Hand-written client, retries, pagination, Connect URL, errors |
| `src/generated/kotlin/dev/finatic/client/{apis,models,infrastructure}` | Generated from the FinaticAPI OpenAPI contract (openapi-generator 7.18.0, kotlin jvm-okhttp4 + moshi) |
| `spec/` | Pinned FinaticAPI artifact (+ sha256 provenance) and the curated client spec |
| `scripts/` | `generate.sh`, `tooling.sh` (shared sdk-tooling: curate, drift, pull, version, changelog) |

Fields the contract types as decimal-or-string or enum-or-string (quantities,
prices, order statuses and sides) are `String` in the generated models, so
string decimals and new values decode. Fields the contract declares as a closed
enum (for example the command result's `action`) are Kotlin enums and reject
unknown values. Order payloads (`AccountOrderCommandRequest.order`) are
`Map<String, Any>` so provider-specific fields are never dropped.

## Common commands

| Task | Command |
|------|---------|
| Test | `./gradlew test` |
| Coverage gate | `./gradlew check` (JaCoCo on hand-written `dev/finatic/client/*.kt`, generated `apis/`, `models/`, `infrastructure/` excluded; line floor 94%, measured 95.5%) |
| Regenerate | `scripts/generate.sh` (needs Docker) |
| Drift check | `scripts/tooling.sh check_drift` |
| Smoke vs mock | `mock/run.sh client && ./gradlew -p examples/smoke run` |
| Android example | `./gradlew -p examples/android-app assembleDebug` |

## Documentation

- Quick start: https://finatic.dev/docs/quick-start/quick-start
- Embed Connect: https://finatic.dev/docs/quick-start/account-grants
- API reference: https://finatic.dev/docs/api-reference
- Browser Client SDK: https://github.com/FinaticORG/FinaticClientSDK
- Server SDKs (token minting, webhooks): https://github.com/FinaticORG/FinaticServerSDK-Python, https://github.com/FinaticORG/FinaticServerSDK-Node

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE).
The license covers this SDK only; use of the Finatic API and service is subject
to Finatic's terms of service.
