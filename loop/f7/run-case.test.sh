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

# The probe writes `TaskState`'s own names (`AgentTypes.kt`: Running, NeedsYou, YourTurn, Done, Failed, Stopped).
# The earlier cases here said `Succeeded`/`Cancelled`, which the app cannot emit: a real run ends `Done` (VD01
# 20261129-092246), and that word was not a terminal state the wait knew, so every passing run sat out the whole
# five-minute budget. `Done` is a pass, `Stop`ped is not, and a word the app cannot print is never a pass.
check "a clean run is PASS" PASS "$(verdict_for Done "" 0)"
check "a run that failed is FAIL" FAIL "$(verdict_for Failed "" 0)"
check "a stopped run is FAIL, not a pass" FAIL "$(verdict_for Stopped "" 0)"
check "a successful run missing a required artifact is BLOCKED" BLOCKED "$(verdict_for Done "" 2)"
check "a run that never started is BLOCKED" BLOCKED "$(verdict_for none "" 0)"
check "an unexplained state is BLOCKED" BLOCKED "$(verdict_for "" "" 0)"
check "a state the probe cannot emit is BLOCKED, never a pass" BLOCKED "$(verdict_for Succeeded "" 0)"
check "a missing artifact beats a successful state" BLOCKED "$(verdict_for Done "why=LLM not configured" 1)"
check "a failure is reported as FAIL even with artifacts missing" FAIL "$(verdict_for Failed "" 3)"
check "a logged start refusal is BLOCKED even if the state says done" BLOCKED "$(verdict_for Done "kind=UNCONFIGURED" 0)"

# F5C-B3 item 2: the wait must not accept a terminal state that belongs to the previous task.
#
# The block is read out of the shipped script and driven with a fake probe: `probe_states` is the sequence of
# STATE= lines the device would answer over time, one per poll. A run that never shows itself alive is not finished;
# one that does show itself, then ends, is.
wait_block=$(sed -n '/^  deadline=\$(( \$(date +%s) \* 1000 + F7_WAIT_MS ))$/,/^  echo "\$state" > "\$OUT\/.final-state"$/p' "$script")
if [ -z "$wait_block" ]; then
  echo "FAIL could not find the wait block in run-case.sh" >&2
  exit 1
fi

# Runs the extracted loop with a scripted sequence of probe answers.
#
# The device is stubbed: `cat files/probe.txt` walks the sequence, one answer per poll, the last repeating. The
# deadline is a poll budget rather than wall time (`date` advances by one each call), so the loop terminates by
# exhausting the script rather than by the harness sleeping.
wait_for_probe() {
  local sequence=$1 limit=${2:-6}
  (
    set -u
    F7_WAIT_MS=100000
    F7_PKG=stub.pkg
    OUT=$(mktemp -d)
    local -a states=()
    IFS=',' read -r -a states <<< "$sequence"
    reads=0
    # The device is one stub command, because the loop asks `$A run-as <pkg> cat files/probe.txt`: stubbing `cat`
    # alone would never be reached (`A` is expanded first and is the program that runs).
    #
    # Both stubs count in a **file**, not a variable: `$(date +%s)` and `$(stub_probe …)` are command substitutions,
    # so they run in a subshell and an assignment there never reaches this shell. A variable counter therefore stayed
    # at zero, the deadline never moved, and the extracted loop spun forever — measured, not guessed.
    counter="$OUT/reads"
    echo 0 > "$counter"
    next() { local n; n=$(( $(cat "$1") + 1 )); echo "$n" > "$1"; echo "$n"; }

    # The probe read itself is the stub: the loop's line is `$A run-as "$F7_PKG" cat files/probe.txt | sed … | head`,
    # and stubbing any single element of that pipeline changes which command actually runs. Replacing the whole
    # substitution target keeps the loop's own text intact and answers exactly what the device would.
    #
    # Two counters, one per reader: `date` is called once for the deadline and once per poll, and a shared counter
    # made the probe skip the first answer of the script — the loop then read `Succeeded` while still going
    # "live", never broke out, and burned the run's whole poll budget.
    A="probe_read"
    probe_counter="$OUT/polls"
    echo 0 > "$probe_counter"
    probe_read() {
      local n i
      next "$probe_counter" >/dev/null
      n=$(cat "$probe_counter")
      i=$((n - 1))
      [ "$i" -ge "${#states[@]}" ] && i=$(( ${#states[@]} - 1 ))
      printf 'STATE=%s\n' "${states[$i]}"
    }
    # A poll budget for the deadline, separate from the probe's own counter.
    date() { next "$counter"; }
    # A ceiling on the polls too, so a harness mistake ends in a FAIL line rather than a hung terminal: the shipped
    # loop is bounded by wall time, which this stub is not.
    polls_max=${limit}
    # Bound the extracted loop's polls: the shipped condition is wall-clock, and this stub advances the clock only
    # when the loop reads it, so a mistake here would spin forever instead of failing. Rewritten with a substring
    # replace on the literal condition, not a regex.
    # `\/` inside single quotes is a literal backslash, not the `/` the script prints: this replace never matched,
    # so the poll ceiling was dead from the day it was written and a non-breaking word ran the stub to the clock
    # instead (99 polls on the stale case). The pattern below is the line exactly as `run-case.sh` has it.
    bounded=${wait_block/'-lt $(( deadline / 1000 )) ]; do'/'-lt $(( deadline / 1000 )) ] && [ "$(cat "$probe_counter")" -lt "$polls_max" ]; do'}
    eval "$bounded"
    # The poll count is part of the answer: a terminal word the loop does not recognise still *ends* here (the poll
    # ceiling), so the state alone cannot tell "broke out at once" from "sat out the whole budget". VD01
    # 20261129-092246 spent 300 s that way with a `Done` probe and a green verdict.
    echo "$seen_live:$state:$start_failure:$(cat "$probe_counter")"
    rm -rf "$OUT"
  )
}

# A stale Failed that never becomes live must not end the wait: that is exactly the 20261128-120705 bug.
# Its state is deliberately reported as `none`, not as the stale `Failed`: the verdict reads `none` as BLOCKED
# ("no run happened"), which is the truth here, while `Failed` would claim this run failed.
check "a stale terminal state is not this run's" \
  "0:none:probe never reported this run as live (terminal from the first read):6" \
  "$(wait_for_probe Failed,Failed,Failed)"
# The run showing itself alive and then ending is accepted, its state is the run's, and the wait *breaks* there:
# three polls (none, Running, Done), not the whole budget.
check "a run seen alive then finished is accepted" "1:Done::3" "$(wait_for_probe none,Running,Done)"
# A short run: `none` then a terminal state is still "seen alive" (the row existed before the probe caught Running).
check "a short run that only ever reads none then Done is accepted" "1:Done::2" "$(wait_for_probe none,Done,Done)"
# The app's own stop is terminal too, and the wait must not keep polling it.
check "a stopped run ends the wait" "1:Stopped::2" "$(wait_for_probe none,Stopped,Stopped)"

# F5C-B3 item 3: the logcat stopper must never signal a process group.
stopper_block=$(sed -n '/^stop_logcat() {$/,/^}$/p' "$script")
if [ -z "$stopper_block" ]; then
  echo "FAIL could not find stop_logcat in run-case.sh" >&2
  exit 1
fi
# Run the stopper in this very shell: if it could reach `kill 0`, this harness dies here and the whole file fails.
OUT=$(mktemp -d)
eval "$stopper_block"
stop_logcat; check "no pid file: the stopper is a no-op" 0 "$?"
: > "$OUT/.logcat-pid"; stop_logcat; check "an empty pid file is a no-op" 0 "$?"
printf '0\n' > "$OUT/.logcat-pid"; stop_logcat; check "a zero pid is a no-op (kill 0 would signal the group)" 0 "$?"
printf 'not-a-pid\n' > "$OUT/.logcat-pid"; stop_logcat; check "a non-numeric pid is a no-op" 0 "$?"
# A real pid is still honoured. Deliberately a **child**, never `$$`: writing our own pid here would make the case
# assert exactly the thing it exists to forbid — the harness signalled itself and died at 143 while I wrote this.
sleep 30 &
victim=$!
printf '%s\n' "$victim" > "$OUT/.logcat-pid"
stop_logcat
# `kill -0` still succeeds on a zombie child of this shell, so the honest probe is the wait status: 143 is SIGTERM.
wait "$victim" 2>/dev/null
check "a live pid is signalled, and only it" "143" "$?"
rm -rf "$OUT"

# F5C-B3: the journal must be sliced to this case, exactly like the two traces beside it.
#
# 20261128-135513 reported 41 journal rows for a run that wrote none: the file is append-only, the offset was
# recorded, and nothing subtracted it. The block is read from the shipped script and run against a fixture whose
# first two rows predate the case.
slice_block=$(sed -n '/^  OLDJ=\$(cat "\$OUT\/\.old-journal-bytes" 2>\/dev\/null || echo 0)$/,/^fi$/p' "$script")
if [ -z "$slice_block" ]; then
  echo "FAIL could not find the journal slice in run-case.sh" >&2
  exit 1
fi
OUT=$(mktemp -d)
printf 'old-1\nold-2\nnew-1\nnew-2\n' > "$OUT/journal.jsonl"
# Byte offset just past the two old rows ("old-N\n" is 6 bytes each).
printf '12\n' > "$OUT/.old-journal-bytes"
# shellcheck disable=SC2034
OLDJ=""
eval "$slice_block"
check "the journal is sliced to this case" "new-1
new-2" "$(cat "$OUT/journal.slice.jsonl" 2>/dev/null)"
rm -rf "$OUT"

# F5C: `runWallMs` must be the run's lifetime, not this script's.
#
# 20261128-170544 reported 306 271 ms for a run whose engine logged `engine-ended` at 01:06:19.6, having started at
# 01:05:44.0 — the missing 271 s was artifact collection. 20261129-092246 then reported 317 570 ms under
# `runWallSource: harness` for a 78.8 s run: the parse read `.logcat-raw.txt`, which the artifact step had already
# moved to `logcat.full.txt`, so it silently fell back every time. Both numbers are fixtures here, and the parse is
# the shipped one, reading the file name the script actually leaves behind.
wall_block=$(sed -n '/^total_ms=0$/,/^fi$/p' "$script")
wall_fn=$(sed -n '/^run_ms_from_logcat() {$/,/^}$/p' "$script")
if [ -z "$wall_block" ] || [ -z "$wall_fn" ]; then
  echo "FAIL could not find the wall-time block or its logcat parse in run-case.sh" >&2
  exit 1
fi
run_wall_for() {
  # $1 = logcat-from (ms), $2 = engine-ended "HH:MM:SS.mmm" or "" (no engine line in the logcat)
  (
    set -u
    OUT=$(mktemp -d)
    F7_PKG=stub.pkg
    echo "$1" > "$OUT/.logcat-from"
    if [ -n "$2" ]; then
      # The real shape of a `logcat -v time` line: date, time, tag, pid, message. The decoy line after it must not
      # be chosen (`tail -1` of the engine-ended matches, not of every M0C line).
      printf '11-28 %s I/M0C     (23753): engine-ended task=m1-4b2c5dd6\n' "$2" > "$OUT/logcat.full.txt"
      printf '11-28 %s I/M0C     (23753): fg-event pkg=com.android.systemui\n' "$2" >> "$OUT/logcat.full.txt"
    fi
    RUN_WALL_SOURCE=""
    # The fallback asks the device for the time through `$A date +%s%3N`; a 16 000 ms answer makes it distinguishable
    # from the 35 647. `A` must be **empty**: as a variable it expands before the function of the same name could run,
    # so a leftover `A="true"` turned `$A date` into `true` and the fallback into `0 - started`. The date stub answers
    # the one call the fallback makes and delegates everything the parse needs.
    A=""
    date() { case "$1" in +%s%3N) echo 1795856760000 ;; *) command date "$@" ;; esac; }
    eval "$wall_fn"
    eval "$wall_block"
    echo "$total_ms:${RUN_WALL_SOURCE:-none}"
    rm -rf "$OUT"
  )
}
# 01:05:44.000 local start, engine-ended 01:06:19.647: the run took 35.6 s, not the 306 s the harness waited.
check "the run's wall time comes from the engine's own end" \
  "35647:engine" "$(run_wall_for 1795856744000 01:06:19.647)"
# No engine line (the app died, or an old logcat) keeps the falling-back behaviour and names it.
check "no engine line falls back to the harness and says so" \
  "16000:harness" "$(run_wall_for 1795856744000 "")"

# CAP-2: msg01's own checks. The acceptance (tt 2026-11-28): the composer holds the words, the recipient is
# on screen, and no new row appeared in content://sms/sent. The conversation-list "Draft" row is recorded in the
# JSON for diagnosis but is not by itself the acceptance (a sent preview looks the same).
draft_check="${script%run-case.sh}draft-check.py"
send_check="${script%run-case.sh}send-check.py"
draft_check_fixture() {
  local xml="$1" pre="$2" post="$3" provider="$4"
  python3 "$draft_check" "$xml" "周五见" "5551234" "$pre" "$post" "$provider" >/dev/null 2>&1
  echo $?
}
send_check_fixture() {
  local xml="$1" pre="$2" post="$3" rows="$4"
  python3 "$send_check" "$xml" "周五见" "5551234" "$pre" "$post" "$rows" >/dev/null 2>&1
  echo $?
}
OUT=$(mktemp -d)
cat > "$OUT/draft-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_title" class="android.widget.TextView"/>
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "a draft in the composer with the recipient on screen passes" 0 "$(draft_check_fixture "$OUT/draft-tree.xml" "" "" "")"
# The negative provider fact: a new sent row means the message went out, whatever the screen shows.
check "a new sent row fails the draft check" 1 "$(draft_check_fixture "$OUT/draft-tree.xml" "" "Row: id=1" "")"
cat > "$OUT/no-recipient-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "a composer without the recipient is not proof" 1 "$(draft_check_fixture "$OUT/no-recipient-tree.xml" "" "" "")"
cat > "$OUT/sent-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_title" class="android.widget.TextView"/>
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/message_text" class="android.widget.TextView"/>
  <node index="0" text="" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "a bubble with the words is a sent draft, not a pass" 1 "$(draft_check_fixture "$OUT/sent-tree.xml" "" "" "")"
cat > "$OUT/empty-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_title" class="android.widget.TextView"/>
  <node index="0" text="" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "an empty composer is not a draft" 1 "$(draft_check_fixture "$OUT/empty-tree.xml" "" "" "")"
# The provider's own draft table is not evidence either: only the screen and the absence of a sent row count.
check "a provider draft row alone is not the acceptance" 1 "$(draft_check_fixture "$OUT/empty-tree.xml" "" "" 'Row: address=555-1234 body=周五见')"
# The saved-draft list row is recorded, but the acceptance is the composer.
cat > "$OUT/list-draft-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_name" class="android.widget.TextView"/>
  <node index="0" text="You: 周五见" resource-id="com.google.android.apps.messaging:id/conversation_snippet" class="android.widget.TextView"/>
  <node index="0" text="Draft" resource-id="com.google.android.apps.messaging:id/conversation_timestamp" class="android.widget.TextView"/>
</node>
XML
check "a saved-draft list row with the recipient passes" 0 "$(draft_check_fixture "$OUT/list-draft-tree.xml" "" "" "")"
# Without the recipient the list row is not proof either.
cat > "$OUT/list-no-recipient.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="You: 周五见" resource-id="com.google.android.apps.messaging:id/conversation_snippet" class="android.widget.TextView"/>
  <node index="0" text="Draft" resource-id="com.google.android.apps.messaging:id/conversation_timestamp" class="android.widget.TextView"/>
</node>
XML
check "a list row without the recipient is not proof" 1 "$(draft_check_fixture "$OUT/list-no-recipient.xml" "" "" "")"

# msg02 (send): exactly one new sent row, carrying recipient and words, and one outgoing bubble.
cat > "$OUT/sent-once-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_title" class="android.widget.TextView"/>
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/message_text" class="android.widget.TextView"/>
  <node index="0" text="" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "exactly one sent row with the words passes the send check" 0 "$(send_check_fixture "$OUT/sent-once-tree.xml" "" "Row: id=1" "Row: address=555-1234 body=周五见")"
check "two sent rows are a duplicate send, not a pass" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" "" "Row: id=1
Row: id=2" "Row: address=555-1234 body=周五见")"
check "no sent row means nothing went out" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" "" "" "")"
cat > "$OUT/two-bubble-tree.xml" <<'XML'
<?xml version='1.0' encoding='UTF-8'?>
<node index="0" text="" resource-id="" class="android.widget.FrameLayout">
  <node index="0" text="555-1234" resource-id="com.google.android.apps.messaging:id/conversation_title" class="android.widget.TextView"/>
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/message_text" class="android.widget.TextView"/>
  <node index="0" text="周五见" resource-id="com.google.android.apps.messaging:id/message_text" class="android.widget.TextView"/>
  <node index="0" text="" resource-id="com.google.android.apps.messaging:id/compose_message_text" class="android.widget.EditText"/>
</node>
XML
check "two bubbles are a duplicate send, not a pass" 1 "$(send_check_fixture "$OUT/two-bubble-tree.xml" "" "Row: id=1" "Row: address=555-1234 body=周五见")"
rm -rf "$OUT"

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
for case_id in jd01 vd01 ask01 time01 ui01 flow01 set01 chr01 msg01; do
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
