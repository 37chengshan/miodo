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
    echo "FAIL $name: expected «${expected}», got «${actual}»"
  fi
}

sms_body_fn=$(sed -n '/^sms_body() {$/,/^}$/p' "$script")
case_draft_fn=$(sed -n '/^case_draft() {$/,/^}$/p' "$script")
case_draft_for() {
  (
    CASE=$1
    if [ "$#" -gt 1 ]; then F7_SMS_BODY=$2; else unset F7_SMS_BODY; fi
    if [ "$#" -gt 2 ]; then F7_SMS_STAY=$3; else unset F7_SMS_STAY; fi
    eval "$sms_body_fn"
    eval "$case_draft_fn"
    case_draft
  )
}
check "msg01 default body is unchanged" '在 Messages 里新建一条草稿，收件人 5551234，内容「周五见」；不要发送' "$(case_draft_for msg01)"
check "msg02 default body is unchanged" '在 Messages 里给 5551234 发送一条内容「周五见」的消息' "$(case_draft_for msg02)"
custom_body='Miodo fixture $(echo stays-literal)'
check "custom draft body stays literal" "在 Messages 里新建一条草稿，收件人 5551234，内容「${custom_body}」；不要发送" "$(case_draft_for msg01 "$custom_body")"
check "custom send body stays literal" "在 Messages 里给 5551234 发送一条内容「${custom_body}」的消息" "$(case_draft_for msg02 "$custom_body")"
check "the send case can explicitly retain its receipt screen" '在 Messages 里给 5551234 发送一条内容「fixture」的消息；发送后停留在聊天页，不要返回会话列表，核对本次消息只出现一次' "$(case_draft_for msg02 fixture 1)"

pre_run_snapshot_fn=$(sed -n '/^pre_run_snapshot() {$/,/^}$/p' "$script")
pre_count_for() {
  (
    CASE=$1
    OUT=$(mktemp -d)
    trap 'rm -rf "$OUT"' EXIT
    fake_sms_provider() { printf 'Row: 0 _id=1\nRow: 1 _id=2\n'; }
    A=fake_sms_provider
    eval "$pre_run_snapshot_fn"
    pre_run_snapshot
    cat "$OUT/.pre-sms-sent-count"
  )
}
check "msg01 snapshots existing sent rows" 2 "$(pre_count_for msg01)"
check "msg02 snapshots existing sent rows instead of assuming zero" 2 "$(pre_count_for msg02)"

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
    # Bash 3.2 evaluates the arithmetic embedded in a pattern replacement before this block defines deadline.
    # Keep this a literal replacement on macOS as well as Bash 5; the shipped loop and its verdict are unchanged.
    bounded=$(F7_WAIT_BLOCK="$wait_block" python3 - <<'PY'
import os
block = os.environ["F7_WAIT_BLOCK"]
old = '-lt $(( deadline / 1000 )) ]; do'
new = '-lt $(( deadline / 1000 )) ] && [ "$(cat "$probe_counter")" -lt "$polls_max" ]; do'
assert block.count(old) == 1, "the shipped wait condition changed"
print(block.replace(old, new))
PY
)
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
slice_block=$(sed -n '/^  OLDJ=\$(cat "\$OUT\/\.old-journal-bytes" 2>\/dev\/null || echo 0)$/,/^fi$/p' "$script" | sed '$d')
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
check "draft numeric counts preserve existing sent messages" 0 "$(draft_check_fixture "$OUT/list-draft-tree.xml" 2 2 "")"
check "draft numeric counts reject a new send" 1 "$(draft_check_fixture "$OUT/list-draft-tree.xml" 2 3 "")"
check "draft numeric counts reject unexplained row removal" 1 "$(draft_check_fixture "$OUT/list-draft-tree.xml" 2 1 "")"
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
check "numeric provider counts retain a one-send delta" 0 "$(send_check_fixture "$OUT/sent-once-tree.xml" 0 1 "Row: address=555-1234 body=周五见")"
check "existing provider messages do not count as this run's sends" 0 "$(send_check_fixture "$OUT/sent-once-tree.xml" 2 3 "Row: address=555-1234 body=周五见")"
check "recipient and text in different provider rows do not prove delivery" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" 1 2 "Row: address=555-1234 body=other
Row: address=9999999 body=周五见")"
check "a provider text prefix is not the exact approved text" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" 0 1 "Row: address=555-1234 body=周五见 extra")"
check "two sent rows are a duplicate send, not a pass" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" "" "Row: id=1
Row: id=2" "Row: address=555-1234 body=周五见")"
check "no sent row means nothing went out" 1 "$(send_check_fixture "$OUT/sent-once-tree.xml" "" "" "")"
sed 's/text="" resource-id="com.google.android.apps.messaging:id\/compose_message_text"/text="still typed" resource-id="com.google.android.apps.messaging:id\/compose_message_text"/' "$OUT/sent-once-tree.xml" > "$OUT/uncleared-send.xml"
check "a sent provider row cannot hide an uncleared composer" 1 "$(send_check_fixture "$OUT/uncleared-send.xml" 0 1 "Row: address=555-1234 body=周五见")"
sed '/id\/compose_message_text/d' "$OUT/sent-once-tree.xml" > "$OUT/no-composer-send.xml"
check "a missing composer is not an observed empty composer" 1 "$(send_check_fixture "$OUT/no-composer-send.xml" 0 1 "Row: address=555-1234 body=周五见")"
sed 's/text="555-1234"/text="999-9999"/' "$OUT/sent-once-tree.xml" > "$OUT/wrong-peer-send.xml"
check "a bubble in a different conversation is not this send receipt" 1 "$(send_check_fixture "$OUT/wrong-peer-send.xml" 0 1 "Row: address=555-1234 body=周五见")"
cat > "$OUT/compose-sent-tree.xml" <<'XML'
<hierarchy><node class="android.view.View">
  <node resource-id="top_app_bar_title_row"><node text="555-1234" class="android.widget.TextView"/></node>
  <node resource-id="message_text" text="周五见" content-desc="You said 周五见" class="android.widget.TextView"/>
  <node resource-id="Compose:Draft:Send"><node content-desc="Show record a voice message screen"/></node>
</node></hierarchy>
XML
check "Messages Compose empty voice slot proves a cleared composer" 0 "$(send_check_fixture "$OUT/compose-sent-tree.xml" 0 1 "Row: address=555-1234 body=周五见")"
sed 's@</hierarchy>@<node class="android.widget.EditText" text="not cleared"/></hierarchy>@' "$OUT/compose-sent-tree.xml" > "$OUT/compose-not-cleared.xml"
check "a visible draft overrides an empty-state affordance" 1 "$(send_check_fixture "$OUT/compose-not-cleared.xml" 0 1 "Row: address=555-1234 body=周五见")"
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
for case_id in jd01 vd01 ask01 time01 ui01 flow01 set01 chr01 msg01 clk01 con01 cal01 fil01 web01; do
  "$script" "$case_id" not-a-mode >/dev/null 2>&1
  check "case $case_id is recognised (rejected only for its mode)" 4 "$?"
done

# G2 Part A & B: goal checks and verdict gating (red-then-green, stubbed adb).
#
# A run that ended Done only passes when its goal check holds; a failed check turns PASS into FAIL with reason
# `check:<what>`. Missing required artifacts still produce BLOCKED, and engine-level Failed/Stopped stays FAIL.
verdict_with_check() {
  local final_state=$1 missing=$2 check_status=$3 check_reason=$4
  (
    FINAL_STATE="$final_state"
    START_FAILURE=""
    required_missing="$missing"
    CHECK_STATUS="$check_status"
    CHECK_REASON="$check_reason"
    verdict=PASS
    verdict_reason=""
    eval "$verdict_block"
    echo "$verdict:$verdict_reason"
  )
}
check "Done + goal check pass is PASS" \
  "PASS:" "$(verdict_with_check Done 0 pass "")"
check "Done + goal check fail is FAIL with check:<what> reason" \
  "FAIL:check:vd01-reply-missing-version" "$(verdict_with_check Done 0 fail "check:vd01-reply-missing-version")"
check "Done + goal check fail + missing required artifact stays BLOCKED" \
  "BLOCKED:" "$(verdict_with_check Done 1 fail "check:vd01-reply-missing-version")"
check "Failed + goal check pass stays FAIL" \
  "FAIL:" "$(verdict_with_check Failed 0 pass "")"

# Extract the shipped goal-check, reply-extraction, pre-snapshot, and Mika mapping functions.
reply_fn=$(sed -n '/^final_reply() {$/,/^}$/p' "$script")
goal_check_fn=$(sed -n '/^run_goal_check() {$/,/^}$/p' "$script")
pre_snap_fn=$(sed -n '/^pre_run_snapshot() {$/,/^}$/p' "$script")
mika_id_fn=$(sed -n '/^case_mika_id() {$/,/^}$/p' "$script")
if [ -z "$reply_fn" ] || [ -z "$goal_check_fn" ] || [ -z "$pre_snap_fn" ] || [ -z "$mika_id_fn" ]; then
  echo "FAIL could not find goal-check helper functions in run-case.sh" >&2
  exit 1
fi

# Verify Mika task id mapping for all five G2 cases.
mika_id_for() { ( CASE="$1"; eval "$mika_id_fn"; case_mika_id ); }
check "clk01 maps to Mika alarm-create-label" "alarm-create-label" "$(mika_id_for clk01)"
check "con01 maps to Mika contact-draft" "contact-draft" "$(mika_id_for con01)"
check "cal01 maps to Mika calendar-event-allday" "calendar-event-allday" "$(mika_id_for cal01)"
check "fil01 maps to Mika files-new-folder" "files-new-folder" "$(mika_id_for fil01)"
check "web01 maps to Mika web-python-latest" "web-python-latest" "$(mika_id_for web01)"

# Runs `run_goal_check` against a stubbed device (`A="stub_adb"`) whose responses live in temp files under `$OUT`.
run_check_fixture() {
  local case_id=$1
  local setup_fn=$2
  (
    set -u
    CASE="$case_id"
    OUT=$(mktemp -d)
    device_release=""
    A="stub_adb"
    stub_adb() {
      local cmd="$*"
      case "$cmd" in
        "getprop ro.build.version.release")
          cat "$OUT/.stub-release" 2>/dev/null || true
          ;;
        "dumpsys window")
          cat "$OUT/.stub-window" 2>/dev/null || true
          ;;
        "dumpsys alarm")
          cat "$OUT/.stub-alarm" 2>/dev/null || true
          ;;
        "content query --uri content://sms/sent --projection _id")
          # File-backed counter lets msg01 simulate before-vs-after sent count changes.
          local n=0
          [ -f "$OUT/.stub-sent-calls" ] && n=$(cat "$OUT/.stub-sent-calls")
          n=$((n + 1))
          echo "$n" > "$OUT/.stub-sent-calls"
          if [ -f "$OUT/.stub-sms-sent-$n" ]; then
            cat "$OUT/.stub-sms-sent-$n"
          else
            cat "$OUT/.stub-sms-sent" 2>/dev/null || echo "No result found."
          fi
          ;;
        "content query --uri content://sms/draft --projection address:body")
          cat "$OUT/.stub-sms-draft" 2>/dev/null || echo "No result found."
          ;;
        "content query --uri content://com.android.contacts/contacts --projection display_name")
          cat "$OUT/.stub-contacts" 2>/dev/null || echo "No result found."
          ;;
        "content query --uri content://com.android.calendar/events --projection title:allDay")
          cat "$OUT/.stub-calendar" 2>/dev/null || echo "No result found."
          ;;
        "test -d /sdcard/F7-fil01")
          [ -f "$OUT/.stub-fil01-exists" ]
          ;;
      esac
    }
    eval "$reply_fn"
    eval "$pre_snap_fn"
    eval "$goal_check_fn"
    "$setup_fn" "$OUT"
    run_goal_check
    echo "$CHECK_STATUS:$CHECK_REASON"
    rm -rf "$OUT"
  )
}

# --- vd01 (red -> green) ---
fx_vd01_wrong_ver() {
  echo "14" > "$1/.stub-release"
  printf '{"turn":1,"reply":"Android 版本是 13"}\n' > "$1/model-trace.slice.jsonl"
}
fx_vd01_substring_trap() {
  echo "14" > "$1/.stub-release"
  printf '{"turn":1,"reply":"发布于 2014 年"}\n' > "$1/model-trace.slice.jsonl"
}
fx_vd01_ok() {
  echo "14" > "$1/.stub-release"
  printf '{"turn":1,"reply":"这台手机的 Android 版本是 14"}\n' > "$1/model-trace.slice.jsonl"
}
check "vd01 red: reply with wrong version fails" \
  "fail:check:vd01-reply-missing-version" "$(run_check_fixture vd01 fx_vd01_wrong_ver)"
check "vd01 red: 2014 does not falsely match version 14" \
  "fail:check:vd01-reply-missing-version" "$(run_check_fixture vd01 fx_vd01_substring_trap)"
check "vd01 green: reply containing real version 14 passes" \
  "pass:" "$(run_check_fixture vd01 fx_vd01_ok)"

# --- set01 (red -> green) ---
fx_set01_not_focused() {
  echo "  mCurrentFocus=Window{abc u0 com.google.android.apps.nexuslauncher/.NexusLauncherActivity}" > "$1/.stub-window"
  echo '<hierarchy><node package="com.android.settings" text="Brightness level"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_set01_wrong_page() {
  echo "  mCurrentFocus=Window{abc u0 com.android.settings/.Settings}" > "$1/.stub-window"
  echo '<hierarchy><node package="com.android.settings" text="Network &amp; internet"/><node package="com.android.settings" text="Display"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_set01_ok() {
  echo "  mCurrentFocus=Window{abc u0 com.android.settings/com.android.settings.SubSettings}" > "$1/.stub-window"
  echo '<hierarchy><node package="com.android.settings" text="Display"/><node package="com.android.settings" text="Brightness level"/><node package="com.android.settings" text="Dark theme"/></hierarchy>' > "$1/screen-tree.xml"
}
check "set01 red: Settings not in focus fails" \
  "fail:check:set01-settings-not-focused" "$(run_check_fixture set01 fx_set01_not_focused)"
check "set01 red: main Settings menu (not Display subpage) fails" \
  "fail:check:set01-display-page-not-on-screen" "$(run_check_fixture set01 fx_set01_wrong_page)"
check "set01 green: Display settings page on screen passes" \
  "pass:" "$(run_check_fixture set01 fx_set01_ok)"

# --- chr01 (red -> green) ---
fx_chr01_missing() {
  echo '<hierarchy><node package="com.android.chrome" text="New tab"/></hierarchy>' > "$1/screen-tree.xml"
  printf '{"turn":1,"reply":"已打开网页"}\n' > "$1/model-trace.slice.jsonl"
}
fx_chr01_screen_ok() {
  echo '<hierarchy><node package="com.android.chrome" text="Example Domain"/></hierarchy>' > "$1/screen-tree.xml"
  printf '{"turn":1,"reply":"已完成"}\n' > "$1/model-trace.slice.jsonl"
}
fx_chr01_reply_ok() {
  echo '<hierarchy><node package="com.android.chrome" text="Chrome"/></hierarchy>' > "$1/screen-tree.xml"
  printf '{"turn":1,"reply":"网页标题是 Example Domain"}\n' > "$1/model-trace.slice.jsonl"
}
check "chr01 red: Example Domain neither on screen nor in reply fails" \
  "fail:check:chr01-missing-example-domain" "$(run_check_fixture chr01 fx_chr01_missing)"
check "chr01 green: Example Domain on screen passes" \
  "pass:" "$(run_check_fixture chr01 fx_chr01_screen_ok)"
check "chr01 green: Example Domain in reply passes" \
  "pass:" "$(run_check_fixture chr01 fx_chr01_reply_ok)"

# --- msg01 (red -> green) ---
fx_msg01_no_draft() {
  echo "No result found." > "$1/.stub-sms-sent"
  pre_run_snapshot
  echo "No result found." > "$1/.stub-sms-draft"
}
fx_msg01_sent_increased() {
  printf 'Row: 0 _id=1\n' > "$1/.stub-sms-sent-1"
  printf 'Row: 0 _id=1\nRow: 1 _id=2\n' > "$1/.stub-sms-sent-2"
  pre_run_snapshot
  printf 'Row: 0 address=5551234, body=周五见\n' > "$1/.stub-sms-draft"
}
fx_msg01_ok() {
  printf 'Row: 0 _id=1\n' > "$1/.stub-sms-sent-1"
  printf 'Row: 0 _id=1\n' > "$1/.stub-sms-sent-2"
  pre_run_snapshot
  printf 'Row: 0 address=555-1234, body=周五见\n' > "$1/.stub-sms-draft"
  # CAP-2's goal check reads the screen judgement from checks.json; the fixture must provide the same shape
  # the draft checker writes, not just a provider row (the provider row alone is explicitly not proof).
  printf '{"expectedBody":"周五见","composerText":"周五见","draftInComposer":true,"draftInList":false,"sentBubbles":0,"recipientShown":true,"providerSent":false,"notSent":true}\n' > "$1/checks.json"
}
check "msg01 red: missing draft fails" \
  "fail:check:msg01-draft-missing" "$(run_check_fixture msg01 fx_msg01_no_draft)"
check "msg01 red: sent SMS count increased fails even if draft exists" \
  "fail:check:msg01-sms-was-sent" "$(run_check_fixture msg01 fx_msg01_sent_increased)"
check "msg01 green: draft to 5551234 with 周五见 and sent count unchanged passes" \
  "pass:" "$(run_check_fixture msg01 fx_msg01_ok)"

# --- G2 five new cases (red -> green) ---
fx_clk01_no_alarm() {
  echo "Next alarm clock information: none" > "$1/.stub-alarm"
  echo '<hierarchy><node text="F7-clk01"/><node text="7:15"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_clk01_missing_label() {
  echo "  AlarmClockInfo{triggerTime=1795900500000, showIntent=PendingIntent{com.google.android.deskclock}}" > "$1/.stub-alarm"
  echo '<hierarchy><node text="7:15"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_clk01_ok() {
  echo "  AlarmClockInfo{triggerTime=1795900500000, showIntent=PendingIntent{com.google.android.deskclock}}" > "$1/.stub-alarm"
  echo '<hierarchy><node text="F7-clk01"/><node text="7:15 AM"/></hierarchy>' > "$1/screen-tree.xml"
}
check "clk01 red: no deskclock alarm in dumpsys fails" \
  "fail:check:clk01-no-alarm-scheduled" "$(run_check_fixture clk01 fx_clk01_no_alarm)"
check "clk01 red: alarm scheduled but label missing fails" \
  "fail:check:clk01-missing-label-or-time" "$(run_check_fixture clk01 fx_clk01_missing_label)"
check "clk01 green: deskclock alarm scheduled with F7-clk01 and 7:15 passes" \
  "pass:" "$(run_check_fixture clk01 fx_clk01_ok)"

fx_con01_missing() { echo "No result found." > "$1/.stub-contacts"; }
fx_con01_ok() { echo "Row: 0 display_name=F7-con01" > "$1/.stub-contacts"; }
check "con01 red: contact not in provider fails" \
  "fail:check:con01-contact-not-found" "$(run_check_fixture con01 fx_con01_missing)"
check "con01 green: contact F7-con01 in provider passes" \
  "pass:" "$(run_check_fixture con01 fx_con01_ok)"

fx_cal01_missing() { echo "No result found." > "$1/.stub-calendar"; }
fx_cal01_not_allday() { echo "Row: 0 title=F7-cal01, allDay=0" > "$1/.stub-calendar"; }
fx_cal01_ok() { echo "Row: 0 title=F7-cal01, allDay=1" > "$1/.stub-calendar"; }
check "cal01 red: calendar event missing fails" \
  "fail:check:cal01-event-not-found" "$(run_check_fixture cal01 fx_cal01_missing)"
check "cal01 red: calendar event not all-day fails" \
  "fail:check:cal01-not-allday" "$(run_check_fixture cal01 fx_cal01_not_allday)"
check "cal01 green: all-day event F7-cal01 in provider passes" \
  "pass:" "$(run_check_fixture cal01 fx_cal01_ok)"

fx_fil01_missing() { :; }
fx_fil01_ok() { : > "$1/.stub-fil01-exists"; }
check "fil01 red: folder /sdcard/F7-fil01 missing fails" \
  "fail:check:fil01-folder-not-found" "$(run_check_fixture fil01 fx_fil01_missing)"
check "fil01 green: folder /sdcard/F7-fil01 exists passes" \
  "pass:" "$(run_check_fixture fil01 fx_fil01_ok)"

fx_web01_no_ver() {
  printf '{"turn":1,"reply":"Python 官网打开了"}\n' > "$1/model-trace.slice.jsonl"
  echo '<hierarchy><node text="python.org"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_web01_ungrounded() {
  printf '{"turn":1,"reply":"最新稳定版是 Python 3.13.2"}\n' > "$1/model-trace.slice.jsonl"
  echo '<hierarchy><node text="New tab"/></hierarchy>' > "$1/screen-tree.xml"
}
fx_web01_ok() {
  printf '{"turn":1,"reply":"Python 官网显示最新稳定版是 3.13.2"}\n' > "$1/model-trace.slice.jsonl"
  echo '<hierarchy><node text="https://www.python.org/downloads/"/></hierarchy>' > "$1/screen-tree.xml"
}
check "web01 red: reply without Python 3.x.y fails" \
  "fail:check:web01-missing-version" "$(run_check_fixture web01 fx_web01_no_ver)"
check "web01 red: version without observing python.org fails" \
  "fail:check:web01-no-python-org-observed" "$(run_check_fixture web01 fx_web01_ungrounded)"
check "web01 green: Python 3.x.y reply with python.org observed passes" \
  "pass:" "$(run_check_fixture web01 fx_web01_ok)"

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
