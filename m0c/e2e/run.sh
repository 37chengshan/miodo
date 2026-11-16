#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

./gradlew :m0c:assembleDebug :m0target:assembleDebug
exec python3 m0c/e2e/run_e2e.py "$@"
