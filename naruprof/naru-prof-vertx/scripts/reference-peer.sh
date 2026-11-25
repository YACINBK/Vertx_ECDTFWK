#!/usr/bin/env bash
# Builds the pristine LearnHarness baseline used as the reference peer (Phase 1).
# Source: the original module archive (LearnHarness cb25c8e). Output: .reference/learnharness/.next/standalone
# Usage: scripts/reference-peer.sh   (needs Node >= 20 on PATH and network for the plugin lockfile installs)
set -euo pipefail
MODULE="$(cd "$(dirname "$0")/.." && pwd)"
ARCHIVE="${REFERENCE_ARCHIVE:-$MODULE/../naru-prof-vertx.zip}"
BASE="$MODULE/.reference/learnharness"

if [[ ! -f "$BASE/package.json" ]]; then
  mkdir -p "$MODULE/.reference"
  (cd "$MODULE/.reference" && unzip -q "$ARCHIVE" 'learnharness/*')
fi
if [[ ! -d "$BASE/node_modules" ]]; then
  if cmp -s "$BASE/package-lock.json" "$MODULE/learnharness/package-lock.json" && [[ -d "$MODULE/learnharness/node_modules" ]]; then
    cp -al "$MODULE/learnharness/node_modules" "$BASE/node_modules"   # same lockfile: share installs via hard links
  else
    (cd "$BASE" && npm ci)
  fi
fi
cd "$BASE"
export NEXT_TELEMETRY_DISABLED=1
npm run plugins:setup
# Next 16's build may stop once to print an upgrade notice; the baseline version is pinned on purpose, so retry once.
npm run build || npm run build
test -f .next/standalone/server.js
echo "reference peer ready: $BASE/.next/standalone (Next $(node -p "require('next/package.json').version"))"
