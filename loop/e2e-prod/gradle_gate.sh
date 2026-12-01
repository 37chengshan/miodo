#!/usr/bin/env bash
# gradle_gate.sh — Offline Gradle test & release build gate with heavy.sh lock and JUnit XML verification.
#
# Usage:
#   gradle_gate.sh [--repo <dir>] [--mode quick|full] [--dry-run] [--json-out <file>] [--require-patterns <csv>]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
MODE="full"
DRY_RUN=0
JSON_OUT=""
REQUIRE_PATTERNS=""
USE_HEAVY_LOCK=1

while [ $# -gt 0 ]; do
  case "$1" in
    --repo) REPO_ROOT="${2:-}"; shift 2 ;;
    --mode) MODE="${2:-full}"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --json-out) JSON_OUT="${2:-}"; shift 2 ;;
    --require-patterns) REQUIRE_PATTERNS="${2:-}"; shift 2 ;;
    --no-heavy-lock) USE_HEAVY_LOCK=0; shift ;;
    -h|--help)
      sed -n '2,6p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

export ANDROID_HOME="${ANDROID_HOME:-/Users/cc/Library/Android/sdk}"

case "$MODE" in
  quick)
    TASKS=(
      ":m0c-core:test"
      ":m0c-lib:testDebugUnitTest"
      ":mika-loop-core:test"
      ":agent:testDebugUnitTest"
    )
    ;;
  full)
    TASKS=(
      ":m0c-core:test"
      ":m0c-lib:testDebugUnitTest"
      ":mika-loop-core:test"
      ":agent:testDebugUnitTest"
      ":voice:testDebugUnitTest"
      ":appui:testDebugUnitTest"
      "assembleRelease"
    )
    ;;
  *)
    echo "Invalid --mode: $MODE (expected quick|full)" >&2
    exit 2
    ;;
esac

GRADLE_ARGS=("${TASKS[@]}" "-Pmiodo.unseeded" "--offline")
HEAVY_SH="$REPO_ROOT/loop/tools/heavy.sh"

if [ "$DRY_RUN" = "1" ]; then
  echo "DRY_RUN ANDROID_HOME=$ANDROID_HOME"
  if [ "$USE_HEAVY_LOCK" = "1" ]; then
    echo "CMD: bash $HEAVY_SH e2e-prod ./gradlew ${GRADLE_ARGS[*]}"
  else
    echo "CMD: ./gradlew ${GRADLE_ARGS[*]}"
  fi
  if [ -n "$JSON_OUT" ]; then
    mkdir -p "$(dirname "$JSON_OUT")"
    python3 - "$JSON_OUT" "$REPO_ROOT" "$MODE" "${GRADLE_ARGS[*]}" <<'PY'
import json, sys
from pathlib import Path
out_path, repo, mode, args_str = sys.argv[1:5]
Path(out_path).parent.mkdir(parents=True, exist_ok=True)
doc = {
    "schema": "miodo.e2e-prod.gradle-gate/1",
    "dryRun": True,
    "repo": repo,
    "mode": mode,
    "args": args_str.split(),
    "pass": True,
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
PY
  fi
  exit 0
fi

cd "$REPO_ROOT"
if [ "$USE_HEAVY_LOCK" = "1" ] && [ -x "$HEAVY_SH" ]; then
  bash "$HEAVY_SH" e2e-prod ./gradlew "${GRADLE_ARGS[@]}"
else
  ./gradlew "${GRADLE_ARGS[@]}"
fi

JUNIT_CMD=(python3 "$SCRIPT_DIR/junit_xml_gate.py" --repo "$REPO_ROOT")
if [ -n "$JSON_OUT" ]; then
  JUNIT_CMD+=(--json-out "$JSON_OUT")
fi
if [ -n "$REQUIRE_PATTERNS" ]; then
  JUNIT_CMD+=(--require-patterns "$REQUIRE_PATTERNS")
fi
"${JUNIT_CMD[@]}"
