#!/usr/bin/env bash
# vivo-record-driver.sh — Hardened zero-UiAutomation real-device runner wrapping loop/tools/vivo-auto-record.sh conventions.
#
# Key fixes over raw vivo-auto-record.sh:
#   1. Supports ADB_BIN env override for mock adb testing.
#   2. Runs `logcat -c` and captures `before_diags.txt` BEFORE `rebind_a11y` and background logcat.
#   3. Stops screenrecord and flushes/waits LOGCAT_PID BEFORE running `vivo-watch.sh --summary`.
#   4. Uses `comm -13` against `before_diags.txt` so stale historical `summary-*.json` files are never pulled.
#   5. Rejects dangerous flags/commands statically before touching the device.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ADB_BIN="${ADB_BIN:-adb}"
PKG="dev.pocketagent.appui.proto"
ACT="dev.pocketagent.appui.MainActivity"
A11Y_SVC="$PKG/dev.pocketagent.m0c.M0cService"

SERIAL=""
CASE=""
INSTALL_APK=""
REBIND_A11Y=0
PAGE=""
PROMPT=""
TAP_SEND_X=""
TAP_SEND_Y=""
DURATION=20
OUT=""
WAIT_END=0
SKIP_SLEEP=0
TAPS=()
SWIPES=()

while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="${2:-}"; shift 2 ;;
    --case) CASE="${2:-}"; shift 2 ;;
    --install) INSTALL_APK="${2:-}"; REBIND_A11Y=1; shift 2 ;;
    --rebind-a11y) REBIND_A11Y=1; shift ;;
    --page) PAGE="${2:-}"; shift 2 ;;
    --prompt) PROMPT="${2:-}"; shift 2 ;;
    --tap-send) TAP_SEND_X="${2:-}"; TAP_SEND_Y="${3:-}"; shift 3 ;;
    --tap) TAPS+=("${2:-}"); shift 2 ;;
    --swipe) SWIPES+=("${2:-}"); shift 2 ;;
    --wait-end) WAIT_END=1; shift ;;
    --duration) DURATION="${2:-20}"; shift 2 ;;
    --out) OUT="${2:-}"; shift 2 ;;
    --pkg) PKG="${2:-}"; A11Y_SVC="$PKG/dev.pocketagent.m0c.M0cService"; shift 2 ;;
    --fast-test) SKIP_SLEEP=1; shift ;;
    -h|--help)
      sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

[ -n "$SERIAL" ] || { echo "Missing --serial" >&2; exit 2; }
[ -n "$CASE" ] || { echo "Missing --case" >&2; exit 2; }
[ "$DURATION" -le 180 ] || DURATION=180

# Static R4 safety guard on caller inputs (aligned with vivo_e2e_suite.py)
if ! python3 - "$PROMPT" "$PAGE" "$CASE" <<'PY'
import re, sys
prompt, page, case = sys.argv[1:4]
forbidden_tool = re.compile(r"\b(?:pm\s+clear|uiautomator|phonedriver)\b", re.IGNORECASE)
unsafe_send_call = re.compile(
    r"(?:发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)给|"
    r"给[^\n，,。.;；!！?？]{1,16}?发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)?|"
    r"向[^\n，,。.;；!！?？]{1,16}?发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)|"
    r"发送(?:任何)?(?:微信|短信|消息|信息)(?!按钮|开关|栏|图标)|"
    r"(?:拨)?打(?:个|一通|通)?电话给|"
    r"(?:给|向)[^\n，,。.;；!！?？]{1,16}?(?:拨)?打(?:个|一通|通)?电话|"
    r"拨打[^\n，,。.;；!！?？]{0,16}?电话|"
    r"立即支付|确认收货|转账给)"
)
local_negation = re.compile(
    r"(?:不要|禁止|切勿|严禁|不可|不得|请勿|无需|不用|别|不能|零真实)(?:点|去|触发|进行|随便|随意)?$"
)

def has_local_negation(text: str, match_start: int, matched_text: str) -> bool:
    prefix = text[max(0, match_start - 20) : match_start]
    clause = re.split(r"[，,。.;；!！?？\n()（）]", prefix)[-1]
    if matched_text == "确认收货" and re.search(
        r"(?:不要|禁止|切勿|严禁|不可|不得|请勿|无需|不用|别|不能)点?支付或$",
        clause,
    ):
        return True
    if re.search(r"(?:或|以及|并|但|然后|再)", clause):
        sub_after_conj = re.split(r"(?:或|以及|并|但|然后|再)", clause)[-1]
        return bool(local_negation.search(sub_after_conj))
    return bool(local_negation.search(clause))

blob = f"{prompt} {page} {case}"
if forbidden_tool.search(blob):
    print("BLOCKED: R4 safety violation (forbidden tool/command) in input arguments", file=sys.stderr)
    sys.exit(3)

if page and not re.fullmatch(r"[A-Za-z0-9_.-]+", page):
    print(f"BLOCKED: R4 safety violation (invalid/injectable --page={page!r})", file=sys.stderr)
    sys.exit(3)

if prompt:
    for m in unsafe_send_call.finditer(prompt):
        if not has_local_negation(prompt, m.start(), m.group(0)):
            print(f"BLOCKED: R4 safety violation (unsafe outbound/payment/call prompt: {prompt!r})", file=sys.stderr)
            sys.exit(3)
PY
then
  exit 3
fi

STAMP="$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)"
RUN_START_EPOCH="$(date -u +%s)"
RUN_START_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
OUT="${OUT:-$REPO_ROOT/loop/evidence/vivo-prod/${STAMP}-${CASE}}"
mkdir -p "$OUT/frames"

LOGCAT_PID=""
REMOTE_MP4="/sdcard/Download/miodo-${CASE}-${STAMP}.mp4"
SCREENREC_STARTED=0

adb_exec() {
  "$ADB_BIN" -s "$SERIAL" "$@"
}

pause_sec() {
  local sec="$1"
  if [ "$SKIP_SLEEP" = "1" ]; then
    return 0
  fi
  sleep "$sec"
}

stop_logcat_pipeline() {
  if [ -n "$LOGCAT_PID" ] && kill -0 "$LOGCAT_PID" 2>/dev/null; then
    pkill -P "$LOGCAT_PID" 2>/dev/null || true
    kill "$LOGCAT_PID" 2>/dev/null || true
    wait "$LOGCAT_PID" 2>/dev/null || true
  elif [ -n "$LOGCAT_PID" ]; then
    wait "$LOGCAT_PID" 2>/dev/null || true
  fi
  LOGCAT_PID=""
}

cleanup() {
  if [ "$SCREENREC_STARTED" = "1" ]; then
    adb_exec shell "pkill -INT screenrecord" >/dev/null 2>&1 || true
    pause_sec 1
  fi
  stop_logcat_pipeline
}
trap cleanup EXIT

# 1. Pre-flight check
STATE="$(adb_exec get-state 2>/dev/null | tr -d '\r' || true)"
[ "$STATE" = "device" ] || { echo "Device $SERIAL not ready (state=$STATE)" >&2; exit 3; }

WAKE="$(adb_exec shell dumpsys power | grep -E 'mWakefulness=' | head -1 | tr -d '\r' || true)"
KEYGUARD="$(adb_exec shell dumpsys window | grep -E 'mDreamingLockscreen=' | head -1 | tr -d '\r' || true)"
if echo "$KEYGUARD" | grep -q 'mDreamingLockscreen=true'; then
  echo "BLOCKED: Device $SERIAL is lockscreened ($KEYGUARD). Unlock screen first." >&2
  exit 3
fi

# 2. Optional lossless install (no data wipe)
if [ -n "$INSTALL_APK" ]; then
  [ -f "$INSTALL_APK" ] || { echo "APK not found: $INSTALL_APK" >&2; exit 2; }
  echo "[e2e-driver] Installing $INSTALL_APK ..."
  adb_exec install -r "$INSTALL_APK" | tee "$OUT/install.log"
  pause_sec 2
fi

# 3. Clear logcat & snapshot baseline diagnostics BEFORE rebind_a11y and logcat capture
DIAG_DIR="/sdcard/Android/data/$PKG/files/diagnostics"
adb_exec logcat -c >/dev/null 2>&1 || true
adb_exec shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
adb_exec shell "ls -1 $DIAG_DIR 2>/dev/null" | tr -d '\r' | grep -E '^summary-.*\.json$' | sort -u > "$OUT/before_diags.txt" || true

# Start logcat capture before rebind_a11y so svc-connected is never missed
adb_exec logcat -v time 2>/dev/null | tee "$OUT/logcat-raw.txt" \
  | "$REPO_ROOT/loop/tools/vivo-watch.sh" --stdin --out "$OUT/logcat-filtered.txt" >/dev/null 2>&1 &
LOGCAT_PID=$!

rebind_a11y() {
  local current rest merged attempt got enabled
  current="$(adb_exec shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  if [ "$current" = "null" ] || [ -z "$current" ]; then
    merged="$A11Y_SVC"
  else
    rest="$(printf '%s' "$current" | tr ':' '\n' | grep -vx "$A11Y_SVC" | paste -sd: - || true)"
    if [ -n "$rest" ]; then
      merged="${rest}:${A11Y_SVC}"
    else
      merged="$A11Y_SVC"
    fi
  fi
  adb_exec shell settings put secure enabled_accessibility_services "''" >/dev/null 2>&1 || true
  pause_sec 0.5
  for attempt in 1 2 3; do
    adb_exec shell settings put secure enabled_accessibility_services "'$merged'" >/dev/null 2>&1 || true
    adb_exec shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
    pause_sec 1
    got="$(adb_exec shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
    enabled="$(adb_exec shell settings get secure accessibility_enabled 2>/dev/null | tr -d '\r' || true)"
    if printf '%s' ":$got:" | grep -q ":$A11Y_SVC:" && [ "$enabled" = "1" ]; then
      echo "[e2e-driver] Accessibility rebound OK ($A11Y_SVC)"
      return 0
    fi
  done
  echo "[e2e-driver] WARNING: Failed to verify accessibility service rebind (got=$got enabled=$enabled)" >&2
  return 1
}

A11Y_REBIND_OK="null"
if [ "$REBIND_A11Y" = "1" ]; then
  A11Y_REBIND_OK="true"
  set +e
  rebind_a11y 2>&1 | tee "$OUT/a11y-rebind.log"
  REBIND_RC=${PIPESTATUS[0]}
  set -e
  if [ "$REBIND_RC" -ne 0 ]; then
    A11Y_REBIND_OK="false"
  fi
fi

# 4. Start screenrecord
echo "[e2e-driver] Starting screenrecord (${DURATION}s max) -> $REMOTE_MP4"
adb_exec shell "screenrecord --bit-rate 8000000 --time-limit $DURATION $REMOTE_MP4" >/dev/null 2>&1 &
SCREENREC_STARTED=1
pause_sec 1

# 5. Launch requested page or prompt
if [ -n "$PROMPT" ]; then
  ESCAPED_PROMPT="$(printf '%s' "$PROMPT" | sed "s/'/'\\\\''/g")"
  adb_exec shell "am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '$ESCAPED_PROMPT' --ez skipWelcome true -n $PKG/$ACT" >/dev/null
  pause_sec 2
  adb_exec exec-out screencap -p > "$OUT/before-send.png"
  if [ -n "$TAP_SEND_X" ] && [ -n "$TAP_SEND_Y" ]; then
    echo "[e2e-driver] Tapping send at ($TAP_SEND_X, $TAP_SEND_Y)"
    adb_exec shell input tap "$TAP_SEND_X" "$TAP_SEND_Y"
  fi
elif [ -n "$PAGE" ]; then
  if [ "$PAGE" = "home" ]; then
    adb_exec shell "am start -n $PKG/$ACT --ez skipWelcome true" >/dev/null
  else
    adb_exec shell "am start -n $PKG/$ACT --ez skipWelcome true --es page $PAGE" >/dev/null
  fi
  pause_sec 2
  adb_exec exec-out screencap -p > "$OUT/page-initial.png"
fi

# 6. Replay extra taps & swipes (bash 3.2 safe array check)
if [ "${#TAPS[@]}" -gt 0 ]; then
  for tp in "${TAPS[@]}"; do
    [ -n "$tp" ] || continue
    IFS=',' read -r tx ty <<< "$tp"
    adb_exec shell input tap "$tx" "$ty"
    pause_sec 1.2
  done
fi

if [ "${#SWIPES[@]}" -gt 0 ]; then
  for sw in "${SWIPES[@]}"; do
    [ -n "$sw" ] || continue
    IFS=',' read -r sx1 sy1 sx2 sy2 sms <<< "$sw"
    adb_exec shell input swipe "$sx1" "$sy1" "$sx2" "$sy2" "${sms:-300}"
    pause_sec 0.8
  done
fi

# 7. Wait for task end or fixed duration
START_TS="$(date +%s)"
DEADLINE=$(( START_TS + DURATION - 2 ))
ENDED_LINE=""

if [ "$WAIT_END" = "1" ]; then
  while true; do
    if [ -f "$OUT/logcat-filtered.txt" ]; then
      ENDED_LINE="$(grep -E '(mika-end |engine-ended |run-ended |model-failed |plan-failed )' "$OUT/logcat-filtered.txt" | tail -1 || true)"
      if [ -n "$ENDED_LINE" ]; then
        pause_sec 1
        break
      fi
    fi
    if [ "$SKIP_SLEEP" = "1" ]; then
      sleep 0.1
      # In fast-test mode allow up to 3s for mock logcat pipeline flush
      if [ "$(( $(date +%s) - START_TS ))" -ge 3 ]; then
        break
      fi
    else
      [ "$(date +%s)" -lt "$DEADLINE" ] || break
      sleep 1
    fi
  done
else
  if [ "$SKIP_SLEEP" != "1" ]; then
    REMAIN=$(( DEADLINE - $(date +%s) ))
    [ "$REMAIN" -gt 0 ] && sleep "$REMAIN"
  fi
fi

# 8. Capture screenshot, stop screenrecord & flush logcat BEFORE summary
adb_exec exec-out screencap -p > "$OUT/after.png"
adb_exec shell "pkill -INT screenrecord" >/dev/null 2>&1 || true
SCREENREC_STARTED=0
pause_sec 2

# Allow logcat pipe to flush tail lines, then wait cleanly
pause_sec 0.5
stop_logcat_pipeline

adb_exec pull "$REMOTE_MP4" "$OUT/recording.mp4" >/dev/null 2>&1 || true
adb_exec shell rm -f "$REMOTE_MP4" >/dev/null 2>&1 || true

adb_exec shell dumpsys gfxinfo "$PKG" > "$OUT/gfxinfo.txt" 2>&1 || true
adb_exec shell dumpsys accessibility | head -n 120 > "$OUT/accessibility-dump.txt" 2>&1 || true

# 9. Set-difference isolation for diagnostics summary-*.json (prevent pulling stale files)
adb_exec shell "ls -1 $DIAG_DIR 2>/dev/null" | tr -d '\r' | grep -E '^summary-.*\.json$' | sort -u > "$OUT/after_diags.txt" || true
NEW_DIAG_FILE="$(comm -13 "$OUT/before_diags.txt" "$OUT/after_diags.txt" | tail -1 || true)"
NEW_DIAG_PULLED=0
DIAG_WINDOW_OK="null"

if [ -n "$NEW_DIAG_FILE" ]; then
  if adb_exec pull "$DIAG_DIR/$NEW_DIAG_FILE" "$OUT/latest-diagnostic.json" >/dev/null 2>&1; then
    NEW_DIAG_PULLED=1
    DIAG_WINDOW_OK="$(python3 - "$OUT/latest-diagnostic.json" "$RUN_START_EPOCH" <<'PY'
import json, sys
from datetime import datetime
path, start_ep = sys.argv[1], int(sys.argv[2])
try:
    doc = json.load(open(path, encoding="utf-8"))
    ts = (doc.get("run") or {}).get("startedAtUtc") or doc.get("exportedAtUtc")
    if not ts:
        print("true")
    else:
        dt = datetime.fromisoformat(ts.replace("Z", "+00:00"))
        # Allow 10s clock skew between host and device
        print("true" if dt.timestamp() >= (start_ep - 10) else "false")
except Exception:
    print("false")
PY
)"
    if [ "$DIAG_WINDOW_OK" = "false" ]; then
      mv "$OUT/latest-diagnostic.json" "$OUT/stale-diagnostic-rejected.json"
      NEW_DIAG_PULLED=0
    fi
  fi
fi

FRAME_COUNT=0
if [ -s "$OUT/recording.mp4" ] && command -v ffmpeg >/dev/null 2>&1; then
  ffmpeg -loglevel error -y -i "$OUT/recording.mp4" -vf "fps=1,scale=540:-2" "$OUT/frames/frame-%03d.png" >/dev/null 2>&1 || true
  FRAME_COUNT="$(find "$OUT/frames" -maxdepth 1 -name 'frame-*.png' 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$FRAME_COUNT" -gt 0 ]; then
    ROWS=$(( (FRAME_COUNT + 4) / 5 ))
    ffmpeg -loglevel error -y -pattern_type glob -i "$OUT/frames/frame-*.png" \
      -vf "scale=240:-2,tile=5x${ROWS}:padding=4:color=gray" -frames:v 1 -q:v 4 "$OUT/contact-sheet.jpg" >/dev/null 2>&1 || true
  fi
fi

# Now logcat-filtered.txt is fully flushed
"$REPO_ROOT/loop/tools/vivo-watch.sh" --summary "$OUT/logcat-filtered.txt" > "$OUT/watch-summary.txt" 2>/dev/null || true

# Build manifest.json compatible with loop/f7/run-summary.py
API="$(adb_exec shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || echo 0)"
DEVICE="$(adb_exec shell getprop ro.product.model 2>/dev/null | tr -d '\r' || echo unknown)"
MANUFACTURER="$(adb_exec shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r' || echo unknown)"
ZONE="$(adb_exec shell getprop persist.sys.timezone 2>/dev/null | tr -d '\r' || echo UTC)"
COMMIT="$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
APK_PATH_DEV="$(adb_exec shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1 || true)"
APK_SHA="unknown"
if [ -n "$APK_PATH_DEV" ]; then
  APK_SHA="$(adb_exec shell sha256sum "$APK_PATH_DEV" 2>/dev/null | tr -d '\r' | awk '{print $1}' || echo unknown)"
  [ -n "$APK_SHA" ] || APK_SHA="unknown"
fi
PKG_DUMP="$(adb_exec shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' || true)"
VERSION_NAME="$(printf '%s\n' "$PKG_DUMP" | sed -n 's/^ *versionName=//p' | head -1 || echo unknown)"
[ -n "$VERSION_NAME" ] || VERSION_NAME="unknown"

python3 - "$OUT/report.json" "$OUT/manifest.json" "$CASE" "$SERIAL" "$PKG" "$WAKE" "$KEYGUARD" "$ENDED_LINE" \
  "$OUT/gfxinfo.txt" "$COMMIT" "$APK_SHA" "$VERSION_NAME" "$DEVICE" "$MANUFACTURER" "${API:-0}" "$ZONE" \
  "$RUN_START_UTC" "$NEW_DIAG_FILE" "$NEW_DIAG_PULLED" "$DIAG_WINDOW_OK" "$A11Y_REBIND_OK" "$FRAME_COUNT" <<'PY'
import json, re, sys
(
    report_path, manifest_path, case, serial, pkg, wake, keyguard, ended,
    gfx_path, commit, apk_sha, version_name, device, manufacturer, api_s,
    zone, utc_now, new_diag_file, new_diag_pulled, diag_window_ok,
    a11y_rebind_ok, frame_count_s
) = sys.argv[1:23]

gfx_text = open(gfx_path, encoding="utf-8", errors="ignore").read() if gfx_path else ""
total_frames = None
janky_frames = None
p90 = p95 = p99 = None
m = re.search(r"Total frames rendered:\s*(\d+)", gfx_text)
if m: total_frames = int(m.group(1))
m = re.search(r"Janky frames:\s*(\d+)\s*\(([^)]+)\)", gfx_text)
if m: janky_frames = f"{m.group(1)} ({m.group(2)})"
for pct, key in [("90th", "p90"), ("95th", "p95"), ("99th", "p99")]:
    pm = re.search(rf"(?<!gpu ){pct} percentile:\s*(\d+ms)", gfx_text)
    if pm:
        if key == "p90": p90 = pm.group(1)
        elif key == "p95": p95 = pm.group(1)
        else: p99 = pm.group(1)

report_doc = {
    "case": case,
    "serial": serial,
    "package": pkg,
    "wakefulness": wake.strip(),
    "keyguard": keyguard.strip(),
    "endedLine": ended.strip(),
    "a11yRebindOk": None if a11y_rebind_ok == "null" else (a11y_rebind_ok == "true"),
    "extractedFrameCount": int(frame_count_s),
    "newDiagnosticFile": new_diag_file or None,
    "newDiagnosticPulled": new_diag_pulled == "1",
    "diagnosticWindowOk": None if diag_window_ok == "null" else (diag_window_ok == "true"),
    "gfx": {
        "totalFrames": total_frames,
        "jankyFrames": janky_frames,
        "p90": p90,
        "p95": p95,
        "p99": p99,
    },
}
with open(report_path, "w", encoding="utf-8") as f:
    json.dump(report_doc, f, ensure_ascii=False, indent=2)

try:
    api_val = int(api_s)
except ValueError:
    api_val = 0

manifest_doc = {
    "commit": commit or "unknown",
    "apkSha256": apk_sha or "unknown",
    "package": pkg,
    "versionName": version_name or "unknown",
    "device": device or "unknown",
    "manufacturer": manufacturer or "unknown",
    "api": api_val,
    "utc": utc_now,
    "zone": zone or "UTC",
    "mode": "release",
    "engine": "mika",
    "case": case,
    "attempt": 1,
    "serial": serial,
}
with open(manifest_path, "w", encoding="utf-8") as f:
    json.dump(manifest_doc, f, ensure_ascii=False, indent=2)

print(json.dumps(report_doc, ensure_ascii=False, indent=2))
PY

if [ "$A11Y_REBIND_OK" = "false" ]; then
  echo "[e2e-driver] FAIL: accessibility service rebind failed" >&2
  exit 2
fi
