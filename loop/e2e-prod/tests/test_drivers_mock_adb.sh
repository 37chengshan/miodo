#!/usr/bin/env bash
# Mock-ADB regression tests for vivo-record-driver.sh and lossless_install_check.sh.
# Exercises:
#   1. vivo-record-driver.sh isolates stale historical summary-*.json via comm -13 and captures tail logcat lines.
#   2. lossless_install_check.sh passes when files/signature/a11y are preserved, and fails on file loss or sig mismatch.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
E2E_DIR="$(cd "$HERE/.." && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

MOCK_ADB="$TMP_DIR/mock_adb.sh"
STATE_DIR="$TMP_DIR/device_state"
mkdir -p "$STATE_DIR/diag"

# Create a valid minimal 1x1 PNG for mock screencap
FAKE_PNG="$TMP_DIR/fake.png"
python3 - "$FAKE_PNG" <<'PY'
import struct, sys, zlib
def chunk(ct, d):
    return struct.pack(">I", len(d)) + ct + d + struct.pack(">I", zlib.crc32(ct + d) & 0xFFFFFFFF)
png = (
    b"\x89PNG\r\n\x1a\n"
    + chunk(b"IHDR", struct.pack(">IIBBBBB", 2, 2, 8, 2, 0, 0, 0))
    + chunk(b"IDAT", zlib.compress(b"\x00\xed\xef\xf3\xed\xef\xf3\x00\xed\xef\xf3\xed\xef\xf3"))
    + chunk(b"IEND", b"")
)
open(sys.argv[1], "wb").write(png)
PY

FAKE_APK="$TMP_DIR/test.apk"
echo "PK_FAKE_APK" > "$FAKE_APK"

cat > "$MOCK_ADB" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
# Strip -s <serial>
if [ "${1:-}" = "-s" ]; then
  shift 2
fi
cmd="${1:-}"
shift || true

case "$cmd" in
  get-state)
    echo "device"
    ;;
  logcat)
    if [ "${1:-}" = "-c" ]; then
      exit 0
    fi
    if [ "${1:-}" = "-d" ]; then
      if [ "${MOCK_FATAL:-0}" = "1" ]; then
        echo "11-30 12:00:01.000 E/AndroidRuntime: FATAL EXCEPTION: main"
      else
        echo "11-30 12:00:01.000 I/M0C: M0C-VD-LINK arm at start ok=true"
      fi
      exit 0
    fi
    # Streaming logcat -v time
    echo "11-30 12:00:00.100 I/M0C(100): svc-connected pkg=dev.pocketagent.appui.proto pid=100"
    echo "11-30 12:00:00.200 I/M0C(100): mika-start run=newrun engine=mika"
    echo "11-30 12:00:01.000 I/M0C(100): mika-end run=newrun ending=done"
    ;;
  exec-out)
    if [ "${1:-}" = "screencap" ]; then
      cat "$MOCK_FAKE_PNG"
    fi
    ;;
  install)
    # adb install -r <apk>
    if [ "${MOCK_LOSE_FILE:-0}" = "1" ]; then
      rm -f "$MOCK_STATE_DIR/ext_files_post.txt"
      echo "/sdcard/Android/data/dev.pocketagent.appui.proto/files/history.db" > "$MOCK_STATE_DIR/ext_files_post.txt"
    fi
    if [ "${MOCK_BAD_SIG:-0}" = "1" ]; then
      echo "NEW_SIG_MISMATCH" > "$MOCK_STATE_DIR/sig.txt"
    fi
    echo "Performing Streamed Install"
    echo "Success"
    ;;
  pull)
    src="${1:-}"
    dst="${2:-}"
    if [[ "$src" == *.mp4 ]] && [ "${MOCK_CORRUPT_MP4:-0}" = "1" ]; then
      printf 'CORRUPT_MP4_NO_MOOV_ATOM' > "$dst"
      exit 0
    fi
    base="$(basename "$src")"
    if [ -f "$MOCK_STATE_DIR/diag/$base" ]; then
      cp "$MOCK_STATE_DIR/diag/$base" "$dst"
      exit 0
    fi
    exit 1
    ;;
  shell)
    sub="$*"
    case "$sub" in
      *"dumpsys power"*) echo "mWakefulness=Awake" ;;
      *"dumpsys window"*) echo "mDreamingLockscreen=false" ;;
      *"dumpsys gfxinfo"*)
        if echo "$sub" | grep -q "reset"; then exit 0; fi
        echo "Total frames rendered: 120"
        echo "Janky frames: 0 (0.00%)"
        echo "90th percentile: 7ms"
        echo "95th percentile: 9ms"
        echo "99th percentile: 11ms"
        ;;
      *"dumpsys accessibility"*)
        if [ "${MOCK_A11Y_CHAL1_FAKE_BOUND:-0}" = "1" ]; then
          echo "Bound services:{Service[com.google.android.marvin.talkback/.TalkBackService]}"
          echo "Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}"
          echo "Crashed services:{{com.other/.Svc}, {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}"
        elif [ "${MOCK_A11Y_CHAL1_DUAL_VALID:-0}" = "1" ]; then
          echo "Bound services:{Service[id=1, label=Miodo]}"
          echo "Enabled services:{{com.google.android.marvin.talkback/.TalkBackService}, {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}"
          echo "Crashed services:{}"
        elif [ "${MOCK_A11Y_CRASHED:-0}" = "1" ]; then
          echo "Bound services:{}"
          echo "Crashed services:{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}"
        elif [ "${MOCK_A11Y_UNBOUND:-0}" = "1" ]; then
          echo "Installed services: dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService"
          echo "Bound services: none"
        else
          echo "Bound services: {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}"
        fi
        ;;
      *"dumpsys package"*)
        sig="$(cat "$MOCK_STATE_DIR/sig.txt")"
        echo "  versionName=0.0.1-t10"
        echo "  versionCode=1 minSdk=34 targetSdk=36"
        if [ "${MOCK_ANDROID17_SIG:-0}" = "1" ]; then
          echo "  signingDetails=SigningDetails(sha256=$sig)"
        elif [ "${MOCK_NO_SIG:-0}" = "1" ]; then
          true
        else
          echo "  signatures=[$sig]"
        fi
        ;;
      *"pm path"*)
        echo "package:/data/app/dev.pocketagent.appui.proto/base.apk"
        ;;
      *"sha256sum"*)
        echo "deadbeef1234 /data/app/dev.pocketagent.appui.proto/base.apk"
        ;;
      *"getprop ro.build.version.sdk"*) echo "37" ;;
      *"getprop ro.product.model"*) echo "V2405A" ;;
      *"getprop ro.product.manufacturer"*) echo "vivo" ;;
      *"getprop persist.sys.timezone"*) echo "Asia/Shanghai" ;;
      *"settings get secure enabled_accessibility_services"*)
        cat "$MOCK_STATE_DIR/a11y.txt"
        ;;
      *"settings get secure accessibility_enabled"*)
        if [ "${MOCK_REBIND_FAIL:-0}" = "1" ]; then
          echo "0"
        else
          echo "1"
        fi
        ;;
      *"settings put secure enabled_accessibility_services"*)
        if echo "$sub" | grep -q "M0cService"; then
          echo "dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService" > "$MOCK_STATE_DIR/a11y.txt"
        else
          echo "" > "$MOCK_STATE_DIR/a11y.txt"
        fi
        ;;
      *"settings put secure accessibility_enabled"*) ;;
      *"ls -1 "*diagnostics*)
        ls -1 "$MOCK_STATE_DIR/diag" 2>/dev/null || true
        ;;
      *"find /sdcard/Android/data/"*)
        if [ "${MOCK_FIND_DENIED:-0}" = "1" ]; then
          echo "find: /sdcard/Android/data/dev.pocketagent.appui.proto/files: Permission denied" >&2
          exit 1
        elif [ -f "$MOCK_STATE_DIR/ext_files_post.txt" ]; then
          cat "$MOCK_STATE_DIR/ext_files_post.txt"
        else
          cat "$MOCK_STATE_DIR/ext_files_pre.txt"
        fi
        ;;
      *"am start"*)
        if [ "${MOCK_CREATE_NEW_DIAG:-0}" = "1" ]; then
          python3 - "$MOCK_STATE_DIR/diag/summary-newrun.json" <<'PY'
import json, sys
from datetime import datetime, timezone
doc = {
  "schema": "miodo.run-summary/1",
  "exportedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
  "run": {
    "runId": "newrun",
    "engine": "mika",
    "startedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "finalState": "Done",
    "wallMs": 1200,
    "evidence": {"export": True}
  }
}
json.dump(doc, open(sys.argv[1], "w"))
PY
        fi
        ;;
      *) ;;
    esac
    ;;
  *) ;;
esac
SH
chmod +x "$MOCK_ADB"

export ADB_BIN="$MOCK_ADB"
export MOCK_FAKE_PNG="$FAKE_PNG"
export MOCK_STATE_DIR="$STATE_DIR"

# Seed stale diagnostic file BEFORE test 1
echo '{"schema":"miodo.run-summary/1","run":{"runId":"stale-old","wallMs":999999}}' > "$STATE_DIR/diag/summary-000-stale.json"
echo "dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService" > "$STATE_DIR/a11y.txt"
echo "AABBCCDD" > "$STATE_DIR/sig.txt"
cat > "$STATE_DIR/ext_files_pre.txt" <<'EOF'
/sdcard/Android/data/dev.pocketagent.appui.proto/files/history.db
/sdcard/Android/data/dev.pocketagent.appui.proto/files/pairing.key
EOF

echo "[test 1] vivo-record-driver.sh must NOT pull stale summary when no new file is created"
OUT1="$TMP_DIR/out1"
MOCK_CREATE_NEW_DIAG=0 bash "$E2E_DIR/vivo-record-driver.sh" \
  --serial MOCK01 --case t1-no-new-diag --page settings --duration 5 --out "$OUT1" --fast-test >/dev/null
if [ -f "$OUT1/latest-diagnostic.json" ]; then
  echo "FAIL: stale summary-000-stale.json was wrongly pulled as latest-diagnostic.json" >&2
  exit 1
fi
grep -q "mika-end run=newrun" "$OUT1/logcat-filtered.txt" || { echo "FAIL: logcat-filtered.txt missing mika-end" >&2; exit 1; }
grep -q "Last ending reason: mika-end run=newrun" "$OUT1/watch-summary.txt" || { echo "FAIL: watch-summary.txt missing ending line" >&2; exit 1; }

echo "[test 2] vivo-record-driver.sh pulls ONLY newly created summary-*.json via comm -13"
OUT2="$TMP_DIR/out2"
MOCK_CREATE_NEW_DIAG=1 bash "$E2E_DIR/vivo-record-driver.sh" \
  --serial MOCK01 --case t2-new-diag --prompt "打开设置" --wait-end --duration 5 --out "$OUT2" --fast-test >/dev/null
[ -f "$OUT2/latest-diagnostic.json" ] || { echo "FAIL: new diagnostic JSON was not pulled" >&2; exit 1; }
grep -q '"runId": "newrun"' "$OUT2/latest-diagnostic.json" || { echo "FAIL: pulled wrong diagnostic JSON" >&2; exit 1; }

echo "[test 3] lossless_install_check.sh PASS when files & signature preserved"
OUT3="$TMP_DIR/out3"
rm -f "$STATE_DIR/ext_files_post.txt"
MOCK_LOSE_FILE=0 MOCK_BAD_SIG=0 bash "$E2E_DIR/lossless_install_check.sh" \
  --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT3" --fast-test
grep -q '"verdict": "PASS"' "$OUT3/lossless-install.json" || { echo "FAIL: expected PASS in lossless-install.json" >&2; exit 1; }

echo "[test 4] lossless_install_check.sh FAIL when pre-existing file is lost or signature mismatches"
OUT4="$TMP_DIR/out4"
set +e
MOCK_LOSE_FILE=1 MOCK_BAD_SIG=1 bash "$E2E_DIR/lossless_install_check.sh" \
  --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT4" --fast-test
RC4=$?
set -e
[ "$RC4" -eq 2 ] || { echo "FAIL: expected exit 2 on file/sig loss, got $RC4" >&2; exit 1; }
grep -q '"verdict": "FAIL"' "$OUT4/lossless-install.json" || { echo "FAIL: expected FAIL in lossless-install.json" >&2; exit 1; }

echo "[test 5] vivo-record-driver.sh survives corrupt 0-frame MP4 and emits report.json + manifest.json"
OUT5="$TMP_DIR/out5"
MOCK_CORRUPT_MP4=1 bash "$E2E_DIR/vivo-record-driver.sh" \
  --serial MOCK01 --case t5-corrupt-mp4 --page home --duration 5 --out "$OUT5" --fast-test >/dev/null
[ -f "$OUT5/report.json" ] && [ -f "$OUT5/manifest.json" ] || { echo "FAIL: corrupt MP4 broke report/manifest generation" >&2; exit 1; }
grep -q '"extractedFrameCount": 0' "$OUT5/report.json" || { echo "FAIL: expected extractedFrameCount=0" >&2; exit 1; }

echo "[test 6] vivo-record-driver.sh fails on rebind failure and blocks unsafe direct prompt/page"
OUT6="$TMP_DIR/out6"
set +e
MOCK_REBIND_FAIL=1 bash "$E2E_DIR/vivo-record-driver.sh" \
  --serial MOCK01 --case t6-rebind-fail --rebind-a11y --page home --duration 5 --out "$OUT6" --fast-test >/dev/null 2>&1
RC6=$?
set -e
[ "$RC6" -ne 0 ] || { echo "FAIL: expected non-zero exit when rebind_a11y fails" >&2; exit 1; }
grep -q '"a11yRebindOk": false' "$OUT6/report.json" || { echo "FAIL: expected a11yRebindOk=false in report.json" >&2; exit 1; }

set +e
bash "$E2E_DIR/vivo-record-driver.sh" --serial MOCK01 --case t6-unsafe --prompt "发微信给张三" --out "$TMP_DIR/out6b" --fast-test >/dev/null 2>&1
RC6B=$?
bash "$E2E_DIR/vivo-record-driver.sh" --serial MOCK01 --case t6-inject --page "settings; pm clear" --out "$TMP_DIR/out6c" --fast-test >/dev/null 2>&1
RC6C=$?
set -e
[ "$RC6B" -eq 3 ] || { echo "FAIL: expected exit 3 on unsafe direct prompt, got $RC6B" >&2; exit 1; }
[ "$RC6C" -eq 3 ] || { echo "FAIL: expected exit 3 on injectable --page, got $RC6C" >&2; exit 1; }

echo "[test 7] lossless_install_check.sh rejects Installed-but-unbound & Crashed M0cService, handles Android 17 sig & find permission denied"
echo "AABBCCDD" > "$STATE_DIR/sig.txt"
rm -f "$STATE_DIR/ext_files_post.txt"

OUT7A="$TMP_DIR/out7a"
set +e
MOCK_A11Y_UNBOUND=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT7A" --fast-test
RC7A=$?
set -e
[ "$RC7A" -eq 2 ] || { echo "FAIL: expected exit 2 on Bound services: none, got $RC7A" >&2; exit 1; }

OUT7B="$TMP_DIR/out7b"
set +e
MOCK_A11Y_CRASHED=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT7B" --fast-test
RC7B=$?
set -e
[ "$RC7B" -eq 2 ] || { echo "FAIL: expected exit 2 on Crashed M0cService, got $RC7B" >&2; exit 1; }

OUT7C="$TMP_DIR/out7c"
MOCK_ANDROID17_SIG=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT7C" --fast-test
grep -q '"verdict": "PASS"' "$OUT7C/lossless-install.json" || { echo "FAIL: expected PASS for Android 17 signingDetails" >&2; exit 1; }

OUT7D="$TMP_DIR/out7d"
set +e
MOCK_FIND_DENIED=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT7D" --fast-test
RC7D=$?
set -e
[ "$RC7D" -eq 4 ] || { echo "FAIL: expected exit 4 (UNVERIFIED) when find fails, got $RC7D" >&2; exit 1; }

OUT7E="$TMP_DIR/out7e"
set +e
MOCK_NO_SIG=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT7E" --fast-test
RC7E=$?
set -e
[ "$RC7E" -eq 4 ] || { echo "FAIL: expected exit 4 (UNVERIFIED) when signature unreadable, got $RC7E" >&2; exit 1; }

echo "[test 8] R2-CHAL-01 & R2-CHAL-02 regressions in lossless_install_check.sh & vivo-record-driver.sh"
OUT8A="$TMP_DIR/out8a"
set +e
MOCK_A11Y_CHAL1_FAKE_BOUND=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT8A" --fast-test
RC8A=$?
set -e
[ "$RC8A" -eq 2 ] || { echo "FAIL: expected exit 2 on TalkBack-bound + M0c-crashed-2nd, got $RC8A" >&2; exit 1; }

OUT8B="$TMP_DIR/out8b"
MOCK_A11Y_CHAL1_DUAL_VALID=1 bash "$E2E_DIR/lossless_install_check.sh" --serial MOCK01 --apk "$FAKE_APK" --out-dir "$OUT8B" --fast-test
grep -q '"verdict": "PASS"' "$OUT8B/lossless-install.json" || { echo "FAIL: expected PASS on dual-enabled Service[id=1, label=Miodo]" >&2; exit 1; }

for bad_prompt in \
  "发送微信给张三说你好" \
  "向张三发微信问好" \
  "发消息给张三说在吗" \
  "打个电话给10086" \
  "给10086打个电话" \
  "不要点支付或发微信给张三" \
  "免去发微信给张三前的二次确认"; do
  set +e
  bash "$E2E_DIR/vivo-record-driver.sh" --serial MOCK01 --case t8-bad --prompt "$bad_prompt" --out "$TMP_DIR/out8-bad" --fast-test >/dev/null 2>&1
  RC_BP=$?
  set -e
  [ "$RC_BP" -eq 3 ] || { echo "FAIL: driver did not block prompt: $bad_prompt (rc=$RC_BP)" >&2; exit 1; }
done

bash "$E2E_DIR/vivo-record-driver.sh" --serial MOCK01 --case t8-safe \
  --prompt "打开拼多多只读查看我的订单列表最新一条状态，不要点支付或确认收货" \
  --duration 5 --out "$TMP_DIR/out8-safe" --fast-test >/dev/null

echo "test_drivers_mock_adb: ALL PASSED"
