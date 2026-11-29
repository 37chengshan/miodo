#!/usr/bin/env bash
# vivo-run.test.sh — the lossless device runner's decisions, without a phone.
#
# The expensive bugs are the silent PASS (a Done run with no checker) and the destructive runner (a pm clear or a
# force-stop hidden in the "real device" path). Both are asserted here against a fake adb that only answers the reads
# the runner is allowed to make and records every call; the fixtures stand in for the app's export, the debug traces
# and the logcat.
#
# Usage: loop/f7/vivo-run.test.sh
set -uo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
runner="$here/vivo-run.sh"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
failures=0
passes=0

check() {
  local name=$1 expected=$2 actual=$3
  if [ "$expected" = "$actual" ]; then
    passes=$((passes + 1)); echo "ok   $name"
  else
    failures=$((failures + 1)); echo "FAIL $name: expected «$expected», got «$actual»"
  fi
}

# --- the fake adb: reads only, and every call is logged ---------------------------------------------------------
mkdir -p "$tmp/bin"
fake="$tmp/bin/adb"
cat > "$fake" <<'ADB'
#!/usr/bin/env bash
echo "$*" >> "${TEST_ADB_LOG:?}"
args="$*"
case "$args" in
  *" get-state") echo device ;;
  *" shell getprop ro.build.version.sdk") echo 37 ;;
  *" shell getprop ro.product.model") echo V2405A ;;
  *" shell getprop ro.product.manufacturer") echo vivo ;;
  *" shell getprop ro.build.display.id") echo V2405A-2026 ;;
  *" shell getprop persist.sys.timezone") echo Asia/Shanghai ;;
  *" shell pm path "*) echo "package:/data/app/dev.pocketagent.appui.proto/base.apk" ;;
  *" shell sha256sum "*) echo "f1f2f3f4f5f6f7f8f9  /data/app/dev.pocketagent.appui.proto/base.apk" ;;
  *" shell dumpsys package "*) printf 'versionName=0.0.1-t10\nversionCode=10 minSdk=34 targetSdk=37\nsignatures=deadbeef\n' ;;
  *" shell run-as "*) [ "${TEST_DEBUGGABLE:-0}" = "1" ] && exit 0 || exit 1 ;;
  *" shell ls "*) [ -n "${TEST_EXPORT_NAME:-}" ] && echo "$TEST_EXPORT_NAME" ;;
  *" pull "*)
    read -r remote local <<< "${args#* pull }"
    [ -n "${TEST_EXPORT_FIXTURE:-}" ] && cp "$TEST_EXPORT_FIXTURE" "$local" && exit 0 || exit 1 ;;
  *" exec-out run-as "*"files/model-trace.jsonl") cat "${TEST_TRACE_FIXTURE:-/dev/null}" ;;
  *" exec-out run-as "*"files/observe-trace.jsonl") cat "${TEST_OBS_FIXTURE:-/dev/null}" ;;
  *" exec-out run-as "*"files/journal.jsonl") cat "${TEST_JOURNAL_FIXTURE:-/dev/null}" ;;
  *" logcat "*)
    printf '11-28 12:00:00.000 I/M0C     ( 100): plan-ok ms=100\n'
    printf '11-28 12:00:01.000 I/EngineSession( 100): engine-ended task=m1-x\n' ;;
  *) exit 0 ;;
esac
ADB
chmod +x "$fake"

export ADB="$fake"
export TEST_ADB_LOG="$tmp/adb.log"
: > "$TEST_ADB_LOG"

# --- fixtures --------------------------------------------------------------------------------------------------
cat > "$tmp/export-done.json" <<'JSON'
{"schema":"miodo.run-summary/1","exportedAtUtc":"2026-11-29T14:00:00Z",
 "app":{"package":"dev.pocketagent.appui.proto","versionName":"0.0.1-t10","versionCode":10,"device":"V2405A","manufacturer":"vivo","api":37},
 "run":{"runId":"m1-vivotest","engine":"mika","startedAtUtc":"2026-11-29T13:59:00Z","endedAtUtc":"2026-11-29T14:00:00Z","wallMs":60000,"firstTokenMs":2500,"finalState":"Done","endReason":null,"startFailure":null,"turns":[],"actions":[],"approvals":[],"usage":{"inputTokens":100,"outputTokens":20,"cachedInputTokens":0,"reasoningTokens":0,"calls":1,"callsWithoutUsage":0},"errors":[],"evidence":{"modelTrace":false,"observeTrace":false,"journal":false,"export":true,"screenFrames":0}}}
JSON
cat > "$tmp/export-startfail.json" <<'JSON'
{"schema":"miodo.run-summary/1","exportedAtUtc":"2026-11-29T14:00:00Z",
 "app":{"package":"dev.pocketagent.appui.proto","versionName":"0.0.1-t10","versionCode":10,"device":"V2405A","manufacturer":"vivo","api":37},
 "run":{"runId":"m1-startfail","engine":"mika","startedAtUtc":"2026-11-29T13:59:00Z","endedAtUtc":"2026-11-29T14:00:00Z","wallMs":20000,"firstTokenMs":null,"finalState":"Failed","endReason":"aborted","startFailure":"engine not responding after 15006 ms","turns":[],"actions":[],"approvals":[],"usage":null,"errors":[],"evidence":{"modelTrace":false,"observeTrace":false,"journal":false,"export":true,"screenFrames":0}}}
JSON
printf '{"runId":"x","phase":"planner","turn":1}\n' > "$tmp/trace.jsonl"
printf '{"stage":"dispatched"}\n' > "$tmp/observe.jsonl"
printf '{"stage":"completed"}\n' > "$tmp/journal.jsonl"

cat > "$tmp/checker-pass.sh" <<'SH'
#!/usr/bin/env bash
python3 -c 'import json,sys; sys.exit(0 if json.load(open(sys.argv[1]))["run"]["finalState"] == "Done" else 1)' "$1"
SH
cat > "$tmp/checker-fail.sh" <<'SH'
#!/bin/bash
exit 1
SH
chmod +x "$tmp/checker-pass.sh" "$tmp/checker-fail.sh"

# --- run one case -----------------------------------------------------------------------------------------------
run_case() { # name expected_exit [env assignment(s)] -- runner args...
  local name=$1 expected=$2
  shift 2
  local out="$tmp/$name"
  mkdir -p "$out"
  ( set +e
    "$runner" fake-vivo --case msg01 --attempt 1 --out "$out" "$@" > "$out/run.log" 2>&1
    echo $? > "$out/exit"
  )
  check "$name exit" "$expected" "$(cat "$out/exit")"
  RUN_OUT="$out"
}

summary_field() { python3 -c 'import json,sys
d=json.load(open(sys.argv[1])); path=sys.argv[2].split("/"); v=d
for k in path: v=v[k]
print("true" if v is True else "false" if v is False else v)' "$RUN_OUT/summary.json" "$1"; }

reset_env() {
  export TEST_DEBUGGABLE=0 TEST_EXPORT_NAME="" TEST_EXPORT_FIXTURE="" TEST_TRACE_FIXTURE="" TEST_OBS_FIXTURE="" TEST_JOURNAL_FIXTURE=""
}

# 1. release + Done + checker 0 -> PASS
reset_env
export TEST_EXPORT_NAME="summary-m1-vivotest-20261129140000.json" TEST_EXPORT_FIXTURE="$tmp/export-done.json"
run_case pass 0 --release --checker "$tmp/checker-pass.sh"
check "pass verdict" PASS "$(summary_field verdict/state)"
check "pass manifest mode" release "$(summary_field manifest/mode)"
check "pass manifest case" msg01 "$(summary_field manifest/case)"
check "pass manifest attempt" 1 "$(summary_field manifest/attempt)"
check "pass manifest apk sha" f1f2f3f4f5f6f7f8f9 "$(summary_field manifest/apkSha256)"
check "pass manifest device" V2405A "$(summary_field manifest/device)"
check "pass manifest api" 37 "$(summary_field manifest/api)"
check "pass manifest utc is iso" 1 "$(summary_field manifest/utc | grep -c '^20')"
check "release evidence marks the traces missing" false "$(summary_field run/evidence/modelTrace)"

# 2. release + checker 1 -> FAIL
run_case fail 2 --release --checker "$tmp/checker-fail.sh"
check "fail verdict" FAIL "$(summary_field verdict/state)"

# 3. release + no checker -> UNVERIFIED, never PASS
run_case no-checker 4 --release
check "no checker verdict" UNVERIFIED "$(summary_field verdict/state)"

# 4. a start failure -> BLOCKED even with a passing checker
reset_env
export TEST_EXPORT_NAME="summary-m1-startfail-20261129140000.json" TEST_EXPORT_FIXTURE="$tmp/export-startfail.json"
run_case blocked 3 --release --checker "$tmp/checker-pass.sh"
check "start failure verdict" BLOCKED "$(summary_field verdict/state)"

# 5. no export within the wait -> UNVERIFIED (nothing is invented)
reset_env
run_case missing 4 --release --checker "$tmp/checker-pass.sh" --wait 1000
check "missing export verdict" UNVERIFIED "$(summary_field verdict/state)"

# 6. debug pulls the private traces and records them as collected
reset_env
export TEST_DEBUGGABLE=1 TEST_EXPORT_NAME="summary-m1-vivotest-20261129140000.json" TEST_EXPORT_FIXTURE="$tmp/export-done.json"
export TEST_TRACE_FIXTURE="$tmp/trace.jsonl" TEST_OBS_FIXTURE="$tmp/observe.jsonl" TEST_JOURNAL_FIXTURE="$tmp/journal.jsonl"
run_case debug 0 --debug --checker "$tmp/checker-pass.sh"
check "debug verdict" PASS "$(summary_field verdict/state)"
check "debug manifest mode" debug "$(summary_field manifest/mode)"
check "debug trace collected" true "$(summary_field run/evidence/modelTrace)"
check "debug journal collected" true "$(summary_field run/evidence/journal)"

# 7. the runner never mutates the device
destructive=$(grep -E "pm clear|force-stop|settings put|install|uninstall| am start" "$TEST_ADB_LOG" || true)
check "no destructive or app-starting adb call" "" "$destructive"

echo
echo "$passes passed, $failures failed"
if [ "$failures" -gt 0 ]; then exit 1; else exit 0; fi
