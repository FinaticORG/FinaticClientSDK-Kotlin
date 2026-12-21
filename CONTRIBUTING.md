# Contributing

Issue hygiene (templates, sizing, status flow) follows
[`.github/CONTRIBUTING.md`](.github/CONTRIBUTING.md). This file covers the code.

## Branches

Work on a feature branch, open a pull request into `develop`, then promote
`develop` to `main` with a pull request. Releases are cut from `main`.
Use conventional commit subjects (`feat:`, `fix:`, `docs:`, `chore:`); the
release changelog is written from them.

## Generated vs hand-written code

Files listed in `.openapi-generator/FILES` (everything under `src/generated/kotlin/`) are generated; never edit them by
hand. Everything else (`src/main/kotlin/dev/finatic/client/*.kt`, tests,
examples, Gradle files) is hand-written.

```bash
scripts/generate.sh      # curate spec/finaticapi-v1.json and regenerate (Docker)
scripts/tooling.sh check_drift   # CI gate: the committed tree equals a fresh generation
./gradlew test jacocoTestCoverageVerification   # CI gate: hand-written line coverage >= 94% (report: build/reports/jacoco/test/html)
mock/run.sh client && ./gradlew -p examples/smoke run   # Prism mock smoke test
./gradlew -p examples/android-app assembleDebug        # needs an Android SDK
```

`curate_spec.py` (shared FinaticORG/.github sdk-tooling) keeps only operations marked for SDKs, drops internal,
portal, owner and MCP routes (and fails if any MCP marker survives), and gives
every operation a reviewed method name. A new FinaticAPI operation fails
curation until it gets a `METHOD_NAMES` entry in the shared `curate_spec.py` (one PR in FinaticORG/.github `sdk-tooling/`, then `sdk-tooling/repin.sh`). This is the `client` profile:
every operation that needs the company API key, webhooks and user offboarding
are removed. The Kotlin generator gets `spec/curated/client.kotlin.json`, where
scalar unions (enum-or-string, decimal number-or-string) are collapsed to
strings because the generator cannot decode them otherwise, and
`AccountOrderPayload` becomes a free-form map because the generator drops
`additionalProperties` (which would lose every provider order field).

## Where tests live

Product tests: `src/test/kotlin/` (plus `src/test/resources/conformance/`). The offline regression test for the dependency workflow is not a product test; it lives in
`.github/tests/workflows/` (`python3 -m unittest discover -s .github/tests/workflows -p 'test_*.py' -v`).

## Spec updates

`.github/workflows/spec-sync.yml` pins the newest FinaticAPI artifact,
regenerates, tests, and opens a `bot/spec-sync` pull request against
`develop`. It runs nightly and on a `repository_dispatch` event of type
`finatic-api-spec-updated` (optional `client_payload.sha`). It needs the
`FINATIC_API_SPEC_TOKEN` secret (contents:read on FinaticORG/FinaticAPI).
Locally: `GH_TOKEN=... scripts/tooling.sh pull_spec main && scripts/generate.sh`.

## Releases

1. Run the **Prepare release** workflow with the version. It opens
   `chore(release): vX.Y.Z` against `main` (version bump + CHANGELOG entry).
2. Merge it, then tag the merge commit: `git tag vX.Y.Z <sha> && git push origin vX.Y.Z`.
3. `release.yml` verifies the tag matches `Version.kt` and `gradle.properties`,
   runs the tests, creates the GitHub release from the CHANGELOG entry,
   publishes `dev.finatic:finatic-client` to Maven Central (Central Portal,
   signed) when `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`,
   `MAVEN_GPG_PRIVATE_KEY` and `MAVEN_GPG_PASSPHRASE` are set (skipped with a
   notice otherwise), and opens a version-sync PR to `develop`.

Versions follow semver; `0.x` while the generated surface settles.

## Sources of truth

The API surface of this SDK has one owner: the published Finatic API contract (OpenAPI), pulled into `spec/` by the `bot/spec-sync` PR (`scripts/tooling.sh pull_spec`). Files generated from it (`scripts/generate.sh`) must not be edited by hand; `scripts/tooling.sh check_drift` (the CI gate) fails when the committed generated code is not reproducible from `spec/`. If an operation, field or enum value is wrong, fix the contract in the API and regenerate here.

Webhook event names, signature verification rules and error codes also come from the API contract and documentation, not from this repository.

## How we work here

- **Where docs live:** `README.md` is for SDK consumers; `docs/README.md` is this overview; `CHANGELOG.md` is written from conventional commits at release; shared SDK facts (generation, auth, webhooks, release) live once in the [FinaticORG/.github architecture doc](https://github.com/FinaticORG/.github/blob/develop/docs/ARCHITECTURE.md).
- **Who owns what:** the API contract belongs to FinaticAPI (OpenAPI), so generated code is never hand-edited, shared tooling to FinaticORG/.github `sdk-tooling/`, shared test vectors to `sdk-conformance/`. Cross-repo truths (service ownership, credentials, flags) are in the cross-repo sources-of-truth map (workspace file `knowledgebase/arch-review/SOURCES_OF_TRUTH.md`, not in this repo).
- **Reuse before writing new:** `Retry.kt`, `Errors.kt`, `Pagination.kt`, `Decimals.kt`, `ExactNumbers.kt`. Do not add a second retry, pagination, decimal or error layer.
- **Docs rule:** a PR that changes behavior, config or flags, endpoints, schemas or service-to-service auth updates the matching doc in the same PR (PR template line: "Docs updated, or not needed because").
