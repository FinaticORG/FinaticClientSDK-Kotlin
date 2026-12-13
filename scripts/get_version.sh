#!/usr/bin/env bash
# Print the SDK version (source of truth: src/main/kotlin/dev/finatic/client/Version.kt).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
sed -n 's/^    const val VERSION = "\(.*\)"$/\1/p' "$ROOT/src/main/kotlin/dev/finatic/client/Version.kt"
