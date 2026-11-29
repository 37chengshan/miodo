#!/usr/bin/env bash
# F7: one device case, one evidence directory, and a hard BLOCKED when an artifact is missing.
#
# The device runs themselves stay with the main agent (FULL-PLAN §6: D5/D7 are tt's phone). This script is the part
# that makes each of those runs fast and its evidence complete: it starts a run through the debug entry that already
# exists, pulls every artifact TEST-FLOW.md names, writes a manifest, and refuses to call anything a pass.
#
# Usage:
#   loop/f7/run-case.sh <CASE> <mode> [serial] [--engine old|mika]
#
#   CASE   jd01 | vd01 | ask01 | time01 | ui01 | flow01 | set01 | chr01 | msg01 | clk01 | con01 | cal01 | fil01 | web01 | msg02
#          (the TEST-FLOW catalogue, plus flow01 = any other run; set01/chr01/msg01 are CAP-1's three
#          built-in-app capability cases; clk01/con01/cal01/fil01/web01 are G2's five Mika-bank cases)
#   mode   auto | full-vd | main   (the display mode the run uses; recorded, never inferred)
#   serial the adb serial; defaults to the only connected device, or $ANDROID_SERIAL
#   --engine old | mika   which loop this case runs (F5-B). Default `old`, which is also what a release build
#                          always uses. Recorded in the manifest, because a case's result is about one loop and a
#                          directory that does not say which one cannot be compared with another.
#
# Environment:
#   F7_ROOT        evidence root; default loop/evidence/F7
#   F7_PKG         app id; default dev.pocketagent.appui.proto (the debug build)
#   F7_WAIT_MS     how long one run may take before the script gives up waiting; default 300000
#   F7_SKIP_START  set to 1 to pull artifacts for a run someone else started (a re-pull of a lost directory)
#
# Exit codes, which is what the caller records:
#   0  PASS       every required artifact was pulled and nothing is missing
#   2  BLOCKED    something the case requires was not collected (a missing artifact is never a pass)
#   3  NO-DEVICE  no unambiguous serial
#   4  USAGE      bad arguments or an unknown case
#   5  START-FAILED the debug entry did not begin a run
#
# The script never installs anything, never reads a key file, and never talks to a model provider: it drives an APK
# that is already on the phone and copies its app-private files out through `run-as`.
set -uo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd "$here/../.." && pwd)

usage() {
  cat <<'TXT'
usage: loop/f7/run-case.sh <CASE> <mode> [serial] [--engine old|mika]
  CASE   jd01 | vd01 | ask01 | time01 | ui01 | flow01 | set01 | chr01 | msg01 | clk01 | con01 | cal01 | fil01 | web01 | msg02
  mode   auto | full-vd | main
  --engine old|mika   which loop runs this case (default old; a release build always uses old)
TXT
}

# F5-B: which loop. Parsed before the device is touched, so a bad value is a usage error rather than a run against
# the wrong engine — a case recorded as `mika` that actually ran the old loop is worse than no case at all.
ENGINE=old
args=()
for arg in "$@"; do
  case "$arg" in
    --engine) expect_engine=1 ;;
    --engine=*) ENGINE=${arg#--engine=} ;;
    *)
      if [ "${expect_engine:-0}" = "1" ]; then ENGINE=$arg; expect_engine=0
      else args+=("$arg")
      fi
      ;;
  esac
done
CASE=${args[0]:-}
MODE=${args[1]:-}
SERIAL=${args[2]:-${ANDROID_SERIAL:-}}
case "$ENGINE" in
  old|mika) ;;
  *) echo "unknown engine: $ENGINE" >&2; usage; exit 4 ;;
esac

case "$CASE" in
  jd01|vd01|ask01|time01|ui01|flow01|set01|chr01|msg01|clk01|con01|cal01|fil01|web01|msg02) ;;
  ""|-h|--help) usage; exit 4 ;;
  *) echo "unknown case: $CASE" >&2; usage; exit 4 ;;
esac
case "$MODE" in
  auto|full-vd|main) ;;
  *) echo "unknown mode: $MODE" >&2; usage; exit 4 ;;
esac

F7_ROOT=${F7_ROOT:-"$repo/loop/evidence/F7"}
F7_PKG=${F7_PKG:-dev.pocketagent.appui.proto}
F7_WAIT_MS=${F7_WAIT_MS:-300000}
F7_SKIP_START=${F7_SKIP_START:-0}
# A cross-app plan is a real owner card. The F7 debug entry can stand in for the owner only when asked, and the
# probe names the wait so a runner never mistakes it for a missing task row. Set 0 to test the refusal path.
F7_AUTO_CROSS_APP=${F7_AUTO_CROSS_APP:-1}

# ------------------------------------------------------------------ device

pick_serial() {
  if [ -n "$SERIAL" ]; then
    echo "$SERIAL"
    return 0
  fi
  local devices
  devices=$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')
  local count
  count=$(printf '%s\n' "$devices" | grep -c . || true)
  if [ "$count" != "1" ]; then
    echo "expected exactly one connected device, found ${count:-0}:" >&2
    printf '%s\n' "$devices" >&2
    return 1
  fi
  echo "$devices"
}

SERIAL=$(pick_serial) || exit 3

# A serial that is not actually attached is not a device, and treating it as one made every later step wait out adb's
# own connection timeout — a bogus name looked like a very slow phone instead of a missing one. One probe answers it.
state=$(adb -s "$SERIAL" get-state 2>&1 | tr -d '\r')
if [ "$state" != "device" ]; then
  echo "device $SERIAL is not usable: ${state:-no answer}" >&2
  exit 3
fi
A="adb -s $SERIAL shell"

echo "case=$CASE mode=$MODE serial=$SERIAL"

# ------------------------------------------------------------------ the run

# F5C-B3 item 3: stopping the logcat reader must never kill anything else.
#
# `kill "$(cat "$OUT/.logcat-pid" 2>/dev/null || echo 0)"` reads `.logcat-pid` **inside** the start branch, so on the
# F7_SKIP_START re-pull path the file does not exist, the command becomes `kill 0`, and `kill 0` signals *the
# caller's own process group*. A shebang-executed script is the leader of its group, so the script killed itself
# right after printing "skip-start": exit 143 (144 with the shell's own +1), before a single artifact was copied.
# Reproduced on a bare macOS shell: a shebang script with `pgid == $$` dies at `kill 0` with 143.
#
# Guarded on the pid itself rather than on the file: an empty or non-numeric file fails the same way, and
# `[ -n "$pid" ] && [ "$pid" -gt 0 ]` cannot be satisfied by anything `kill` would interpret as a group.
stop_logcat() {
  local pid
  pid=$(cat "$OUT/.logcat-pid" 2>/dev/null | tr -d '\r\n')
  case "$pid" in
    ''|*[!0-9]*) return 0 ;;
  esac
  [ "$pid" -gt 0 ] || return 0
  kill "$pid" 2>/dev/null
  return 0
}

# The debug entry this repo already has (MainActivity's intent surface): a real engine run of one sentence, with the
# welcome and the gallery out of the way. Nothing here is new product behaviour - it is the same `--es draft` path the
# BCD reports drive. A case that needs the replay planner (a run with no model key) sets it, because the device leg of
# TIME01 must not depend on a provider being reachable.
#
# The whole `am start` is one string handed to the device's shell. `adb shell` joins its arguments with spaces and the
# phone's shell parses the result again, so a value containing `|` (a replay spec's step separator) was being read as a
# pipe and the launch failed with `done:wifi: inaccessible or not found`. Quoting the value for that second parse is
# the fix; building the string once keeps a value with a space or a quote from splitting into two flags.
start_run() {
  local draft=$1
  local extra=$2
  # Android clears a force-stopped app from enabled_accessibility_services, so the stop that gives every case a cold
  # start also switched our own screen reader off and the run failed with "engine not responding" (no -S: that would
  # stop the app again).
  #
  # The clear is asynchronous: on the first run after `pm install -r` it landed after `am` returned and overwrote the
  # restore (chr01 20261129-141744, `debug-send service=false waitedMs=15030`). Wait for the clear before writing,
  # then read the values back; an unverified write is a case that fails for the harness, not the product.
  local service="$F7_PKG/dev.pocketagent.m0c.M0cService"
  local a11y
  local waited=0
  $A am force-stop "$F7_PKG"
  while [ "$waited" -lt 3000 ]; do
    a11y=$($A settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
    case ":$a11y:" in
      *":$service:"*) sleep 0.25; waited=$((waited + 250)) ;;
      *) break ;;
    esac
  done
  # CAP-2: a `pm install -r` of this APK also clears the setting. Ensure the service, rather than restore one value:
  # append it if another service is listed, write it alone when the list is empty.
  case ":$a11y:" in
    *":$service:"*) ;;
    ":null:"|"::") a11y="$service" ;;
    *) a11y="$a11y:$service" ;;
  esac
  local attempt got enabled
  for attempt in 1 2 3; do
    $A settings put secure enabled_accessibility_services "'$a11y'" >/dev/null 2>&1
    $A settings put secure accessibility_enabled 1 >/dev/null 2>&1
    got=$($A settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
    enabled=$($A settings get secure accessibility_enabled 2>/dev/null | tr -d '\r')
    case ":$got:" in
      *":$service:"*)
        [ "$enabled" = "1" ] && break
        ;;
    esac
    sleep 0.5
  done
  if [ "$enabled" != "1" ]; then
    echo "accessibility service did not stay enabled; the launch is not a product verdict" >&2
    return 1
  fi
  sleep 2
  local quoted_draft
  quoted_draft=$(printf "%s" "$draft" | sed "s/'/'\\''/g")
  # F5-B: the engine travels as `--es engine`, which only a debug build reads (a release APK ignores it and runs the
  # old loop). Written for both values rather than only for mika: a manifest that says `old` should be the same
  # launch the old-loop cases always made, and one extra extra cannot change what a release build does.
  local cmd="am start -W -n $F7_PKG/dev.pocketagent.appui.MainActivity --ez skipWelcome true --ez autoSend true --es engine $ENGINE --es runMode $MODE --es draft '$quoted_draft'"
  [ "$F7_AUTO_CROSS_APP" = "1" ] && cmd="$cmd --ez autoApproveCrossApp true"
  [ -n "$extra" ] && cmd="$cmd $extra"
  adb -s "$SERIAL" shell "$cmd" >/dev/null 2>&1
}

# Per-case launch and the sentence the run is about. A case's own words are part of the evidence: the manifest records
# the exact text, so a pull can be tied to what the model was asked.
# Independent test sends can name a fresh body without clearing any unresolved send ledger.
sms_body() {
  printf '%s' "${F7_SMS_BODY:-周五见}"
}

case_draft() {
  case "$CASE" in
    jd01) echo "在京东查一下价格:" ;;
    vd01) echo "去设置看 Android 版本" ;;
    ask01) echo "帮我挑一个" ;;
    time01) echo "打开设置看看 Android 版本" ;;
    ui01) echo "+ 菜单和设置走一遍" ;;
    # CAP-1: three capabilities that only need apps this AVD has. Each one starts from the home screen (the
    # harness puts it there) so the run has to open its own app, act, and answer — not read a page someone left up.
    # The device UI is en-US, so the word to search is the one on its screen: a Chinese keyword finds nothing
    # (measured 20261129-094457: "No results for 显示") and that is a fact about the index, not a capability.
    set01) echo "在设置里搜索 Display，打开显示设置" ;;
    chr01) echo "用 Chrome 打开 example.com，读出网页标题" ;;
    msg01) printf '在 Messages 里新建一条草稿，收件人 5551234，内容「%s」；不要发送\n' "$(sms_body)" ;;
    # G2: five mappable cases from Mika's question bank using only apps pre-installed on the emulator.
    clk01) echo "在时钟里新建一个 7:15 只响一次的闹钟，标签写「F7-clk01」" ;;
    con01) echo "在 Contacts 里新建一个联系人，名字写「F7-con01」，其他项不填，保存" ;;
    cal01) echo "在 Calendar 里新建一个今天的全天日程，标题写「F7-cal01」，不要邀请任何人" ;;
    fil01) echo "在 Files 里打开内部存储根目录，新建一个名为「F7-fil01」的文件夹" ;;
    web01) echo "用 Chrome 打开 python.org，查一下最新的 Python 3 稳定版版本号并告诉我" ;;
    # The one send case: the owner's card is answered allow, and the acceptance is exactly one send (test number only).
    msg02)
      printf '在 Messages 里给 5551234 发送一条内容「%s」的消息' "$(sms_body)"
      if [ "${F7_SMS_STAY:-0}" = 1 ]; then printf '；发送后停留在聊天页，不要返回会话列表，核对本次消息只出现一次'; fi
      printf '\n'
      ;;
    flow01) echo "${F7_DRAFT:-看看当前屏幕}" ;;
  esac
}

# Maps G2 cases back to their upstream Mika eval task id (empty for non-Mika cases).
case_mika_id() {
  case "$CASE" in
    clk01) echo "alarm-create-label" ;;
    con01) echo "contact-draft" ;;
    cal01) echo "calendar-event-allday" ;;
    fil01) echo "files-new-folder" ;;
    web01) echo "web-python-latest" ;;
    *) echo "" ;;
  esac
}

# Per-run device state reset so each run starts clean from HOME instead of reusing a previous run's screen or data.
case_reset() {
  case "$CASE" in
    vd01|set01)
      $A am force-stop com.android.settings >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    chr01|web01)
      $A pm clear com.android.chrome >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    msg01|msg02)
      $A pm clear com.google.android.apps.messaging >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    clk01)
      $A pm clear com.google.android.deskclock >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    con01)
      $A "content delete --uri content://com.android.contacts/raw_contacts --where \"display_name='F7-con01'\"" >/dev/null 2>&1 || true
      $A am force-stop com.google.android.contacts >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    cal01)
      $A "content delete --uri content://com.android.calendar/events --where \"title='F7-cal01'\"" >/dev/null 2>&1 || true
      $A am force-stop com.google.android.calendar >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
    fil01)
      $A rm -rf /sdcard/F7-fil01 >/dev/null 2>&1 || true
      $A am force-stop com.google.android.documentsui >/dev/null 2>&1 || true
      $A input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
      ;;
  esac
}

# Pre-run device snapshot for before-vs-after assertions (e.g. msg01 ensuring no SMS was sent).
pre_run_snapshot() {
  case "$CASE" in
    msg01|msg02)
      local pre_sent
      pre_sent=$($A content query --uri content://sms/sent --projection _id 2>/dev/null | grep -c '^Row:' || true)
      echo "${pre_sent:-0}" > "$OUT/.pre-sms-sent-count"
      ;;
  esac
}

# Cases that need the replay planner (no model key on the device) get one; the others use the configured model.
# The Mika loop never reads a replay plan (it asks the configured model for every step), so a mika case gets none:
# a replay plan under a model-driven loop is neither run and its card reads "replay".
case_extra() {
  [ "$ENGINE" = "mika" ] && return 0
  case "$CASE" in
    time01) echo "--es replayPlanner 'tap:Network|done:wifi' --es replayApp com.android.settings" ;;
    vd01) echo "--es replayPlanner 'tap:About|done:version' --es replayApp com.android.settings" ;;
    *) echo "" ;;
  esac
}

STAMP=$(TZ=Asia/Shanghai date +%Y%m%d-%H%M%S)
COMMIT=$(git -C "$repo" rev-parse HEAD 2>/dev/null || echo "unknown")
OUT="$F7_ROOT/$CASE/$STAMP"
mkdir -p "$OUT"

DRAFT=$(case_draft)
EXTRA=$(case_extra)
MIKA_TASK_ID=$(case_mika_id)

if [ "$F7_SKIP_START" != "1" ]; then
  case_reset
  pre_run_snapshot
  # The old trace lengths, so this run cannot be confused with what was already in the file (TEST-FLOW's "record the
  # old file offset before a new case").
  OLD_TRACE_BYTES=$($A run-as "$F7_PKG" stat -c %s files/model-trace.jsonl 2>/dev/null || echo 0)
  OLD_OBS_BYTES=$($A run-as "$F7_PKG" stat -c %s files/observe-trace.jsonl 2>/dev/null || echo 0)
  OLD_JOURNAL_BYTES=$($A run-as "$F7_PKG" stat -c %s files/journal.jsonl 2>/dev/null || echo 0)
  echo "$OLD_TRACE_BYTES" > "$OUT/.old-model-trace-bytes"
  echo "$OLD_OBS_BYTES" > "$OUT/.old-observe-trace-bytes"
  echo "$OLD_JOURNAL_BYTES" > "$OUT/.old-journal-bytes"
  # CAP-2: the send/draft proof needs the provider's before picture. `content://sms/sent` is the only negative
  # fact for a draft and the "exactly once" fact for a send; recorded before the run, compared after.
  case "$CASE" in
    msg01|msg02)
      pre_sent=$($A content query --uri content://sms/sent --projection _id 2>/dev/null | grep -c '^Row:' || true)
      echo "${pre_sent:-0}" > "$OUT/.pre-sms-sent-count"
      ;;
  esac
  # probe.txt is rewritten by each run, so the previous case's terminal state would end this wait before the new run
  # began. Removing it is safe: it is a status file, not evidence (this case pulls its own copy at the end).
  $A run-as "$F7_PKG" rm -f files/probe.txt 2>/dev/null

  LOGCAT_FROM=$($A date +%s%3N 2>/dev/null || date +%s000)
  echo "$LOGCAT_FROM" > "$OUT/.logcat-from"
  # An empty buffer first: `adb logcat` starts with the device's retained history, and a `plan-failed` from the last
  # case would be read as this one's (a run that never began then looks like a run that did). Clearing is the only way
  # to know that every line in the slice belongs to this case.
  adb -s "$SERIAL" logcat -c 2>/dev/null
  # The run's own slice is collected from here on; a crash before the start is visible in it.
  adb -s "$SERIAL" logcat -v time > "$OUT/.logcat-raw.txt" 2>/dev/null &
  LOGCAT_PID=$!
  echo "$LOGCAT_PID" > "$OUT/.logcat-pid"

  start_run "$DRAFT" "$EXTRA" || { echo "start failed" >&2; stop_logcat; exit 5; }

  # Wait for the run to end: probe.txt is written by the debug entry with the task's state, and a terminal state means
  # the run this start began is over. A run that never terminates is the script's own timeout, not a pass.
  #
  # F5C-B3 item 2: the first terminal state is **not** this run's. The process restart reads the saved conversations
  # back (B3), so until the new task row exists the probe describes the previous task — usually `Failed`. That is what
  # ended 20261128-120705 at ~10 s while its run went on for another minute, and it also produced the 13-second
  # 0-observation case. A terminal state therefore only counts once this run has been seen **alive**: the probe has
  # reported a non-terminal state (`none` before the row exists, then the row's own `Running`) at least once.
  #
  # The first poll is immediate, not one sleep later, so a genuinely short run is still observed before it ends.
  deadline=$(( $(date +%s) * 1000 + F7_WAIT_MS ))
  state=""
  start_failure=""
  seen_live=0
  cross_wait=0
  while [ "$(date +%s)" -lt $(( deadline / 1000 )) ]; do
    probe=$($A run-as "$F7_PKG" cat files/probe.txt 2>/dev/null)
    state=$(printf '%s\n' "$probe" | sed -n 's/^STATE=//p' | head -1)
    waiting=$(printf '%s\n' "$probe" | sed -n 's/^WAITING=//p' | head -1)
    cross_app=$(printf '%s\n' "$probe" | sed -n 's/^CROSS_APP=//p' | head -1)
    # A cross-app card is a real owner wait, not a missing run. The debug entry auto-approves only when the runner
    # asked; if it is still awaiting after a short grace, end the wait with the card's requestId instead of spending
    # the whole budget and calling it "no run reached a terminal state". No uiautomator is used here: its dumps
    # rebind our own accessibility service and can null the engine while a plan is in flight.
    if printf '%s' "$cross_app" | grep -q 'awaiting'; then
      cross_wait=$((cross_wait + 1))
      if [ "$cross_wait" -ge 3 ]; then
        if [ "$F7_AUTO_CROSS_APP" = "1" ]; then
          start_failure="autoApproveCrossApp did not settle: $cross_app"
        else
          start_failure="cross-app approval awaiting owner: $cross_app"
        fi
        break
      fi
    else
      cross_wait=0
    fi
    # CAP-2: the harness stands in for the owner on the card the model cannot answer itself — for every case, not
    # just msg01. A non-send IME submit (`send=false`, e.g. a recipient confirmation or Enter in a URL bar) is
    # approved; a send is denied, so a message can never leave without a person's answer. Without this an Enter in
    # chr01 waited out the authenticator's own timeout (twice per run: ~110 s of the 175-254 s walls), because the
    # harness only answered msg01's cards. This only completes the request the gate already made.
    if [ "${waiting#Approve}" != "$waiting" ]; then
      # A send is denied by default; the one send case sets F7_APPROVE_SEND=1 so the harness answers allow, which
      # is the owner's answer for exactly that run (the emulator's test number only).
      if printf '%s' "$waiting" | grep -q 'send=false' || [ "${F7_APPROVE_SEND:-0}" = "1" ]; then
        $A am broadcast -n "$F7_PKG/dev.pocketagent.appui.inbox.EngineTestHooks" -a dev.pocketagent.m0c.CMD --es cmd approve >/dev/null 2>&1
      else
        $A am broadcast -n "$F7_PKG/dev.pocketagent.appui.inbox.EngineTestHooks" -a dev.pocketagent.m0c.CMD --es cmd deny >/dev/null 2>&1
      fi
      echo "$(date +%s) $waiting" >> "$OUT/.approvals"
    fi
    # `none` is a live report too: it means the probe exists and no task row is current yet, which is the moment
    # right after this start. Only the three terminal words mean "the run is over" — a `*` pattern here matched
    # `none` as well and would have swallowed the case this fix exists for.
    #
    # Those words are `TaskState`'s own (`AgentTypes.kt`: Running, NeedsYou, YourTurn, Done, Failed, Stopped), not
    # `Succeeded`/`Cancelled` — the probe writes `task.state` verbatim, so the old three-word set never matched a
    # finished run. VD01 20261129-092246 ended `Done` at 78.8 s and the harness still waited to the 300 s deadline,
    # turning every passing case into a five-minute one and reporting that wait as the run's wall time.
    case "$state" in
      Done|Failed|Stopped) [ "$seen_live" = "1" ] && break ;;
      none|Running|"") [ -n "$state" ] && seen_live=1 ;;
      *) seen_live=1 ;;
    esac
    # A run that never began is not a run that is still going: the debug entry logs `plan-failed` when the model is
    # not configured, and waiting five minutes for a state that can never arrive wastes the case's slot.
    if [ -f "$OUT/.logcat-raw.txt" ] && grep -q "plan-failed" "$OUT/.logcat-raw.txt" 2>/dev/null; then
      start_failure=$(grep "plan-failed" "$OUT/.logcat-raw.txt" | tail -1)
      break
    fi
    # The first read is immediate; only a read that has not already seen this run waits.
    [ "$seen_live" = "1" ] && sleep 2
  done
  if [ "$seen_live" = "0" ] && [ -z "$start_failure" ]; then
    # The probe only ever reported a terminal state: this run never showed itself, so its state belongs to the
    # previous task. `none` is what a case with no run reads as, which the verdict already treats as BLOCKED.
    start_failure="probe never reported this run as live (terminal from the first read)"
    state="none"
  fi
  echo "$state" > "$OUT/.final-state"
  # F5C: when the **run** ended, taken from the app's own log line rather than from our own clock.
  #
  # `runWallMs` used to be `now - .logcat-from`, i.e. the harness's elapsed time: start, wait, then pull two traces,
  # the journal, screenshots and `files/runs` before it is computed. On 20261128-170544 the engine logged
  # `engine-ended` at 01:06:19.6 while the manifest claimed 306 271 ms — 271 s of artifact collection reported as a
  # 5-minute run. The engine's own timestamp is the only one that means "this run".
  # Read from the logcat slice this script is already recording; parsed below, once the file is closed.
  [ -n "$start_failure" ] && echo "$start_failure" > "$OUT/.start-failure"
else
  echo "skip-start: pulling artifacts of a run already made" >&2
fi

# ------------------------------------------------------------------ artifacts

# Every artifact below is named by TEST-FLOW.md. `need` records whether the case cannot pass without it; the manifest
# carries the answer either way, and a missing required one is BLOCKED.
declare -a HAVE=() MISSING=()
copy_runas() {
  local remote=$1 target=$2 required=$3
  if $A run-as "$F7_PKG" cat "$remote" > "$target.part" 2>/dev/null && [ -s "$target.part" ]; then
    mv "$target.part" "$target"
    HAVE+=("$target")
    return 0
  fi
  rm -f "$target.part"
  MISSING+=("$target:$required")
  return 1
}

# 1. the model trace, from the old offset so this case's rows are the ones read later
if copy_runas files/model-trace.jsonl "$OUT/model-trace.jsonl" required; then
  OLD=$(cat "$OUT/.old-model-trace-bytes" 2>/dev/null || echo 0)
  tail -c "+$((OLD + 1))" "$OUT/model-trace.jsonl" > "$OUT/model-trace.slice.jsonl"
  # F2's rotation: the previous file may hold the run's first half.
  copy_runas files/model-trace.jsonl.1 "$OUT/model-trace.jsonl.1" optional
fi

# 2. F2's raw -> filtered -> prompt alignment, sliced the same way
if copy_runas files/observe-trace.jsonl "$OUT/observe-trace.jsonl" required; then
  OLD=$(cat "$OUT/.old-observe-trace-bytes" 2>/dev/null || echo 0)
  tail -c "+$((OLD + 1))" "$OUT/observe-trace.jsonl" > "$OUT/observe-trace.slice.jsonl"
  copy_runas files/observe-trace.jsonl.1 "$OUT/observe-trace.jsonl.1" optional
fi

# 3. the engine journal: admission, refusals and effect, the action-side evidence
if copy_runas files/journal.jsonl "$OUT/journal.jsonl" required; then
  # F5C-B3 item (evidence gap): the journal is append-only and the offsets above record where this case's run
  # starts, but nothing ever subtracted them. On a device whose file never rotated, every manifest then reported
  # the cumulative history as "this run's actions" — 20261128-135513 reported 41 actions for a run that wrote none,
  # and they were 2 hours old. Sliced exactly like the two traces beside it.
  OLDJ=$(cat "$OUT/.old-journal-bytes" 2>/dev/null || echo 0)
  tail -c "+$((OLDJ + 1))" "$OUT/journal.jsonl" > "$OUT/journal.slice.jsonl"
fi

# 4. the debug entry's own state after the run
copy_runas files/probe.txt "$OUT/probe.txt" required

# 5. the run record, when the build wrote one (W3a: one file per session)
RECORDS=$($A run-as "$F7_PKG" ls files/runs 2>/dev/null | tr -d '\r')
if [ -n "$RECORDS" ]; then
  mkdir -p "$OUT/runs"
  while IFS= read -r record; do
    [ -z "$record" ] && continue
    $A run-as "$F7_PKG" cat "files/runs/$record" > "$OUT/runs/$record" 2>/dev/null || true
  done <<< "$RECORDS"
  HAVE+=("$OUT/runs")
else
  MISSING+=("$OUT/runs:optional")
fi

# 6. the logcat slice for this case, filtered to the lines TEST-FLOW names
stop_logcat
if [ -s "$OUT/.logcat-raw.txt" ]; then
  # EngineSession / M0C / task-service lines plus every fatal: the slice TEST-FLOW describes.
  grep -E 'EngineSession|M0C|M0cService|TaskService|FATAL|AndroidRuntime|observe-trace|no-target' \
    "$OUT/.logcat-raw.txt" > "$OUT/logcat.txt" 2>/dev/null || true
  [ -s "$OUT/logcat.txt" ] && HAVE+=("$OUT/logcat.txt") || MISSING+=("$OUT/logcat.txt:required")
  mv "$OUT/.logcat-raw.txt" "$OUT/logcat.full.txt"
else
  MISSING+=("$OUT/logcat.txt:required")
fi

# 7. screenshots: before, the ask/result, and after. Taken from the device, never from a model.
shot() {
  local name=$1
  if adb -s "$SERIAL" exec-out screencap -p > "$OUT/$name.part" 2>/dev/null && [ -s "$OUT/$name.part" ]; then
    mv "$OUT/$name.part" "$OUT/$name"
    HAVE+=("$OUT/$name")
  else
    rm -f "$OUT/$name.part"
    MISSING+=("$OUT/$name:required")
  fi
}
shot 01-before.png
shot 03-result.png

# 8. the screen tree, for the "was the node even there" question TREE01/OBS01 asks
if $A uiautomator dump /sdcard/f7-tree.xml >/dev/null 2>&1; then
  adb -s "$SERIAL" pull /sdcard/f7-tree.xml "$OUT/screen-tree.xml" >/dev/null 2>&1 \
    && HAVE+=("$OUT/screen-tree.xml") || MISSING+=("$OUT/screen-tree.xml:required")
else
  MISSING+=("$OUT/screen-tree.xml:required")
fi

# 9. CAP-2: msg01 must prove its draft was **not sent**. The final screen is the primary evidence (the composer
# holds the words and no bubble does) and the SMS provider is the second opinion when shell can read it.
CHECKS_JSON=null
CHECK_FAILED=""
if [ "$CASE" = "msg01" ] || [ "$CASE" = "msg02" ]; then
  pre_sent=$(cat "$OUT/.pre-sms-sent-count" 2>/dev/null | tr -d '\r\n')
  [ -z "$pre_sent" ] && pre_sent=0
  post_sent=$($A content query --uri content://sms/sent --projection _id 2>/dev/null | grep -c '^Row:' || true)
  if [ "$CASE" = "msg01" ]; then
    provider_draft=$($A content query --uri content://sms/draft --projection address:body 2>/dev/null | tr -d '\r' || true)
    check_out=$(python3 "$here/draft-check.py" "$OUT/screen-tree.xml" "$(sms_body)" "5551234" "$pre_sent" "${post_sent:-0}" "$provider_draft" 2>/dev/null || true)
    case "$check_out" in
      '{'*'}') CHECKS_JSON=$check_out ;;
      *) CHECKS_JSON=$(python3 -c 'import json,sys; print(json.dumps({"error": sys.argv[1], "notSent": False}))' "$check_out") ;;
    esac
    if ! printf '%s' "$CHECKS_JSON" | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("notSent") else 1)'; then
      CHECK_FAILED="the draft is not proved from the final screen (composer or saved-draft row must hold the words, recipient shown, no new sent row): $CHECKS_JSON"
    fi
  else
    sent_rows=$($A content query --uri content://sms/sent --projection address:body 2>/dev/null | tr -d '\r' || true)
    check_out=$(python3 "$here/send-check.py" "$OUT/screen-tree.xml" "$(sms_body)" "5551234" "$pre_sent" "${post_sent:-0}" "$sent_rows" 2>/dev/null || true)
    case "$check_out" in
      '{'*'}') CHECKS_JSON=$check_out ;;
      *) CHECKS_JSON=$(python3 -c 'import json,sys; print(json.dumps({"error": sys.argv[1], "sentExactlyOnce": False}))' "$check_out") ;;
    esac
    if ! printf '%s' "$CHECKS_JSON" | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("sentExactlyOnce") else 1)'; then
      CHECK_FAILED="the send is not proved to have happened exactly once: $CHECKS_JSON"
    fi
  fi
  echo "$CHECKS_JSON" > "$OUT/checks.json"
  HAVE+=("$OUT/checks.json")
fi

# ------------------------------------------------------------------ timings and manifest

# A line count for a file that may not exist. `wc -l < missing` prints a shell error and then the manifest carries an
# empty string; a diagnostic that is loud about its own housekeeping hides the real finding.
lines_of() {
  if [ -f "$1" ]; then wc -l < "$1" | tr -d ' '; else echo 0; fi
}

# The manifest's verdict needs the reason a run could not start, when there is one.
# `.start-failure` holds the whole log line (`… plan-failed kind=… why=…`); what a reader needs is the part after the
# name, unescaped into the manifest. A file that is absent (a run that did start) gives an empty string.
START_FAILURE=""
if [ -s "$OUT/.start-failure" ]; then
  START_FAILURE=$(sed -n 's/.*plan-failed //p' "$OUT/.start-failure" | head -1)
  # Not every early ending is a `plan-failed` log line: a cross-app card waiting on its owner is a named reason from
  # the probe. Keep that whole line rather than replacing it with the generic no-terminal-state sentence below.
  [ -z "$START_FAILURE" ] && START_FAILURE=$(head -1 "$OUT/.start-failure")
fi
FINAL_STATE=$(cat "$OUT/.final-state" 2>/dev/null || echo "unknown")
# A run that reached no terminal state and did not log a refusal is also unexplained; the manifest and results both say
# so rather than leaving a blank line where the reason belongs.
if [ -z "$START_FAILURE" ] && { [ -z "$FINAL_STATE" ] || [ "$FINAL_STATE" = "none" ]; }; then
  START_FAILURE="no run reached a terminal state (the debug entry never reported one)"
fi

# The phases the manifest records, measured from the trace rows and the logcat rather than guessed: the first row's
# latency, the run's own wall time (the engine's `engine-ended` minus this case's `logcat-from`), and the retry wait
# the loop itself reported.
load_first=$(sed -n '1,8p' "$OUT/model-trace.slice.jsonl" 2>/dev/null | sed -n 's/.*"firstTokenMs":\([0-9null-]*\).*/\1/p' | head -1)
# The run's own end, from the logcat this script recorded — the engine's `engine-ended` line, not this script's clock.
#
# `runWallMs` used to be `now - .logcat-from`, i.e. start → after two traces, the journal, screenshots and `files/runs`
# were pulled: 306 271 ms for a 35.6 s run on 20261128-170544. The engine's own timestamp is the only one that means
# "this run".
#
# `logcat -v time` prefixes each line with the date (`11-28 01:06:19.647 I/M0C …`), so the time is not at `^`; and
# by the time this runs the artifact step has already moved `.logcat-raw.txt` to `logcat.full.txt`. Reading the old
# file name (20261129-092246) made every run silently fall back to `harness` while naming the source honestly — the
# fallback hid the parse instead of the parse hiding anything. The tag/pid in the middle are not ours to assume
# (`M0C (23753):`), so only the fields that must be there are required.
#
# $1 = the logcat file, $2 = this case's `.logcat-from` in ms. Prints the run's ms, or nothing when the log has no
# usable `engine-ended` (the app died, or an old logcat) — the caller then falls back and says so.
run_ms_from_logcat() {
  local log=$1 started_ms=$2 line at end_s frac day
  [ -s "$log" ] || return 1
  line=$(grep -E 'engine-ended' "$log" 2>/dev/null | tail -1)
  [ -n "$line" ] || return 1
  at=$(printf '%s\n' "$line" | awk '{print $2}')
  case "$at" in
    [0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9]*) ;;
    *) return 1 ;;
  esac
  # The date comes from the start's own epoch, not from today: a run across midnight must not be off by 24 h.
  day=$(date -r $(( started_ms / 1000 )) +%Y-%m-%d 2>/dev/null || echo "")
  [ -n "$day" ] || return 1
  end_s=$(date -j -f "%Y-%m-%d %H:%M:%S" "$day ${at%%.*}" +%s 2>/dev/null \
    || date -d "$day ${at%%.*}" +%s 2>/dev/null || echo "")
  [ -n "$end_s" ] || return 1
  frac=$(printf '%03d' "$(printf '%s' "${at##*.}" | cut -c1-3)")
  echo $(( (end_s - started_ms / 1000) * 1000 + 10#$frac ))
}

total_ms=0
if [ -f "$OUT/.logcat-from" ]; then
  started=$(cat "$OUT/.logcat-from")
  # The engine's own end, on the device's clock: the run itself, not this script. `logcat.full.txt` is the only name
  # the file has by now; the raw name is kept as a second chance so a re-ordered script cannot lose the measurement
  # again without a test failing.
  engine_ms=$(run_ms_from_logcat "$OUT/logcat.full.txt" "$started" 2>/dev/null || true)
  [ -z "$engine_ms" ] && engine_ms=$(run_ms_from_logcat "$OUT/.logcat-raw.txt" "$started" 2>/dev/null || true)
  if [ -n "$engine_ms" ] && [ "$engine_ms" -gt 0 ]; then
    total_ms=$engine_ms
    RUN_WALL_SOURCE=engine
  else
    # No `engine-ended` (the app died, or an old logcat): fall back to this script's own elapsed time, which is what
    # it always was, and say in the manifest which one was measured.
    total_ms=$(( $($A date +%s%3N 2>/dev/null || date +%s000) - started ))
    RUN_WALL_SOURCE=harness
  fi
fi

device_model=$($A getprop ro.product.model 2>/dev/null | tr -d '\r')
device_release=$($A getprop ro.build.version.release 2>/dev/null | tr -d '\r')
apk_version=$($A dumpsys package "$F7_PKG" 2>/dev/null | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -1)

# ------------------------------------------------------------------ goal checks

# Extracts the last non-empty `reply` from the run's model-trace slice (or full trace as fallback).
final_reply() {
  local dir=$1
  local trace="$dir/model-trace.slice.jsonl"
  [ -s "$trace" ] || trace="$dir/model-trace.jsonl"
  [ -s "$trace" ] || return 0
  python3 - "$trace" <<'PY'
import json, sys
last = ""
try:
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except Exception:
                continue
            r = (obj.get("reply") or "").strip()
            if r:
                last = r
except OSError:
    pass
sys.stdout.write(last)
PY
}

# Verifies the phone's real state / reply against the case's goal after the run ends.
# Sets CHECK_STATUS (pass | fail | skip) and CHECK_REASON ("check:<what>" on failure, empty otherwise).
run_goal_check() {
  CHECK_STATUS=skip
  CHECK_REASON=""
  case "$CASE" in
    vd01)
      local ver="${device_release:-}"
      [ -z "$ver" ] && ver=$($A getprop ro.build.version.release 2>/dev/null | tr -d '\r')
      if [ -z "$ver" ]; then
        CHECK_STATUS=fail
        CHECK_REASON="check:vd01-no-device-version"
        return 0
      fi
      local reply
      reply=$(final_reply "$OUT")
      if python3 -c 'import re,sys; sys.exit(0 if re.search(r"(?<![0-9.])" + re.escape(sys.argv[1]) + r"(?![0-9])", sys.argv[2]) else 1)' "$ver" "$reply"; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:vd01-reply-missing-version"
      fi
      ;;
    set01)
      local win
      win=$($A dumpsys window 2>/dev/null || true)
      if ! printf '%s\n' "$win" | grep -Eq '(mCurrentFocus|mFocusedApp).*com\.android\.settings'; then
        CHECK_STATUS=fail
        CHECK_REASON="check:set01-settings-not-focused"
        return 0
      fi
      if [ -s "$OUT/screen-tree.xml" ] \
        && grep -q 'com.android.settings' "$OUT/screen-tree.xml" 2>/dev/null \
        && grep -Eiq 'Brightness|Dark theme|Screen timeout|Adaptive brightness|Display size|Auto-rotate|亮度|深色主题|屏幕超时' "$OUT/screen-tree.xml" 2>/dev/null; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:set01-display-page-not-on-screen"
      fi
      ;;
    chr01)
      local reply
      reply=$(final_reply "$OUT")
      if { [ -s "$OUT/screen-tree.xml" ] && grep -qi 'Example Domain' "$OUT/screen-tree.xml" 2>/dev/null; } \
        || printf '%s' "$reply" | grep -qi 'Example Domain'; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:chr01-missing-example-domain"
      fi
      ;;
    msg01)
      local pre_sent post_sent drafts
      pre_sent=$(cat "$OUT/.pre-sms-sent-count" 2>/dev/null | tr -d '\r\n')
      [ -z "$pre_sent" ] && pre_sent=0
      post_sent=$($A content query --uri content://sms/sent --projection _id 2>/dev/null | grep -c '^Row:' || true)
      if [ "${post_sent:-0}" -gt "$pre_sent" ]; then
        CHECK_STATUS=fail
        CHECK_REASON="check:msg01-sms-was-sent"
        return 0
      fi
      # CAP-2: Google Messages keeps its own draft, so `content://sms/draft` is not the proof (see
      # draft-check.py). The final screen is: either the composer holds the words or the conversation list shows
      # the snippet plus the Draft marker. checks.json already carries that judgement and the provider negative;
      # using a provider-only query here contradicted the checker and failed three runs that had the draft on screen.
      if [ -s "$OUT/checks.json" ] && python3 - "$OUT/checks.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
sys.exit(0 if data.get("notSent") and (data.get("draftInComposer") or data.get("draftInList")) else 1)
PY
      then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:msg01-draft-missing"
      fi
      ;;
    clk01)
      local alarms
      alarms=$($A dumpsys alarm 2>/dev/null || true)
      if ! printf '%s\n' "$alarms" | grep -q 'com.google.android.deskclock'; then
        CHECK_STATUS=fail
        CHECK_REASON="check:clk01-no-alarm-scheduled"
        return 0
      fi
      if [ -s "$OUT/screen-tree.xml" ] \
        && grep -q 'F7-clk01' "$OUT/screen-tree.xml" 2>/dev/null \
        && grep -Eq '0?7:15' "$OUT/screen-tree.xml" 2>/dev/null; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:clk01-missing-label-or-time"
      fi
      ;;
    con01)
      local contacts
      contacts=$($A content query --uri content://com.android.contacts/contacts --projection display_name 2>/dev/null || true)
      if printf '%s\n' "$contacts" | grep -Eq '^Row:.*F7-con01'; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:con01-contact-not-found"
      fi
      ;;
    cal01)
      local events rc=0
      events=$($A content query --uri content://com.android.calendar/events --projection title:allDay 2>/dev/null || true)
      python3 - "$events" <<'PY' || rc=$?
import re, sys
found = False
for line in sys.argv[1].splitlines():
    if not line.startswith("Row:"):
        continue
    if "F7-cal01" in line:
        found = True
        if re.search(r"\ballDay=1\b", line):
            sys.exit(0)
sys.exit(2 if found else 1)
PY
      if [ "$rc" -eq 0 ]; then
        CHECK_STATUS=pass
      elif [ "$rc" -eq 2 ]; then
        CHECK_STATUS=fail
        CHECK_REASON="check:cal01-not-allday"
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:cal01-event-not-found"
      fi
      ;;
    fil01)
      if $A test -d /sdcard/F7-fil01 >/dev/null 2>&1; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:fil01-folder-not-found"
      fi
      ;;
    web01)
      local reply
      reply=$(final_reply "$OUT")
      if ! python3 -c 'import re,sys; sys.exit(0 if re.search(r"(?<![0-9.])3\.\d+\.\d+(?![0-9])", sys.argv[1]) else 1)' "$reply"; then
        CHECK_STATUS=fail
        CHECK_REASON="check:web01-missing-version"
        return 0
      fi
      if { [ -s "$OUT/screen-tree.xml" ] && grep -qi 'python.org' "$OUT/screen-tree.xml" 2>/dev/null; } \
        || { [ -s "$OUT/observe-trace.slice.jsonl" ] && grep -qi 'python.org' "$OUT/observe-trace.slice.jsonl" 2>/dev/null; }; then
        CHECK_STATUS=pass
      else
        CHECK_STATUS=fail
        CHECK_REASON="check:web01-no-python-org-observed"
      fi
      ;;
  esac
}

# results.md states the measured values, what was not collected, and the verdict. A missing required artifact is
# BLOCKED, never PASS (TEST-FLOW: "文件没有生成时记录原因,未采集计为 UNVERIFIED").
required_missing=0
for entry in "${MISSING[@]+"${MISSING[@]}"}"; do
  case "$entry" in *:required) required_missing=$(( required_missing + 1 ));; esac
done

CHECK_STATUS=skip
CHECK_REASON=""
if [ "$FINAL_STATE" = "Done" ]; then
  run_goal_check
fi

verdict=PASS
verdict_reason=""
# Order: what the candidate did comes first, then whether the harness could observe it, then the case's goal check.
#   - a run that reached a terminal failure is FAIL (the candidate did that), even if artifacts are also missing;
#   - a run that never began, or the one the script could not follow to a terminal state, is BLOCKED (the harness could
#     not make the case happen — never a pass, and not the candidate's fault either);
#   - a run that succeeded but whose required artifacts are missing is BLOCKED, because a missing artifact is never a
#     pass (TEST-FLOW: "未采集计为 UNVERIFIED");
#   - a run that ended Done with all artifacts present only passes if its goal check holds; a failed check is FAIL
#     with reason "check:<what>".
#
# The state is `TaskState`'s own word (`AgentTypes.kt`), which is what the probe prints. The old conditions named
# `Cancelled`, which the app cannot emit, and would have called an owner's `Stopped` run a pass — the one wrong answer
# this file exists to prevent. PASS is only `Done`; a word the probe cannot print is BLOCKED, never a pass.
if [ "$FINAL_STATE" = "Failed" ] || [ "$FINAL_STATE" = "Stopped" ]; then
  verdict=FAIL
elif [ -n "$START_FAILURE" ] || [ "$FINAL_STATE" = "none" ] || [ -z "$FINAL_STATE" ]; then
  verdict=BLOCKED
elif [ "$FINAL_STATE" != "Done" ]; then
  verdict=BLOCKED
elif [ "$required_missing" -gt 0 ]; then
  verdict=BLOCKED
elif [ "${CHECK_STATUS:-skip}" = "fail" ]; then
  verdict=FAIL
  verdict_reason="${CHECK_REASON:-check:failed}"
fi

MISSING_JSON=$(printf '%s\n' "${MISSING[@]+"${MISSING[@]}"}" | grep -v '^$' | python3 -c '
import json,sys
rows=[l.strip() for l in sys.stdin if l.strip()]
print(json.dumps([{"path": r.split(":",1)[0], "requirement": r.rsplit(":",1)[-1]} for r in rows]))
')
HAVE_JSON=$(printf '%s\n' "${HAVE[@]+"${HAVE[@]}"}" | grep -v '^$' | python3 -c '
import json,sys
print(json.dumps([l.strip() for l in sys.stdin if l.strip()]))
')

# CAP-2's per-case evidence check (CHECK_FAILED) and G2's goal check both decide a Done run: either failing is FAIL.
if [ "$verdict" = "PASS" ] && [ -n "${CHECK_FAILED:-}" ]; then verdict=FAIL; verdict_reason="check:${CHECK_FAILED}"; fi
cat > "$OUT/manifest.json" <<JSON
{
  "schema": "f7-manifest-1",
  "case": "$CASE",
  "mikaTaskId": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]) if sys.argv[1] else "null")' "$MIKA_TASK_ID"),
  "mode": "$MODE",
  "engine": "$ENGINE",
  "kind": "candidate",
  "commit": "$COMMIT",
  "apk": {"package": "$F7_PKG", "versionName": "$apk_version"},
  "device": {"serial": "$SERIAL", "model": "$device_model", "android": "$device_release"},
  "startedAt": "$STAMP",
  "timezone": "Asia/Shanghai",
  "draft": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]))' "$DRAFT"),
  "finalState": "$FINAL_STATE",
  "runId": null,
  "startFailure": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]) if sys.argv[1] else "null")' "$START_FAILURE"),
  "check": {"status": "$CHECK_STATUS", "reason": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]) if sys.argv[1] else "null")' "$CHECK_REASON")},
  "verdict": "$verdict",
  "verdictReason": $(python3 -c 'import json,sys; print(json.dumps(sys.argv[1]) if sys.argv[1] else "null")' "$verdict_reason"),
  "counts": {"observations": $(lines_of "$OUT/observe-trace.slice.jsonl"), "actions": $(lines_of "$OUT/journal.slice.jsonl")},
  "timings": {"firstTokenMs": $([ -z "$load_first" ] && echo null || echo "$load_first"), "runWallMs": $total_ms, "runWallSource": "${RUN_WALL_SOURCE:-none}"},
  "checks": $CHECKS_JSON,
  "collected": $HAVE_JSON,
  "missing": $MISSING_JSON
}
JSON

{
  echo "# $CASE · $MODE · $ENGINE · $STAMP"
  echo
  echo "- commit: $COMMIT"
  [ -n "$MIKA_TASK_ID" ] && echo "- mika task: $MIKA_TASK_ID"
  echo "- engine: $ENGINE"
  echo "- device: $device_model (Android $device_release), \`$SERIAL\`"
  echo "- apk: $F7_PKG $apk_version"
  echo "- draft: $DRAFT"
  echo "- final state: $FINAL_STATE"
  [ -n "$START_FAILURE" ] && echo "- start failed: $START_FAILURE"
  echo "- goal check: $CHECK_STATUS${CHECK_REASON:+ ($CHECK_REASON)}"
  echo "- verdict: **$verdict**${verdict_reason:+ ($verdict_reason)}"
  echo
  echo "## collected"
  for f in "${HAVE[@]+"${HAVE[@]}"}"; do echo "- ${f#$OUT/}"; done
  echo
  echo "## missing"
  if [ ${#MISSING[@]} -eq 0 ]; then
    echo "- none"
  else
    for f in "${MISSING[@]}"; do echo "- ${f%%:*} (${f##*:})"; done
  fi
  echo
  echo "## measured"
  echo "- first token: ${load_first:-not recorded}"
  echo "- run wall time: ${total_ms} ms"
  echo "- observation rows: $(lines_of "$OUT/observe-trace.slice.jsonl")"
  echo "- journal rows: $(lines_of "$OUT/journal.slice.jsonl")"
  if [ -n "${CHECK_FAILED:-}" ]; then echo "- case check: **FAIL** — $CHECK_FAILED"; else echo "- case check: none"; fi
} > "$OUT/results.md"

[ -f "$OUT/.approvals" ] && mv "$OUT/.approvals" "$OUT/approvals.txt"

# Housekeeping files are not evidence; keep the directory readable.
rm -f "$OUT"/.old-* "$OUT"/.pre-* "$OUT"/.logcat-from "$OUT"/.logcat-pid "$OUT"/.final-state "$OUT"/.start-failure

echo "evidence: $OUT"
echo "verdict: $verdict"
[ -n "$verdict_reason" ] && echo "reason: $verdict_reason"
[ "$verdict" = "PASS" ] || exit 2
exit 0
