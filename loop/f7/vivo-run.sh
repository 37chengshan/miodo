#!/usr/bin/env bash
# vivo-run.sh — the lossless real-device runner.
#
# The emulator runner (run-case.sh) resets the device: pm clear, force-stop, accessibility settings, a debug auto-
# answer. On the owner's phone none of that may happen — a run must not delete an account, a permission or a draft to
# make its evidence cleaner. This runner only reads and records:
#
#   * logcat: raw + the vivo-watch filtered view, for the whole run;
#   * the app's own release export (external files/diagnostics, no run-as) — the M0 release collection channel;
#   * in a debug build only, the app-private model/observe traces and the m0c-core journal via run-as;
#   * a manifest (source SHA, APK SHA, package/version/signature, device/ROM/API, UTC+zone, mode/engine/case/attempt);
#   * a merged run summary and a verdict computed by loop/f7/run-summary.py.
#
# The verdict is never PASS without the case's checker: Done is the model's word, the checker is the target evidence.
# Exit codes: 0 PASS, 2 FAIL, 3 BLOCKED, 4 UNVERIFIED.
#
# usage: vivo-run.sh <serial> --case <id> [--attempt <n>] [--debug|--release] [--checker <cmd>] [--wait <seconds>]
#                     [--out <dir>] [--engine mika]
# The coordinator starts the task in the app during the wait; the runner does not start, type into or reset it.

set -uo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd "$here/../.." && pwd)
ADB=${ADB:-adb}
PKG=${VIVO_PKG:-dev.pocketagent.appui.proto}
EXPORT_DIR=/sdcard/Android/data/$PKG/files/diagnostics
DEFAULT_WAIT=300000

usage() {
  sed -n '3,23p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
  exit 2
}

SERIAL=""
CASE=""
ATTEMPT=1
MODE=auto
CHECKER=""
WAIT_S=$DEFAULT_WAIT
OUT=""
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage ;;
    --case) CASE=${2:-}; shift 2 ;;
    --attempt) ATTEMPT=${2:-}; shift 2 ;;
    --debug) MODE=debug; shift ;;
    --release) MODE=release; shift ;;
    --checker) CHECKER=${2:-}; shift 2 ;;
    --wait) WAIT_S=$(( ${2:-} / 1000 )); shift 2 ;;
    --out) OUT=${2:-}; shift 2 ;;
    --engine)
      [ "${2:-}" = "mika" ] || { echo "vivo-run: only the product engine (mika) runs on a phone" >&2; exit 3; }
      shift 2 ;;
    -*) echo "vivo-run: unknown option $1" >&2; usage ;;
    *)
      if [ -z "$SERIAL" ]; then SERIAL=$1; shift
      else echo "vivo-run: unexpected argument $1" >&2; usage; fi ;;
  esac
done
[ -n "$SERIAL" ] || usage
[ -n "$CASE" ] || usage
case "$ATTEMPT" in ''|*[!0-9]*) echo "vivo-run: --attempt must be a number" >&2; exit 2 ;; esac

STAMP=$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)
OUT=${OUT:-$repo/loop/evidence/vivo-1129/$CASE/$STAMP-a$ATTEMPT}
mkdir -p "$OUT"

fail() {
  # A verdict written before the run began; the JSON is the same contract the runner emits after a run.
  local state=$1 reason=$2
  python3 - "$OUT/summary.json" "$state" "$reason" "$CASE" "$ATTEMPT" "$SERIAL" <<'PY'
import json, sys
path, state, reason, case, attempt, serial = sys.argv[1:7]
doc = {"schema": "miodo.run-summary/1", "manifest": {"case": case, "attempt": int(attempt), "serial": serial},
       "run": {"evidence": {"export": False}}, "checker": None,
       "verdict": {"state": state, "reason": reason}}
with open(path, "w", encoding="utf-8") as f:
    json.dump(doc, f, indent=2, sort_keys=True)
PY
  case "$state" in PASS) exit 0 ;; FAIL) exit 2 ;; BLOCKED) exit 3 ;; *) exit 4 ;; esac
}

state=$($ADB -s "$SERIAL" get-state 2>/dev/null | tr -d '\r')
[ "$state" = "device" ] || fail BLOCKED "adb cannot reach $SERIAL (get-state=$state)"

API=$($ADB -s "$SERIAL" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')
DEVICE=$($ADB -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
MANUFACTURER=$($ADB -s "$SERIAL" shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r')
ROM=$($ADB -s "$SERIAL" shell getprop ro.build.display.id 2>/dev/null | tr -d '\r')
ZONE=$($ADB -s "$SERIAL" shell getprop persist.sys.timezone 2>/dev/null | tr -d '\r')
COMMIT=$(git -C "$repo" rev-parse HEAD 2>/dev/null || echo unknown)
APK_PATH=$($ADB -s "$SERIAL" shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1)
[ -n "$APK_PATH" ] || fail BLOCKED "$PKG is not installed on $SERIAL"
APK_SHA=$($ADB -s "$SERIAL" shell sha256sum "$APK_PATH" 2>/dev/null | tr -d '\r' | awk '{print $1}')
[ -n "$APK_SHA" ] || APK_SHA=unknown
PKG_DUMP=$($ADB -s "$SERIAL" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r')
VERSION_NAME=$(printf '%s\n' "$PKG_DUMP" | sed -n 's/^ *versionName=//p' | head -1)
VERSION_CODE=$(printf '%s\n' "$PKG_DUMP" | sed -n 's/^ *versionCode=\([0-9][0-9]*\).*/\1/p' | head -1)
SIGNATURE=$(printf '%s\n' "$PKG_DUMP" | sed -n 's/^ *signatures=//p' | head -1)
[ -n "$SIGNATURE" ] || SIGNATURE=unknown
UTC_NOW=$(date -u +%Y-%m-%dT%H:%M:%SZ)
[ -n "$ZONE" ] || ZONE=$(date +%Z)
if [ "$MODE" = auto ]; then
  if $ADB -s "$SERIAL" shell run-as "$PKG" true >/dev/null 2>&1; then MODE=debug; else MODE=release; fi
fi

cleanup() {
  [ -n "${CAPTURE_PID:-}" ] && kill "$CAPTURE_PID" 2>/dev/null
}
trap cleanup EXIT

# The raw stream through tee (the raw log is the lossless record) and the existing filter for the readable view.
$ADB -s "$SERIAL" logcat -v time 2>/dev/null | tee "$OUT/logcat-raw.txt" \
  | "$repo/loop/tools/vivo-watch.sh" --stdin --out "$OUT/logcat-filtered.txt" >/dev/null 2>&1 &
CAPTURE_PID=$!

deadline=$(( $(date +%s) + WAIT_S ))
EXPORT_FILE=""
while [ "$(date +%s)" -lt "$deadline" ]; do
  EXPORT_FILE=$($ADB -s "$SERIAL" shell ls "$EXPORT_DIR" 2>/dev/null | tr -d '\r' | grep -E '^summary-.*\.json$' | sort | tail -1 || true)
  [ -n "$EXPORT_FILE" ] && break
  sleep 3
done
[ -n "$EXPORT_FILE" ] || fail UNVERIFIED "the app's export did not appear in $EXPORT_DIR within ${WAIT_S}s"

if ! $ADB -s "$SERIAL" pull "$EXPORT_DIR/$EXPORT_FILE" "$OUT/export.json" >/dev/null 2>&1; then
  fail UNVERIFIED "could not pull $EXPORT_DIR/$EXPORT_FILE (see ADB trace)"
fi

# Debug-only private evidence; the release build has no run-as, so these stay absent and are reported as missing.
TRACE_OK=0; OBS_OK=0; JOURNAL_OK=0
if [ "$MODE" = debug ]; then
  $ADB -s "$SERIAL" exec-out run-as "$PKG" cat files/model-trace.jsonl > "$OUT/model-trace.jsonl" 2>/dev/null || true
  [ -s "$OUT/model-trace.jsonl" ] && TRACE_OK=1
  $ADB -s "$SERIAL" exec-out run-as "$PKG" cat files/observe-trace.jsonl > "$OUT/observe-trace.jsonl" 2>/dev/null || true
  [ -s "$OUT/observe-trace.jsonl" ] && OBS_OK=1
  $ADB -s "$SERIAL" exec-out run-as "$PKG" cat files/journal.jsonl > "$OUT/journal.jsonl" 2>/dev/null || true
  [ -s "$OUT/journal.jsonl" ] && JOURNAL_OK=1
fi

python3 - "$OUT/manifest.json" "$COMMIT" "$APK_SHA" "$PKG" "$VERSION_NAME" "${VERSION_CODE:-0}" "$SIGNATURE" \
  "$DEVICE" "$MANUFACTURER" "$API" "$ROM" "$UTC_NOW" "$ZONE" "$MODE" mika "$CASE" "$ATTEMPT" "$SERIAL" \
  "$TRACE_OK" "$OBS_OK" "$JOURNAL_OK" <<'PY'
import json, sys
path = sys.argv[1]
keys = ["commit", "apkSha256", "package", "versionName", "versionCode", "signature", "device", "manufacturer",
        "api", "rom", "utc", "zone", "mode", "engine", "case", "attempt", "serial"]
values = sys.argv[2:2 + len(keys)]
manifest = dict(zip(keys, values))
manifest["versionCode"] = int(manifest["versionCode"] or 0)
manifest["api"] = int(manifest["api"] or 0)
manifest["attempt"] = int(manifest["attempt"])
manifest["evidence"] = {"modelTrace": sys.argv[2 + len(keys)] == "1",
                        "observeTrace": sys.argv[3 + len(keys)] == "1",
                        "journal": sys.argv[4 + len(keys)] == "1"}
with open(path, "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2, sort_keys=True)
PY

if ! python3 "$here/run-summary.py" merge "$OUT/export.json" "$OUT/manifest.json" --out "$OUT/summary.json" 2>"$OUT/summary-merge.err"; then
  fail UNVERIFIED "the export does not satisfy the run-summary contract: $(head -3 "$OUT/summary-merge.err" | tr '\n' ' ')"
fi

if [ -n "$CHECKER" ]; then
  if "$CHECKER" "$OUT/summary.json" > "$OUT/checker.log" 2>&1; then CHECKER_EXIT=0; else CHECKER_EXIT=$?; fi
  python3 "$here/run-summary.py" verdict "$OUT/summary.json" --checker-exit "$CHECKER_EXIT" \
    --checker-command "$CHECKER" --out "$OUT/summary.json" || true
else
  python3 "$here/run-summary.py" verdict "$OUT/summary.json" --out "$OUT/summary.json" || true
fi

STATE=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["verdict"]["state"])' "$OUT/summary.json")
REASON=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["verdict"]["reason"])' "$OUT/summary.json")
echo "vivo-run: $STATE — $REASON"
echo "vivo-run: evidence $OUT"
case "$STATE" in PASS) exit 0 ;; FAIL) exit 2 ;; BLOCKED) exit 3 ;; *) exit 4 ;; esac
