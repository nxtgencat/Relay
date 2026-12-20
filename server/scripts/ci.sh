#!/usr/bin/env bash
# CI gate for the Relay server (plan Task 1). Run from anywhere:
#   bash server/scripts/ci.sh
# Every step must pass before commit.
set -euo pipefail

cd "$(dirname "$0")/.."

bun check
bun lint
bun fmt --check
bun test

# Compile smoke: spike (a) in SPIKES.md passed, so the standalone binary
# build is part of the gate. (If that spike ever fails on a future Bun,
# skip this step WITH a comment here and a fallback note in SPIKES.md —
# never silently.)
bun build --compile --outfile /tmp/relay-smoke src/index.ts
