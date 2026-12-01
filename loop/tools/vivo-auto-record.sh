#!/usr/bin/env bash
# vivo-auto-record.sh — Zero-UiAutomation real-device automated test & screenrecord runner for Miodo.
#
# Never runs uiautomator dump or UiAutomation (which kills M0cService on vivo OriginOS).
# Never runs pm clear (preserves wireless debugging pairing keys & user history).
# Never opens or logs seed-model.properties / local.properties / keys.
#
# Usage:
#   vivo-auto-record.sh --serial <serial> --case <name> [options]
#
# Options:
#   --serial <id>         ADB device serial (required)
#   --case <name>         Case name used in evidence directory & filenames (required)
#   --install <apk>       Install APK via `adb install -r` and safely rebind M0cService
#   --rebind-a11y         Rebind M0cService accessibility even without --install
#   --page <name>         Open MainActivity with `--es page <name>` (e.g., settings|model|pairing|drawer|home)
#   --prompt <text>       Launch MainActivity via ACTION_SEND text/plain to prefill composer
#   --tap-send <x> <y>    Tap send button coordinates after prompt prefill
#   --tap <x,y>           Repeatable extra tap coordinates (e.g., --tap 630,1200)
#   --swipe <x1,y1,x2,y2,ms>  Repeatable swipe gesture for scroll/120Hz jank measurement
#   --wait-end            Poll logcat-filtered.txt for mika-end / engine-ended / model-failed
#   --duration <sec>      Max recording duration in seconds (default: 20, max: 180)
#   --out <dir>           Output directory (default: loop/evidence/vivo-1130/<stamp>-<case>)
#   --pkg <package>       Target app package (default: dev.pocketagent.appui.proto)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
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
    -h|--help)
      sed -n '2,25p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0 ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

[ -n "$SERIAL" ] || { echo "Missing --serial" >&2; exit 2; }
[ -n "$CASE" ] || { echo "Missing --case" >&2; exit 2; }
[ "$DURATION" -le 180 ] || DURATION=180

STAMP="$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)"
OUT="${OUT:-$REPO_ROOT/loop/evidence/vivo-1130/${STAMP}-${CASE}}"
mkdir -p "$OUT/frames"

ADB="adb -s $SERIAL"
LOGCAT_PID=""
REMOTE_MP4="/sdcard/Download/miodo-${CASE}-${STAMP}.mp4"
SCREENREC_STARTED=0

cleanup() {
  if [ "$SCREENREC_STARTED" = "1" ]; then
    $ADB shell "pkill -INT screenrecord" >/dev/null 2>&1 || true
    sleep 2
  fi
  if [ -n "$LOGCAT_PID" ] && kill -0 "$LOGCAT_PID" 2>/dev/null; then
    pkill -P "$LOGCAT_PID" 2>/dev/null || true
    kill "$LOGCAT_PID" 2>/dev/null || true
    wait "$LOGCAT_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

# 1. Pre-flight check
STATE="$($ADB get-state 2>/dev/null | tr -d '\r' || true)"
[ "$STATE" = "device" ] || { echo "Device $SERIAL not ready (state=$STATE)" >&2; exit 3; }

WAKE="$($ADB shell dumpsys power | grep -E 'mWakefulness=' | head -1 | tr -d '\r' || true)"
KEYGUARD="$($ADB shell dumpsys window | grep -E 'mDreamingLockscreen=' | head -1 | tr -d '\r' || true)"
if echo "$KEYGUARD" | grep -q 'mDreamingLockscreen=true'; then
  echo "BLOCKED: Device $SERIAL is lockscreened ($KEYGUARD). Unlock screen first." >&2
  exit 4
fi

# 2. Optional install + safe vivo accessibility rebind
if [ -n "$INSTALL_APK" ]; then
  [ -f "$INSTALL_APK" ] || { echo "APK not found: $INSTALL_APK" >&2; exit 2; }
  echo "[auto-record] Installing $INSTALL_APK ..."
  $ADB install -r "$INSTALL_APK" | tee "$OUT/install.log"
  sleep 2
fi

rebind_a11y() {
  local current rest merged attempt got enabled
  current="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  # Strip our service first so toggling "" -> target forces OriginOS to re-bind M0cService cleanly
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
  $ADB shell settings put secure enabled_accessibility_services "''" >/dev/null 2>&1 || true
  sleep 0.5
  for attempt in 1 2 3; do
    $ADB shell settings put secure enabled_accessibility_services "'$merged'" >/dev/null 2>&1 || true
    $ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
    sleep 1
    got="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
    enabled="$($ADB shell settings get secure accessibility_enabled 2>/dev/null | tr -d '\r' || true)"
    if printf '%s' ":$got:" | grep -q ":$A11Y_SVC:" && [ "$enabled" = "1" ]; then
      echo "[auto-record] Accessibility rebound OK ($A11Y_SVC)"
      return 0
    fi
  done
  echo "[auto-record] WARNING: Failed to verify accessibility service rebind (got=$got enabled=$enabled)" >&2
  return 1
}

if [ "$REBIND_A11Y" = "1" ]; then
  rebind_a11y | tee "$OUT/a11y-rebind.log" || true
fi

# 3. Reset gfxinfo and start logcat + screenrecord
$ADB logcat -c >/dev/null 2>&1 || true
$ADB shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true

$ADB logcat -v time 2>/dev/null | tee "$OUT/logcat-raw.txt" \
  | "$REPO_ROOT/loop/tools/vivo-watch.sh" --stdin --out "$OUT/logcat-filtered.txt" >/dev/null 2>&1 &
LOGCAT_PID=$!

echo "[auto-record] Starting screenrecord (${DURATION}s max) -> $REMOTE_MP4"
$ADB shell "screenrecord --bit-rate 8000000 --time-limit $DURATION $REMOTE_MP4" >/dev/null 2>&1 &
SCREENREC_STARTED=1
sleep 1

# 4. Launch requested page or prompt
if [ -n "$PROMPT" ]; then
  ESCAPED_PROMPT="$(printf '%s' "$PROMPT" | sed "s/'/'\\\\''/g")"
  $ADB shell "am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '$ESCAPED_PROMPT' --ez skipWelcome true -n $PKG/$ACT" >/dev/null
  sleep 2
  $ADB exec-out screencap -p > "$OUT/before-send.png"
  if [ -n "$TAP_SEND_X" ] && [ -n "$TAP_SEND_Y" ]; then
    echo "[auto-record] Tapping send at ($TAP_SEND_X, $TAP_SEND_Y)"
    $ADB shell input tap "$TAP_SEND_X" "$TAP_SEND_Y"
  fi
elif [ -n "$PAGE" ]; then
  if [ "$PAGE" = "home" ]; then
    $ADB shell "am start -n $PKG/$ACT --ez skipWelcome true" >/dev/null
  else
    $ADB shell "am start -n $PKG/$ACT --ez skipWelcome true --es page $PAGE" >/dev/null
  fi
  sleep 2
  $ADB exec-out screencap -p > "$OUT/page-initial.png"
fi

# 5. Replay extra taps & swipes
for tp in "${TAPS[@]+"${TAPS[@]}"}"; do
  [ -n "$tp" ] || continue
  IFS=',' read -r tx ty <<< "$tp"
  $ADB shell input tap "$tx" "$ty"
  sleep 1.2
done

for sw in "${SWIPES[@]+"${SWIPES[@]}"}"; do
  [ -n "$sw" ] || continue
  IFS=',' read -r sx1 sy1 sx2 sy2 sms <<< "$sw"
  $ADB shell input swipe "$sx1" "$sy1" "$sx2" "$sy2" "${sms:-300}"
  sleep 0.8
done

# 6. Wait for task end or fixed duration
START_TS="$(date +%s)"
DEADLINE=$(( START_TS + DURATION - 2 ))
ENDED_LINE=""

if [ "$WAIT_END" = "1" ]; then
  while [ "$(date +%s)" -lt "$DEADLINE" ]; do
    if [ -f "$OUT/logcat-filtered.txt" ]; then
      ENDED_LINE="$(grep -E '(mika-end |engine-ended |run-ended |model-failed |plan-failed )' "$OUT/logcat-filtered.txt" | tail -1 || true)"
      if [ -n "$ENDED_LINE" ]; then
        sleep 2
        break
      fi
    fi
    sleep 1
  done
else
  REMAIN=$(( DEADLINE - $(date +%s) ))
  [ "$REMAIN" -gt 0 ] && sleep "$REMAIN"
fi

# 7. Finalize screenrecord, pull artifacts, capture gfxinfo & diagnostics
$ADB exec-out screencap -p > "$OUT/after.png"
$ADB shell "pkill -INT screenrecord" >/dev/null 2>&1 || true
SCREENREC_STARTED=0
sleep 2

$ADB pull "$REMOTE_MP4" "$OUT/recording.mp4" >/dev/null 2>&1 || true
$ADB shell rm -f "$REMOTE_MP4" >/dev/null 2>&1 || true

$ADB shell dumpsys gfxinfo "$PKG" > "$OUT/gfxinfo.txt" 2>&1 || true
$ADB shell dumpsys accessibility | head -n 120 > "$OUT/accessibility-dump.txt" 2>&1 || true

DIAG_DIR="/sdcard/Android/data/$PKG/files/diagnostics"
LATEST_DIAG="$($ADB shell "ls -t $DIAG_DIR/summary-*.json 2>/dev/null | head -1" | tr -d '\r' || true)"
if [ -n "$LATEST_DIAG" ]; then
  $ADB pull "$LATEST_DIAG" "$OUT/latest-diagnostic.json" >/dev/null 2>&1 || true
fi

if [ -s "$OUT/recording.mp4" ] && command -v ffmpeg >/dev/null 2>&1; then
  ffmpeg -loglevel error -y -i "$OUT/recording.mp4" -vf "fps=1,scale=540:-2" "$OUT/frames/frame-%03d.png" || true
  FRAME_COUNT="$(ls "$OUT/frames"/frame-*.png 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$FRAME_COUNT" -gt 0 ]; then
    ROWS=$(( (FRAME_COUNT + 4) / 5 ))
    ffmpeg -loglevel error -y -pattern_type glob -i "$OUT/frames/frame-*.png" \
      -vf "scale=240:-2,tile=5x${ROWS}:padding=4:color=gray" -frames:v 1 -q:v 4 "$OUT/contact-sheet.jpg" || true
  fi
fi

"$REPO_ROOT/loop/tools/vivo-watch.sh" --summary "$OUT/logcat-filtered.txt" > "$OUT/watch-summary.txt" 2>/dev/null || true

python3 - "$OUT/report.json" "$CASE" "$SERIAL" "$PKG" "$WAKE" "$KEYGUARD" "$ENDED_LINE" "$OUT/gfxinfo.txt" "$OUT/watch-summary.txt" <<'PY'
import json, re, sys
out_path, case, serial, pkg, wake, keyguard, ended, gfx_path, watch_path = sys.argv[1:10]
gfx_text = open(gfx_path, encoding="utf-8", errors="ignore").read() if gfx_path else ""
total_frames = None
janky_frames = None
p90 = None
p95 = None
p99 = None
m = re.search(r"Total frames rendered:\s*(\d+)", gfx_text)
if m: total_frames = int(m.group(1))
m = re.search(r"Janky frames:\s*(\d+)\s*\(([^)]+)\)", gfx_text)
if m: janky_frames = f"{m.group(1)} ({m.group(2)})"
for pct, key in [("90th", "p90"), ("95th", "p95"), ("99th", "p99")]:
    pm = re.search(rf"{pct} percentile:\s*(\d+ms)", gfx_text)
    if pm:
        if key == "p90": p90 = pm.group(1)
        elif key == "p95": p95 = pm.group(1)
        else: p99 = pm.group(1)

doc = {
    "case": case,
    "serial": serial,
    "package": pkg,
    "wakefulness": wake.strip(),
    "keyguard": keyguard.strip(),
    "endedLine": ended.strip(),
    "gfx": {
        "totalFrames": total_frames,
        "jankyFrames": janky_frames,
        "p90": p90,
        "p95": p95,
        "p99": p99,
    },
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
print(json.dumps(doc, ensure_ascii=False, indent=2))
PY
