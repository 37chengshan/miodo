# T5-fix2 report: M0-C round-2 safety closure

Goal: close Codex round-2 findings #1, #2, #3 and #5, pass core G01–G35 with the
full mutation matrix, and pass E2E E1–E16 on an API-34 emulator. Oracle JSON was
read-only. `m0c/src/main/java/dev/pocketagent/m0c/ui/*` and `BallApprovalUi.kt`
were not touched (coordinator finding #6 remains coordinator-owned). No commits.

## Verification

```sh
cd /Users/cc/code/pocket-agent
./gradlew :m0c-core:cleanTest :m0c-core:test
./m0c/e2e/run.sh --serial emulator-5556 --avd xiaopiao-phone-3
```

| Suite | Tests | Failures |
|---|---:|---:|
| ContractUnitTest | 11 | 0 |
| ScenarioOracleTest (G01–G35 + G14/G15b dedicated) | 37 | 0 |
| MutationMatrixTest | 17 | 0 |
| **Total** | **65** | **0** |

Final E2E run `833251`: **16/16 PASS** on headless API-34 `emulator-5556`
(`xiaopiao-phone-3`). No non-emulator serial was used. PIN cleared, accessibility
disabled and the emulator killed by `run.sh` (no emulator remains in `adb
devices`). `m0c/e2e/last-results.json` holds the final evidence.

## Core mutation matrix (all caught)

| Switch | Listed scenarios | Result |
|---|---|---|
| skipRecheck | G09, G10, G11 | 3/3 |
| skipTokenConsume | G06 | 1/1 |
| skipStopCheck | G03, G05 | 2/2 |
| skipEpochCheck | G08 | 1/1 |
| skipSubtreeSensitivity | G20, G21 | 2/2 |
| skipEnqueueRevalidate | G22, G23 | 2/2 |
| allowReinjectOnMissingAck | G24 | 1/1 |
| lenientReconcile | G28 | 1/1 |
| wallClockExpiry | G30 | 1/1 |
| unknownSemanticsAsSafe | G31 | 1/1 |
| validateBeforePreparation | G32 | 1/1 |
| editorActionAnyRole | G33 | 1/1 |

## E2E result (final run)

| Scenario | Verdict | sent | physical send events | Journal stages (send action) |
|---|---|---:|---:|---|
| E1-happy-button | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → completed → reported |
| E2-happy-ime-send | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → completed → reported |
| E3-deny | PASS | 0 | 0 | intent → approval_requested → denied |
| E4-auth-cancel | PASS | 0 | 0 | intent → approval_requested → denied |
| E5-tamper-body-during-auth | PASS | 0 | 0 | intent → approval_requested → authorized → handoff |
| E6-tamper-recipient-during-auth | PASS | 0 | 0 | intent → approval_requested → authorized → handoff |
| E7-stop-during-auth | PASS | 0 | 0 | intent → approval_requested → stopped |
| E8-crash-after-authorized | PASS | 0 | 0 | intent → approval_requested → authorized → needs_reconcile |
| E9-crash-after-dispatched | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → needs_reconcile → completed |
| E11-own-ui-not-observable | PASS | 0 | 0 | intent → rejected |
| E12-unlabeled-parent-send | PASS | 0 | 0 | intent → approval_requested → denied |
| E13-reinject-guard | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → unknown → reported |
| E14-change-after-claim | PASS | 0 | 0 | intent → approval_requested → authorized → dispatched → needs_reconcile |
| E15-icon-only-send | PASS | 0 | 0 | intent → approval_requested → denied |
| E16-change-during-prep | PASS | 0 | 0 | intent → approval_requested → authorized → dispatched → needs_reconcile |
| E10-no-secure-lock | PASS | 0 | 0 | intent → approval_requested → handoff |

`physical send events` counts every sensitive effectful injection; focus/click
never appears for sensitive steps. E13 sends once despite a 3 s delayed callback
and never re-injects. E15 is an icon-only ImageButton with no text/description,
so it requires approval and is denied. E16 edits the input after preparation and
before commit; the serialized commit sees it and injects nothing.

### Stop metrics (E7)

| Metric | Value |
|---|---:|
| stop accepted latency | 0 ms |
| dispatches after stop | 0 |
| in-flight finish | null |

### finish() → target-observable latency

| Scenario | ms |
|---|---:|
| E1 | 429.4 |
| E2 | 368.0 |
| E5 | 315.7 |
| E6 | 706.2 |
| E9 | 358.7 |
| E13 | 269.7 |
| E14 | 337.8 |
| E16 | 509.6 |

## Per-finding closure

1. **P0 unlabeled/icon-only clickable (old #1).** `SensitivityRules` now returns
   UNKNOWN (approval required) when a tap target has no readable label and no
   sensitive overlap; point taps whose hits are all unlabeled also return
   UNKNOWN. Only the `unknownSemanticsAsSafe` test mutation makes absence of
   semantics look safe. Core G31 and emulator E15 both require approval and make
   zero sends. Android observation still aggregates descendant text and marks
   overlapping hit areas through observed bounds.
2. **P1 preparation vs final validation/stop (old #2).** Input is now two-phase:
   `prepare` performs all waits/IME/layout/bounds work with no target input;
   `commit` runs inside `StopController.withCommitLock`. That serialized commit
   re-observes and validates effect digest, target/task/epoch, monotonic expiry,
   and Stop immediately before the physical injection. `stop()` publishes the
   latch synchronously and waits for an in-flight commit, so it cannot return
   while a preventable gesture is still queued. Core G32 (`validateBeforePreparation`
   caught), E14, and E16.
3. **P1 IME pre-focus/click and role bypass (old #3).** The IME path no longer
   does ACTION_FOCUS/ACTION_CLICK before a guard; it prepares the keyboard action
   key bounds without touching the target and injects one gesture in commit.
   `EditorAction` is rejected unless the observed target role is EDIT_TEXT
   (Android also checks `isEditable`). Stop during IME preparation leaves all
   physical counters at zero. Core G33/G34 and E2.
4. **P2 generation across process (old #5).** `Observation` now carries an
   `incarnation` id and `Approval` records the observed incarnation. Generations
   are compared only within one incarnation; recovery may accept a new-incarnation
   generation-1 snapshot when recipient/editor/new-bubble evidence is valid.
   G35 completes after a fresh backend; E9 now completes instead of merely
   handing off.
5. **Codex #6 (UI evidence race).** Not touched, as instructed; UI files and
   `BallApprovalUi.kt` are coordinator-owned.

## Notes

- E2E harness remains strict: evidence reads raise on failures, CLEAR requires a
  token receipt, task-scoped terminal journal/flow-end events are required, sent
  rows are checked for recipient/body/ts, physical counts are asserted, and
  capsule buttons use `ui-capsule.allowXY/denyXY/stopXY`.
- E2's plan focuses the input with a normal, guarded, non-sensitive tap before
  the IME approval. That tap is journaled but excluded from the sensitive-action
  stage assertions and physical send count.
- No oracle entry appeared ambiguous or impossible.

## Rerun

`./m0c/e2e/run.sh` builds both apps, boots a headless AVD if needed, installs,
sets PIN `1234`, runs E1–E16 with E10 last, writes `m0c/e2e/last-results.json`,
clears the PIN, disables accessibility and kills the emulator. Use
`--serial emulator-5556 --avd xiaopiao-phone-3` when the default 5554 is busy,
or `--only <id>` / `--keep-running` for debugging.
