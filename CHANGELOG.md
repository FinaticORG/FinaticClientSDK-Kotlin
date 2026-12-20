# Changelog

## Unreleased

- **Spec:** regenerated from FinaticAPI develop. **BREAKING:** `accountResource` and the generated `getAccountResource` are removed (the API removed `GET /accounts/{accountId}/{resource}`).
- **BREAKING (realtime):** `RealtimeResumeGap.earliestSequence` is now `Long?` (null when the server holds no events): callers must null-check it. Mark the next version as breaking.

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
