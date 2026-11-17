#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
exec python3 m0c/e2e/m1_e2e.py "${1:-emulator-5556}"
