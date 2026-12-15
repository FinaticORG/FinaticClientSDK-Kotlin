# Changelog

## Unreleased

### Breaking changes

- Network failures (no response) now throw `FinaticApiException` (code `network_error`, `statusCode` 0) instead of a raw `java.io.IOException`. This shipped in 0.4.0.

### Fixes

- `FinaticApiException.field` now also reads the first `error.details.errors[].loc` (the API's validation error shape), so it is no longer null for validation failures.
- The order sample in the README uses the field names the API accepts.
- The SDK no longer guesses sandbox from the one-time token (tokens are opaque): without an explicit `environment` no `X-Finatic-Environment` header is sent and the API uses the session's environment.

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
