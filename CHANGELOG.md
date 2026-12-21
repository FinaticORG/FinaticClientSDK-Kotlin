# Changelog

## Unreleased

- **Structure (non-breaking, no major bump):** the generated code (`apis`, `models`, `infrastructure`) moved from `src/main/kotlin` to its own source root `src/generated/kotlin` (generator `sourceFolder`, plus `kotlin.srcDir` in `build.gradle.kts`). Package names, class names and the published artifact contents are unchanged, so `import dev.finatic.client.models.X` and every API call keep working; only the repository path differs. The one hand-written file in a generated package, `infrastructure/Serializer.kt`, stays in `src/main/kotlin`.

- **Fix (realtime):** a throwing `onStatusChange`/`onResumeGap` listener no longer aborts the state change that called it (the client used to stay `RECONNECTING` with no reconnect scheduled, or kill the realtime thread); the exception goes to `onError` as code `listener_error`. A throwing `onError` listener is ignored. Events with an empty `eventId` are not deduplicated.
- **BREAKING (decimals, COV15-04):** money, price, quantity, balance, fee and rate values never pass through a binary `Double`. Untyped JSON (freeform rows such as balances and transactions, `Map<String, Any>` fields like `metadata`/`meta`, and realtime event maps) reads a whole number as `Long` and any other number as `BigDecimal` (it was `Double`, which rounds an 18-decimal quantity or price), and a `BigDecimal` in an order map is written as a plain JSON number with every digit. `Serializer.kt` is now hand-written (kept out of generation) so the exact-number adapter is registered for generated models. The shared `decimal.json` vectors run through the typed, untyped REST and realtime decoders and the order body writer. Tooling is pinned to the merged `.github` #49 sha (ca4c809).
- **Feature (decimals, COV15-04):** order bodies also accept a native `Double`/`Float` for compatibility: it is converted with its shortest round-trip digits (`0.1` -> `0.1`, `1e-7` -> `0.0000001`, `5.0` -> `5`) and sent as an exact JSON number, never its binary expansion; `NaN`/infinity throw `IllegalArgumentException`. `Decimals.of(double)` exposes the conversion. Not breaking.
- **Fix (realtime):** numbers in an event payload keep every digit (see the decimals entry above).
- **Feat (requests):** every request carries a fresh `x-request-id` (UUID v4) unless the caller set one, so a support trace can name it (COV15-31).
- **Security:** `x-session-id` is sent only to the API base host (scheme, host and port). A realtime ticket URL or any other host no longer receives the session credential (COV15-31).
- **Fix (orders):** Event Contract orders (`assetType` `event_contract`) need `positionEffect`/`position_effect` `open` or `close` (any case); it is validated before any request and sent lowercase, otherwise `EventContractOrderValidationException` (an `IllegalArgumentException`) is thrown. Same rule as the Node SDK (COV15-23).
- **Fix (orders):** `placeOrder`/`modifyOrder` send a known `assetType`/`asset_type` as its lowercase wire value (`EQUITY` -> `equity`, `OPTION` -> `equity_option`), so a value copied from a read model is accepted; unknown values pass through unchanged. The caller's map is not mutated.
- **Fix (pagination):** **BREAKING (behavior):** `orders`/`transactions`/... and `Pages.byToken`/`byOffset` throw `FinaticApiException` with code `Pages.PAGINATION_STALLED` when `has_more` is true but the next token or offset is missing, repeats an earlier page (A-B-A loops included) or does not advance. They used to stop silently, so a truncated listing looked complete.
- **Fix (errors):** an error envelope inside an HTTP 2xx keeps the envelope's `error.status` (so a 429/503 is `RATE_LIMITED`/retryable, not 0/INTERNAL); a FastAPI `detail` body gives `detail[0].msg` as the message instead of raw JSON.
- **Security:** `FinaticSession.toString()` and `RealtimeTicket.toString()` redact the session id, ticket and ticket URL, and an invalid portal URL error no longer includes the (secret) URL.
- **Docs:** the modify-order example and tests use the wire fields `orderQty`, `action`, `price`, `stopPrice`.
- **Build:** the jar ships consumer R8/ProGuard rules (`META-INF/proguard/finatic-client.pro`) that keep the Moshi-reflected models, so a minified Android release can decode responses.
- **Spec:** regenerated from FinaticAPI develop. **BREAKING:** `accountResource` and the generated `getAccountResource` are removed (the API removed `GET /accounts/{accountId}/{resource}`).
- **BREAKING (realtime):** `RealtimeResumeGap.earliestSequence` is now `Long?` (null when the server holds no events): callers must null-check it.

## 0.4.1

### Fixes

- **sdk:** read validation field from details.errors, drop env guess, fix order sample

## 0.4.0

### Features

- **sdk:** helper-layer parity (typed errors, realtime, cancelOrder, env detection)

## 0.3.0

### Features

- **spec:** regenerate from FinaticAPI 3c69819a995e

## 0.2.0

### Features

- **spec:** regenerate from FinaticAPI 6e52f604

### Fixes

- **ci:** remove unconditional dependency auto-enable (#18)
- **ci:** stage release and spec-sync changes with plain git add -A

## 0.1.0

First release of the Kotlin mobile client SDK (Android, JVM), at parity with
the browser Client SDK's session flow. Licensed under the Apache License, Version 2.0.

### Features

- Generated client for the curated FinaticAPI client surface (24 operations:
  session start/portal/user, accounts, orders, fills, positions, balances,
  transactions, account grants, integrations) from FinaticORG/FinaticAPI@fd1d64a
  with openapi-generator 7.18.0. No API-key or webhook operations.
- `FinaticClient` with `startSession(oneTimeToken, userId)` (reports
  `authenticated`, `status`, `providedUserIdRejected`,
  `portalConnectionManagementPending`), `setSession`, `getSessionUser`, and
  `getPortalUrl(PortalOptions)` with the Connect query options.
- Safe retries (`FinaticRetryInterceptor`): idempotent requests and writes with
  an `Idempotency-Key`, on 429/502/503/504 and connection errors, full-jitter
  backoff, `Retry-After` honored up to 60 s; `maxRetries` (default 3).
- Lazy pagination `Sequence`s: `orders`, `positions`, `balances`,
  `transactions`, `accountResource` (page tokens) and `orderFills` (offsets).
- `placeOrder` / `modifyOrder` helpers (required `idempotencyKey`); order
  payloads are free-form maps so standard and provider-specific fields are both
  sent.
- Typed `FinaticApiException` for error envelopes and HTTP errors.
- `X-Finatic-SDK: finatic-client-kotlin/<version>` and a stable User-Agent on
  every request; `X-Finatic-Environment` from the configured environment.
- Android example app built in CI (minSdk 24 with core library desugaring).
