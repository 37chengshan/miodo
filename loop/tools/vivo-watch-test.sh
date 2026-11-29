#!/opt/homebrew/bin/bash
# Bash test suite for loop/tools/vivo-watch.sh (run with /opt/homebrew/bin/bash).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WATCH="$SCRIPT_DIR/vivo-watch.sh"

TMP_DIR="$(mktemp -d /tmp/vivo-watch-test.XXXXXX)"
trap 'rm -rf "$TMP_DIR"' EXIT

FAKE_RAW="$TMP_DIR/fake-raw.log"
SAVED_LOG="$TMP_DIR/saved.log"

cat > "$FAKE_RAW" <<'EOF'
11-29 10:00:01.001 I/SurfaceFlinger(  512): unrelated compositor noise
11-29 10:00:01.050 D/WifiService( 1200): unrelated wifi noise
11-29 10:00:01.100 I/ActivityManager( 1200): unrelated broadcast noise
11-29 10:00:01.200 I/MiodoAwake( 4321): start display=7 periodMs=4000
11-29 10:00:01.300 I/MiodoSelfCheck( 4100): [4/13] virtual display Passed (310ms): ownFocus=true trusted=true
11-29 10:00:01.400 I/MiodoLaunch( 4100): launch pkg=com.tencent.mm display=7
11-29 10:00:01.450 I/MiodoLink( 4100): link resolved uri=https://example.com
11-29 10:00:01.500 I/M0C     ( 4100): vd-observe display=7 chosen=com.tencent.mm/12 elements=0
11-29 10:00:01.550 I/M0C     ( 4100): planning-view refused=false kind=ok window=com.tencent.mm/12
11-29 10:00:01.600 W/M0C     ( 4100): frame-refused why=helper_error detail=ERROR frame-write SecurityException path=/data/local/tmp/pa-frame-1.png polls=1
11-29 10:00:01.650 I/M0C     ( 4100): frame-inline-promoted why=helper_error bytes=84210
11-29 10:00:01.700 I/M0C     ( 4100): frame-inline-ok bytes=84210 expected=84210 dims=1280x2772
11-29 10:00:01.750 I/M0C     ( 4100): mute outcome=OriginalUnknown pkg=com.tencent.mm exit=1 why=unparsable
11-29 10:00:01.800 I/M0C     ( 4100): transport-arm ok port=39123
11-29 10:00:01.850 I/ActivityManager( 1200): Freezing 4100:dev.pocketagent.appui/u0a321
11-29 10:00:01.900 W/AccessibilityManagerService( 1200): Unbind service dev.pocketagent.m0c.M0cService
11-29 10:00:02.000 I/EngineSession( 4100): model-failed kind=SocketTimeoutException
11-29 10:00:02.100 I/EngineSession( 4100): mika-end run=r42 ending=Done engineReason=completed rule=none
11-29 10:00:02.200 I/M0C     ( 4100): engine-ended task=42
11-29 10:00:02.300 I/MiodoAwake( 4321): stop display=7 reason=released
EOF

assert_contains() {
    local haystack="$1"
    local needle="$2"
    local desc="$3"
    if [[ "$haystack" != *"$needle"* ]]; then
        echo "FAIL: $desc" >&2
        echo "  expected to contain: $needle" >&2
        echo "  actual output:" >&2
        echo "$haystack" >&2
        exit 1
    fi
}

assert_not_contains() {
    local haystack="$1"
    local needle="$2"
    local desc="$3"
    if [[ "$haystack" == *"$needle"* ]]; then
        echo "FAIL: $desc" >&2
        echo "  expected NOT to contain: $needle" >&2
        exit 1
    fi
}

# 1. Test live filtering via --stdin and saving to --out
LIVE_OUT="$("$WATCH" --stdin --out "$SAVED_LOG" < "$FAKE_RAW")"

assert_not_contains "$LIVE_OUT" "SurfaceFlinger" "drops unrelated SurfaceFlinger noise"
assert_not_contains "$LIVE_OUT" "WifiService" "drops unrelated WifiService noise"
assert_not_contains "$LIVE_OUT" "unrelated broadcast noise" "drops unrelated ActivityManager noise"

assert_contains "$LIVE_OUT" "[AWAKE] 11-29 10:00:01.200 I/MiodoAwake" "labels MiodoAwake start"
assert_contains "$LIVE_OUT" "[AWAKE] 11-29 10:00:02.300 I/MiodoAwake" "labels MiodoAwake stop"
assert_contains "$LIVE_OUT" "[CHECK] 11-29 10:00:01.300 I/MiodoSelfCheck" "labels MiodoSelfCheck"
assert_contains "$LIVE_OUT" "[LAUNCH] 11-29 10:00:01.400 I/MiodoLaunch" "labels MiodoLaunch"
assert_contains "$LIVE_OUT" "[LAUNCH] 11-29 10:00:01.450 I/MiodoLink" "labels MiodoLink"
assert_contains "$LIVE_OUT" "[OBS] 11-29 10:00:01.500 I/M0C" "labels vd-observe"
assert_contains "$LIVE_OUT" "[OBS] 11-29 10:00:01.550 I/M0C" "labels planning-view"
assert_contains "$LIVE_OUT" "[FRAME] 11-29 10:00:01.600 W/M0C" "labels frame-refused"
assert_contains "$LIVE_OUT" "[FRAME] 11-29 10:00:01.650 I/M0C" "labels frame-inline-promoted"
assert_contains "$LIVE_OUT" "[FRAME] 11-29 10:00:01.700 I/M0C" "labels frame-inline-ok"
assert_contains "$LIVE_OUT" "[MUTE] 11-29 10:00:01.750 I/M0C" "labels mute outcome"
assert_contains "$LIVE_OUT" "[SHELL] 11-29 10:00:01.800 I/M0C" "labels transport-arm"
assert_contains "$LIVE_OUT" "[SYS] 11-29 10:00:01.850 I/ActivityManager" "labels ActivityManager freezer"
assert_contains "$LIVE_OUT" "[SYS] 11-29 10:00:01.900 W/AccessibilityManagerService" "labels AccessibilityManager unbind"
assert_contains "$LIVE_OUT" "[END] 11-29 10:00:02.000 I/EngineSession" "labels model-failed"
assert_contains "$LIVE_OUT" "[END] 11-29 10:00:02.100 I/EngineSession" "labels mika-end"
assert_contains "$LIVE_OUT" "[END] 11-29 10:00:02.200 I/M0C" "labels engine-ended"

if [[ ! -s "$SAVED_LOG" ]]; then
    echo "FAIL: saved log file is empty" >&2
    exit 1
fi

# 2. Test --summary on the saved (labeled) log
SUMMARY_SAVED="$("$WATCH" --summary "$SAVED_LOG")"
assert_contains "$SUMMARY_SAVED" "[AWAKE]  2" "counts 2 AWAKE lines"
assert_contains "$SUMMARY_SAVED" "[CHECK]  1" "counts 1 CHECK line"
assert_contains "$SUMMARY_SAVED" "[END]    3" "counts 3 END lines"
assert_contains "$SUMMARY_SAVED" "[FRAME]  3" "counts 3 FRAME lines"
assert_contains "$SUMMARY_SAVED" "[OBS]    2" "counts 2 OBS lines"
assert_contains "$SUMMARY_SAVED" "[LAUNCH] 2" "counts 2 LAUNCH lines"
assert_contains "$SUMMARY_SAVED" "[MUTE]   1" "counts 1 MUTE line"
assert_contains "$SUMMARY_SAVED" "[SHELL]  1" "counts 1 SHELL line"
assert_contains "$SUMMARY_SAVED" "[SYS]    2" "counts 2 SYS lines"
assert_contains "$SUMMARY_SAVED" "TOTAL    17" "counts 17 total matched lines"
assert_contains "$SUMMARY_SAVED" "Last ending reason: engine-ended task=42" "reports last ending reason"

# 3. Test --summary directly on a raw (unlabeled) logcat file
SUMMARY_RAW="$("$WATCH" --summary "$FAKE_RAW")"
if [[ "$SUMMARY_SAVED" != "$SUMMARY_RAW" ]]; then
    echo "FAIL: --summary on saved log and raw log should match" >&2
    diff -u <(echo "$SUMMARY_SAVED") <(echo "$SUMMARY_RAW") >&2 || true
    exit 1
fi

# 4. Test --summary when no ending line is present
NO_END_LOG="$TMP_DIR/no-end.log"
printf '11-29 10:05:00.000 I/MiodoAwake( 4321): start display=9 periodMs=4000\n' > "$NO_END_LOG"
SUMMARY_NO_END="$("$WATCH" --summary "$NO_END_LOG")"
assert_contains "$SUMMARY_NO_END" "Last ending reason: (none)" "handles missing ending reason cleanly"

echo "PASS: vivo-watch-test.sh (all assertions passed)"
