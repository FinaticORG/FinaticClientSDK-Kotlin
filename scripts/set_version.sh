#!/usr/bin/env bash
# Set the SDK version everywhere it appears, then regenerate (needs docker).
# Usage: scripts/set_version.sh 0.2.0
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
V="${1:?usage: set_version.sh X.Y.Z}"
[[ "$V" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "not semver: $V" >&2; exit 1; }
sed -i "s/^    const val VERSION = \".*\"$/    const val VERSION = \"$V\"/" src/main/kotlin/dev/finatic/client/Version.kt
sed -i "s/^version=.*/version=$V/" gradle.properties
sed -i "s/^  artifactVersion: .*/  artifactVersion: $V/" config/openapi-generator.yaml
sed -i "s/dev.finatic:finatic-client:[0-9.]*\"/dev.finatic:finatic-client:$V\"/" \
  examples/smoke/build.gradle.kts examples/android-app/app/build.gradle.kts
sed -i "s/dev.finatic:finatic-client:[0-9][0-9.]*/dev.finatic:finatic-client:$V/" README.md
scripts/generate.sh >/dev/null
echo "version set to $V"
