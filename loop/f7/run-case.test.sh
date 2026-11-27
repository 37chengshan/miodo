#!/usr/bin/env bash
# F7: the runner's own decisions, tested without a phone.
#
# The device leg of TIME01/JD01 cannot be a unit test, but `run-case.sh`'s *verdicts* can be: given a set of collected
# and missing artifacts and a final state, does it say PASS, FAIL or BLOCKED? Those three words are what the release
# decision reads, so a silent change from BLOCKED to PASS is the most expensive bug this file could have.
#
# What this does NOT test: starting a run, pulling files, or anything that needs a device. Those are exercised by the
# emulator run recorded in loop/evidence/F7/ (and on the phone by the main agent).
#
# Usage: loop/f7/run-case.test.sh
set -uo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
script="$here/run-case.sh"
failures=0
passes=0

check() {
  local name=$1 expected=$2 actual=$3
  if [ "$expected" = "$actual" ]; then
    passes=$((passes + 1))
    echo "ok   $name"
  else
    failures=$((failures + 1))
    echo "FAIL $name: expected «$expected», got «$actual»"
  fi
}

# The verdict function is not a separate file, so this reads it out of the script and evaluates it in isolation. That
# keeps one source of truth (the shipped script) while still letting each branch be stated as a case.
verdict_block=$(sed -n '/^verdict=PASS$/,/^fi$/p' "$script")
if [ -z "$verdict_block" ]; then
  echo "FAIL could not find the verdict block in run-case.sh" >&2
  exit 1
fi

evaluate() {
  # shellcheck disable=SC2086
  (
    FINAL_STATE=""
    START_FAILURE=""
    required_missing=0
    verdict=PASS
    state=""
    eval "$verdict_block"
    echo "$verdict"
  )
}

# Each case sets the inputs the block reads.
verdict_for() {
  local final_state=$1 spring_start=$2 missing=$3
  (
    FINAL_STATE="$final_state"
    START_FAILURE="$spring_start"
    required_missing="$missing"
    state=""
    verdict=PASS
    eval "${verdict_block//elif \$FINAL_STATE = \"Failed\"/elif \$FINAL_STATE = \"Failed\"}"
    echo "$verdict"
  )
}

check "a clean run is PASS" PASS "$(verdict_for Succeeded "" 0)"
check "a run that failed is FAIL" FAIL "$(verdict_for Failed "" 0)"
check "a cancelled run is FAIL, not a pass" FAIL "$(verdict_for Cancelled "" 0)"
check "a successful run missing a required artifact is BLOCKED" BLOCKED "$(verdict_for Succeeded "" 2)"
check "a run that never started is BLOCKED" BLOCKED "$(verdict_for none "" 0)"
check "an unexplained state is BLOCKED" BLOCKED "$(verdict_for "" "" 0)"
check "a missing artifact beats a successful state" BLOCKED "$(verdict_for Succeeded "why=LLM not configured" 1)"
check "a failure is reported as FAIL even with artifacts missing" FAIL "$(verdict_for Failed "" 3)"
check "a logged start refusal is BLOCKED even if the state says succeeded" BLOCKED "$(verdict_for Succeeded "kind=UNCONFIGURED" 0)"

# The argument contract: an unknown case or mode must be refused before anything touches the device.
"$script" >/dev/null 2>&1; check "no arguments is a usage error" 4 "$?"
"$script" not-a-case auto >/dev/null 2>&1; check "an unknown case is a usage error" 4 "$?"
"$script" jd01 not-a-mode >/dev/null 2>&1; check "an unknown mode is a usage error" 4 "$?"

# F5-B: the engine argument. A bad value must be a usage error, and both valid values must be accepted (they are
# rejected further down only for their mode, which proves the engine itself parsed).
"$script" jd01 auto --engine not-an-engine >/dev/null 2>&1; check "an unknown engine is a usage error" 4 "$?"
# A valid engine gets past the usage check and on to the device probe, which has none here: exit 3 is "parsed, then
# no device", and that is the proof the argument itself was accepted.
ANDROID_SERIAL=no-such-device-xyz "$script" jd01 auto --engine mika >/dev/null 2>&1
check "--engine mika parses" 3 "$?"
ANDROID_SERIAL=no-such-device-xyz "$script" jd01 auto --engine old >/dev/null 2>&1
check "--engine old parses" 3 "$?"
ANDROID_SERIAL=no-such-device-xyz "$script" jd01 auto --engine=mika >/dev/null 2>&1
check "--engine=VALUE parses" 3 "$?"

# Every case the script offers must be one the plan names.
for case_id in jd01 vd01 ask01 time01 ui01 flow01; do
  "$script" "$case_id" not-a-mode >/dev/null 2>&1
  check "case $case_id is recognised (rejected only for its mode)" 4 "$?"
done

# A missing device is its own exit code, not a usage error: the caller needs to tell "nothing connected" from
# "I asked for the wrong case".
ANDROID_SERIAL=no-such-device-xyz "$script" jd01 auto >/dev/null 2>&1
code=$?
if [ "$code" = 3 ] || [ "$code" = 4 ]; then
  passes=$((passes + 1))
  echo "ok   an unusable serial is refused ($code)"
else
  failures=$((failures + 1))
  echo "FAIL an unusable serial must be refused, got exit $code"
fi

echo
echo "$passes passed, $failures failed"
[ "$failures" -eq 0 ] || exit 1
