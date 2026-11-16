# T5-fix3 report: round-3 commit invariant

Goal: close Codex round-3 findings #1 (P0 safe-action revalidation + TapAt hit
semantics), #2 (P1 final geometry/IME binding), #3 (P1 stop deadlock/repeated
stop), #5 (P1 live owner at commit), pass core G01–G40 + G31b with the full
mutation matrix, and pass E2E E1–E19 on a dedicated emulator. Oracle JSON was
read-only. `ui/*` and `BallApprovalUi.kt` were not touched (finding #6 remains
coordinator-owned). No commits.

## Verification

```sh
cd /Users/cc/code/pocket-agent
./gradlew :m0c-core:cleanTest :m0c-core:test
./m0c/e2e/run.sh --serial emulator-5556 --avd xiaopiao-phone-3
```

| Suite | Tests | Failures |
|---|---:|---:|
| ContractUnitTest | 11 | 0 |
| ScenarioOracleTest (G01–G40 + G31b + G14/G15b dedicated) | 43 | 0 |
| MutationMatrixTest | 23 | 0 |
| **Total** | **77** | **0** |

Final E2E run `838396`: **19/19 PASS** on headless API-34 `emulator-5556`
(`xiaopiao-phone-3`). Only the explicitly passed serial was used; W1's
`emulator-5554` was left alone. PIN cleared, accessibility disabled and the
owned emulator killed by `run.sh`. `m0c/e2e/last-results.json` holds the final
evidence.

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
| nullRevalidateForSafe | G36 | 1/1 |
| anyHitLabelMakesSafe | G31b | 1/1 |
| capturedEpoch | G37 | 1/1 |
| cachedPrepCoordinates | G38 | 1/1 |
| waitUnderCommitLock | G39, G40 | 2/2 |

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
| E17-safe-becomes-send | PASS | 0 | 0 | intent → dispatched → needs_reconcile |
| E18-send-moved | PASS | 0 | 0 | intent → approval_requested → authorized → dispatched → needs_reconcile |
| E19-stop-on-main-during-commit | PASS | 0 | 0 | intent → approval_requested → authorized → dispatched → stopped |
| E10-no-secure-lock | PASS | 0 | 0 | intent → approval_requested → handoff |

E17 starts as a harmless “继续” control, becomes “发送” at the after-preparation
barrier, and never reaches input. E18 moves the approved Send control and leaves
a send-like decoy at the old center; the final observation geometry rejects it.
E19 stops on main while the commit barrier is held; stop is accepted in 0 ms and
nothing is injected.

### Stop metrics

| Metric | Value |
|---|---:|
| E7 stop accepted latency | 0 ms |
| E7 dispatches after stop | 0 |
| E7 in-flight finish | null |
| E19 stop accepted latency | 0 ms |
| E19 in-flight finish | 379 ms |

### finish() → target-observable latency

| Scenario | ms |
|---|---:|
| E1 | 523.9 |
| E2 | 563.1 |
| E5 | 417.7 |
| E6 | 416.4 |
| E9 | 438.1 |
| E13 | 240.6 |
| E14 | 293.0 |
| E16 | 503.9 |
| E18 | 882.3 |
| E19 | 350.0 |

## The single commit invariant

The gate now implements one admission critical section:

1. Preparation performs all waits/resolves with no target input.
2. One final observation is taken after preparation, then the admission lock is
   entered and it is accepted only if it is still the latest generation for the
   live owner; otherwise the commit aborts.
3. Inside admission (never waiting on main): the action is reclassified from
   that observation (safe and sensitive), target/effect identity is verified,
   the injection point/IME key is rebound from the same observation, live
   task+epoch, Stop and monotonic expiry are checked, and the physical event is
   enqueued.
4. The admission lock is released before waiting for the gesture acknowledgement.
   Stop publishes its latch immediately and waits only for an enqueue already in
   the critical section; repeated `stop()` waits for the first completion.

## Per-finding closure

1. **P0 non-sensitive commit revalidation / TapAt hit semantics.**
   `ApprovalEngine.dispatchWithoutApproval` now supplies both a re-observe
   callback and a pure `finalCheck`; the gate calls the final check inside
   admission and cancels if the fresh observation shows sensitivity or a lost
   target. G36/E17 relabel the same control from “继续” to “发送” at the barrier
   and inject nothing. TapAt now selects the deepest/smallest **actionable** hit
   and ignores unrelated enclosing labels; G31b passes an icon under a “会话”
   ancestor and still requires approval. Mutations `nullRevalidateForSafe` and
   `anyHitLabelMakesSafe` are caught.
2. **P1 prepared geometry/IME binding.**
   `Observation` now carries the current IME action key; prepared coordinates are
   rebound from the final observation inside admission. Tap geometry must still
   contain the prepared intent point (moved controls abort), TapAt must resolve
   to the same actionable hit, and IME commit uses the final observation's key.
   G38/E18 move Send and place a different control at the old center with zero
   wrong-control events. Mutation `cachedPrepCoordinates` is caught.
3. **P1 stop deadlock and linearization.**
   The commit lock no longer covers observation, rebind, final classification or
   the gesture-ack wait. Stop publishes the latch first, then waits only for the
   tiny enqueue critical section; repeated stop shares one completion. G39 uses a
   real single-thread looper with Stop queued ahead of the final observation and
   returns within the 500 ms bound; G40 stops on main while the gesture ack is
   pending and ends Unknown/NeedsReconcile without a false missing-ack. E19
   accepts Stop on main during the commit barrier in 0 ms and injects nothing.
   Mutation `waitUnderCommitLock` is caught.
4. **P1 live owner at commit.**
   The gate compares the approval against a live `(taskId, epoch)` callback
   inside admission; `restartTask` takes the same admission lock. G37 restarts
   the task during preparation and is rejected with zero input; E17/E18/E19 all
   run against the live owner. Mutation `capturedEpoch` is caught.
5. **Codex #6 (UI touch region/interception).** Not touched, as instructed.

## Notes

- The Android observation backend now publishes `imeKey` and an incarnation id;
  generations are only compared within one incarnation.
- E2's plan focuses the input with a separate guarded non-sensitive tap before
  the IME approval; it is not part of the sensitive physical send count.
- The E2E harness still asserts terminal journal outcomes, task-scoped flow-end,
  CLEAR receipts, sent identity, physical counts, and published capsule coords.
- No oracle entry appeared ambiguous or impossible.

## Rerun

`./m0c/e2e/run.sh --serial <emulator-port> --avd <avd>` builds, installs, runs
E1–E19 (E10 last), writes `m0c/e2e/last-results.json`, clears the PIN, disables
accessibility and kills the owned emulator. `--keep-running` / `--only <id>` are
available for debugging.
