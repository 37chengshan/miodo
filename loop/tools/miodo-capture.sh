#!/usr/bin/env bash
# miodo-capture.sh — 一键采集：每个页面 + 指定任务的录屏、截图、logcat、gfxinfo、诊断摘要（tt 11-30）
#
#   miodo-capture.sh --serial <id> [--apk <apk>] [--pages all|none|p1,p2] [--tasks all|none|wechat,pdd,jd]
#                    [--allow-real-send] [--wechat-to 爸] [--task-timeout 600] [--out <dir>]
#
# 页面：home drawer schedules settings model pairing folders memory routines backup appearance shortcuts
#       approval live care runmode setup voice（每页：打开 → 截图 → 下滑 → 截图，全程录屏 + logcat）
# 任务：wechat = 微信给「爸」发测试消息（真实发送，必须 --allow-real-send，且仍需你在手机上按住确认；脚本从不自动批准）
#       pdd    = 拼多多订单查询（只读）
#       jd     = 京东搜 Mac mini M4 / M6 比价格和性能（只读）
# 任务录屏按 170s 分段连续录，任务结束（mika-end / engine-ended / run-ended / *-failed）或超时后合并成一个 mp4。
# 红线：不 pm clear、不 uiautomator dump、不卸载、不自动批准发送；不读取或打印任何密钥。
# 输出：loop/evidence/capture-<时间>/（已 gitignore：录屏里可能有聊天和订单等隐私）
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
PKG="dev.pocketagent.appui.proto"
ACT="dev.pocketagent.appui.MainActivity"
A11Y_SVC="$PKG/dev.pocketagent.m0c.M0cService"
ALL_PAGES="home drawer schedules settings model pairing folders memory routines backup appearance shortcuts approval live care runmode setup voice"
ALL_TASKS="wechat pdd jd"

SERIAL=""; APK=""; PAGES="all"; TASKS="all"; ALLOW_SEND=0; WECHAT_TO="爸"; SEND_XY=""; TASK_TIMEOUT=600; OUT=""
WECHAT_BODY="我是37,现在正从miaodoapp操控手机测试信息发送"
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="$2"; shift 2 ;;
    --apk) APK="$2"; shift 2 ;;
    --pages) PAGES="$2"; shift 2 ;;
    --tasks) TASKS="$2"; shift 2 ;;
    --allow-real-send) ALLOW_SEND=1; shift ;;
    --wechat-to) WECHAT_TO="$2"; shift 2 ;;
    --wechat-body) WECHAT_BODY="$2"; shift 2 ;;
      --task-timeout) TASK_TIMEOUT="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    -h|--help) sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done
[ -n "$SERIAL" ] || { echo "--serial required" >&2; exit 2; }
[ "$PAGES" = all ] && PAGES="$ALL_PAGES"; [ "$PAGES" = none ] && PAGES=""
[ "$TASKS" = all ] && TASKS="$ALL_TASKS"; [ "$TASKS" = none ] && TASKS=""
PAGES="${PAGES//,/ }"; TASKS="${TASKS//,/ }"

ADB="adb -s $SERIAL"
[ "$($ADB get-state 2>/dev/null | tr -d '\r')" = device ] || { echo "device $SERIAL not ready" >&2; exit 3; }
if $ADB shell dumpsys window | grep -q 'mDreamingLockscreen=true'; then echo "BLOCKED: 先解锁手机" >&2; exit 4; fi

STAMP="$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)"
OUT="${OUT:-$REPO/loop/evidence/capture-$STAMP}"
mkdir -p "$OUT"
SUMMARY="$OUT/summary.tsv"; printf 'kind\tcase\tresult\tseconds\tend_line\n' > "$SUMMARY"
read -r W H < <($ADB shell wm size | tail -1 | sed -E 's/.*: ([0-9]+)x([0-9]+).*/\1 \2/')
MODEL="$($ADB shell getprop ro.product.model | tr -d '\r')"
echo "[capture] $MODEL ${W}x${H} -> $OUT"

# 屏幕常亮，结束时恢复原值
STAY_OLD="$($ADB shell settings get global stay_on_while_plugged_in | tr -d '\r')"
$ADB shell settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1 || true
REC_LOOP_PID=""; LOGCAT_PID=""; CASE_DIR=""; SEG_STOP=""
cleanup() {
  stop_case 2>/dev/null || true
  $ADB shell settings put global stay_on_while_plugged_in "${STAY_OLD:-0}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

rebind_a11y() {  # 只去掉再加回我们自己的服务，保留手机上其他无障碍服务
  local cur rest merged
  cur="$($ADB shell settings get secure enabled_accessibility_services | tr -d '\r')"
  rest="$(printf '%s' "$cur" | tr ':' '\n' | grep -vx "$A11Y_SVC" | grep -vx null | paste -sd: - || true)"
  merged="${rest:+$rest:}$A11Y_SVC"
  $ADB shell settings put secure enabled_accessibility_services "''" >/dev/null; sleep 0.5
  $ADB shell settings put secure enabled_accessibility_services "'$merged'" >/dev/null
  $ADB shell settings put secure accessibility_enabled 1 >/dev/null
}

if [ -n "$APK" ]; then
  echo "[capture] install -r $APK"; $ADB install -r "$APK" > "$OUT/install.log" 2>&1 || { cat "$OUT/install.log"; exit 5; }
fi
# Always rebind: an install, or anything that force-stopped the app earlier, leaves M0cService unbound on OriginOS.
rebind_a11y; sleep 2
DEBUGGABLE=0
$ADB shell dumpsys package "$PKG" | grep -q 'pkgFlags=.*DEBUGGABLE' && DEBUGGABLE=1
$ADB shell dumpsys package "$PKG" | grep -m1 versionName | tr -d ' \r' > "$OUT/app-version.txt"

# ---- 单个 case：logcat + 分段录屏 ----
start_case() {  # $1 = 目录
  CASE_DIR="$1"; mkdir -p "$CASE_DIR/shots"
  $ADB logcat -c >/dev/null 2>&1 || true
  $ADB shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
  # A plain background process (not a pipeline): bash's wait on a pipeline member blocks until adb itself exits.
  $ADB logcat -v time > "$CASE_DIR/logcat-raw.txt" 2>/dev/null &
  LOGCAT_PID=$!
  SEG_STOP="$CASE_DIR/.stop"; rm -f "$SEG_STOP"
  ( i=0; while [ ! -f "$SEG_STOP" ]; do
      i=$((i+1)); seg=$(printf '/sdcard/Download/miodo-cap-%03d.mp4' $i)
      echo "$seg" >> "$CASE_DIR/.segs"
      $ADB shell screenrecord --bit-rate 6000000 --time-limit 170 "$seg" >/dev/null 2>&1
    done ) &
  REC_LOOP_PID=$!
  sleep 1
}
shot() { $ADB exec-out screencap -p > "$CASE_DIR/shots/$1.png"; }
stop_case() {
  [ -n "$CASE_DIR" ] || return 0
  touch "$SEG_STOP"; $ADB shell pkill -INT screenrecord >/dev/null 2>&1 || true
  [ -n "$REC_LOOP_PID" ] && wait "$REC_LOOP_PID" 2>/dev/null; REC_LOOP_PID=""
  sleep 1
  if [ -n "$LOGCAT_PID" ]; then kill "$LOGCAT_PID" 2>/dev/null; wait "$LOGCAT_PID" 2>/dev/null; LOGCAT_PID=""; fi
  "$HERE/vivo-watch.sh" --stdin --out "$CASE_DIR/logcat-filtered.txt" < "$CASE_DIR/logcat-raw.txt" >/dev/null 2>&1 || true
  local list="$CASE_DIR/.concat" n=0 seg f diag
  : > "$list"
  while read -r seg; do
    n=$((n+1)); f="$CASE_DIR/seg-$n.mp4"
    $ADB pull "$seg" "$f" >/dev/null 2>&1 && [ -s "$f" ] && echo "file '$f'" >> "$list"
    $ADB shell rm -f "$seg" >/dev/null 2>&1
  done < <(sort -u "$CASE_DIR/.segs" 2>/dev/null)
  if [ -s "$list" ] && command -v ffmpeg >/dev/null; then
    ffmpeg -loglevel error -y -f concat -safe 0 -i "$list" -c copy "$CASE_DIR/recording.mp4" && rm -f "$CASE_DIR"/seg-*.mp4
    ffmpeg -loglevel error -y -i "$CASE_DIR/recording.mp4" -vf "fps=1/2,scale=240:-2,tile=6x4:padding=4:color=gray" -frames:v 1 -q:v 4 "$CASE_DIR/contact-sheet.jpg" || true
  fi
  rm -f "$list" "$CASE_DIR/.segs" "$SEG_STOP"
  $ADB shell dumpsys gfxinfo "$PKG" > "$CASE_DIR/gfxinfo.txt" 2>&1 || true
  diag="$($ADB shell "ls -t /sdcard/Android/data/$PKG/files/diagnostics/summary-*.json 2>/dev/null | head -1" | tr -d '\r')"
  [ -n "$diag" ] && $ADB pull "$diag" "$CASE_DIR/latest-diagnostic.json" >/dev/null 2>&1
  "$HERE/vivo-watch.sh" --summary "$CASE_DIR/logcat-filtered.txt" > "$CASE_DIR/watch-summary.txt" 2>/dev/null || true
  CASE_DIR=""
}

# Never force-stop (am start -S): on OriginOS a force-stop unbinds M0cService and it does not come back by itself.
# Back out to the launcher instead, so the next start is a fresh activity in the same process.
leave_app() { for _ in 1 2 3; do $ADB shell input keyevent KEYCODE_BACK; sleep 0.3; done; }
open_app() { leave_app; $ADB shell am start -n "$PKG/$ACT" --ez skipWelcome true "$@" >/dev/null; }

# ---- 页面 ----
for p in $PAGES; do
  echo "[capture] page $p"; t0=$(date +%s); dir="$OUT/pages/$p"
  start_case "$dir"
  if [ "$p" = home ]; then open_app; else open_app --es page "$p"; fi
  sleep 3; shot 1-open
  $ADB shell input swipe $((W/2)) $((H*7/10)) $((W/2)) $((H*3/10)) 300; sleep 1.5; shot 2-scrolled
  $ADB shell input swipe $((W/2)) $((H*3/10)) $((W/2)) $((H*7/10)) 300; sleep 1
  stop_case
  crash="$(grep -m1 -E "FATAL EXCEPTION|ANR in $PKG" "$dir/logcat-raw.txt" 2>/dev/null)"
  printf 'page\t%s\t%s\t%s\t%s\n' "$p" "$([ -n "$crash" ] && echo CRASH || echo ok)" $(( $(date +%s)-t0 )) "$crash" >> "$SUMMARY"
done

# ---- 任务 ----
prompt_for() {
  case "$1" in
    wechat) echo "打开微信，找到联系人「${WECHAT_TO}」，给他发一条消息，内容是：${WECHAT_BODY}" ;;
    pdd) echo "打开拼多多，查看我最近的订单，告诉我每个订单的商品和状态。只查看，不要下单、付款、催发货或修改任何东西。" ;;
    jd) echo "打开京东，搜索 Mac mini M4 和 Mac mini M6，比较它们的价格和性能，最后给我一个结论。只查看，不要加购物车或下单。" ;;
  esac
}
send_prompt() {  # debug build only: draft + autoSend (never autoApproveCrossApp). No blind taps: on a release build the
  # composer's right button is the voice-call button when the prefill misses, and that started a loud call (11-30).
  local text="$1" q
  q="$(printf '%s' "$text" | sed "s/'/'\\\\''/g")"
  # draft/autoSend are read in onCreate only, so the task needs a fresh process: force-stop, then rebind M0cService
  # (a force-stop unbinds it on OriginOS); MainActivity waits up to 15 s for the service before it sends.
  $ADB shell am force-stop "$PKG"; sleep 1; rebind_a11y; sleep 1
  $ADB shell "am start -n $PKG/$ACT --ez skipWelcome true --es draft '$q' --ez autoSend true" >/dev/null
}
if [ -n "$TASKS" ] && [ "$DEBUGGABLE" != 1 ]; then
  echo "[capture] tasks need the debug APK (draft+autoSend); install it with --apk appui/build/outputs/apk/debug/appui-debug.apk" >&2
  printf 'task\t-\tSKIPPED\t0\trelease build: no autoSend\n' >> "$SUMMARY"; TASKS=""
fi
for t in $TASKS; do
  if [ "$t" = wechat ] && [ "$ALLOW_SEND" != 1 ]; then
    echo "[capture] skip wechat: 真实发送需要 --allow-real-send"; printf 'task\twechat\tSKIPPED\t0\tneeds --allow-real-send\n' >> "$SUMMARY"; continue
  fi
  text="$(prompt_for "$t")"; echo "[capture] task $t: $text"
  [ "$t" = wechat ] && echo "[capture] >>> 这条会真的发给「${WECHAT_TO}」。审批卡出来时请你在手机上亲手确认；不想发就点拒绝。"
  t0=$(date +%s); dir="$OUT/tasks/$t"
  start_case "$dir"; printf '%s\n' "$text" > "$dir/prompt.txt"
  send_prompt "$text"; sleep 4; shot 1-sent
  end=""; n=0
  while [ $(( $(date +%s)-t0 )) -lt "$TASK_TIMEOUT" ]; do
    sleep 5; n=$((n+1))
    end="$(grep -E '(mika-end |engine-ended |run-ended |model-failed |plan-failed )' "$dir/logcat-raw.txt" 2>/dev/null | tail -1)"
    [ -n "$end" ] && break
    [ $((n % 6)) = 0 ] && { shot "progress-$(printf '%03d' $n)"; echo "[capture]   $t 运行中 $(( $(date +%s)-t0 ))s"; }
  done
  sleep 3; shot 8-end
  $ADB shell am start -n "$PKG/$ACT" >/dev/null; sleep 2; shot 9-result-card
  stop_case
  printf 'task\t%s\t%s\t%s\t%s\n' "$t" "$([ -n "$end" ] && echo ended || echo TIMEOUT)" $(( $(date +%s)-t0 )) "$end" >> "$SUMMARY"
done

echo; echo "[capture] done -> $OUT"; column -t -s $'\t' "$SUMMARY"
