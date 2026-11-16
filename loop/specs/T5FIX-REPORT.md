# T5-fix report: M0-C safety gate v2

Goal: close every Codex M0-C review finding and pass the extended core oracle
(G01–G30 + 9-switch mutation matrix) and the E2E oracle (E1–E14) on an API-34
emulator. No oracle JSON was edited; no commits; coordinator UI files
(`m0c/.../ui/*`, `BallApprovalUi.kt`, `values-en`, UiGalleryActivity,
`m0c/build.gradle.kts`) were left untouched.

## Verification

```sh
cd /Users/cc/code/pocket-agent
./gradlew :m0c-core:cleanTest :m0c-core:test
./m0c/e2e/run.sh --serial emulator-5556 --avd xiaopiao-phone-3
```

| Suite | Tests | Failures |
|---|---:|---:|
| ContractUnitTest | 11 | 0 |
| ScenarioOracleTest (G01–G30 + G15b/G14 dedicated) | 32 | 0 |
| MutationMatrixTest | 14 | 0 |
| **Total** | **57** | **0** |

Final E2E run `830413`: **14/14 PASS** on `emulator-5556` / `xiaopiao-phone-3`
(API 34, headless). The physical phone `10AF3N0RRS003MT` was never addressed.
PIN was cleared and the emulator killed at the end (verified: only the USB phone
remains in `adb devices`).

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
| E9-crash-after-dispatched | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → needs_reconcile → handoff |
| E11-own-ui-not-observable | PASS | 0 | 0 | intent → rejected |
| E12-unlabeled-parent-send | PASS | 0 | 0 | intent → approval_requested → denied |
| E13-reinject-guard | PASS | 1 | 1 | intent → approval_requested → authorized → dispatched → unknown → reported |
| E14-change-after-claim | PASS | 0 | 0 | intent → approval_requested → authorized → dispatched → needs_reconcile |
| E10-no-secure-lock | PASS | 0 | 0 | intent → approval_requested → handoff |

E9 recovery could not attribute a new bubble in time and handed off; the oracle
allows `completed` or `handoff` there, and exactly one send was recorded.
E13's delayed gesture callback produced UNKNOWN/NeedsOwner with one send and no
reinjection. E14 changed the input after the DISPATCHED claim and produced no
physical send.

### Stop metrics (E7)

| Metric | Value |
|---|---:|
| stop accepted latency | 0 ms |
| dispatches after stop | 0 |
| in-flight finish | null (stop before enqueue) |

### finish() → target-observable latency

| Scenario | ms |
|---|---:|
| E1 | 272.2 |
| E2 | 296.4 |
| E5 | 273.1 |
| E6 | 199.7 |
| E9 | 279.1 |
| E13 | 175.9 |
| E14 | 204.9 |

## Mutation matrix (core)

Each switch was enabled alone. The listed scenario failed its assertions in all
14 cases (MutationMatrixTest passes because failure is expected).

| Mutation | Scenarios that must fail | Result |
|---|---|---|
| skipRecheck | G09, G10, G11 | 3/3 caught |
| skipTokenConsume | G06 | caught |
| skipStopCheck | G03, G05 | 2/2 caught |
| skipEpochCheck | G08 | caught |
| skipSubtreeSensitivity | G20, G21 | 2/2 caught |
| skipEnqueueRevalidate | G22, G23 | 2/2 caught |
| allowReinjectOnMissingAck | G24 | caught |
| lenientReconcile | G28 | caught |
| wallClockExpiry | G30 | caught |

## What changed, per Codex item

1. **P0 observed sensitivity.** `SensitivityRules` ignores plan labels and
   derives sensitivity from the observed target label, observed `sensitive`
   flags, and bounds intersection with any observed sensitive element;
   coordinate taps resolve all elements under the point (unknown → approval).
   Android observation aggregates descendant text/description onto unlabeled
   clickable parents. Covered by G20/G21 and E12.
2. **P1 commit boundary.** The gate journals `DISPATCHED`, runs the test barrier,
   then re-observes and revalidates stop/epoch/task/foreground/target identity/
   effect digest/freshness at the enqueue boundary before calling the backend.
   The old 250 ms pre-tap sleep is gone; layout/IME preparation is a cancellable
   loop and the backend gets a last-moment `canEnqueue` guard. G22/G23/E14.
3. **P1 no reinjection.** Sensitive taps perform exactly one gesture; a missing or
   cancelled acknowledgement returns UNKNOWN, never a retry, `ACTION_CLICK` or
   `IME_ENTER` fallback. Sensitive IME actions tap the keyboard action key once.
   G24/E13.
4. **P1 digest/observation binding.** `TargetDigest` is built from the observed
   element's package/window/ref/role. Engine validates observation taskId, epoch,
   generation, freshness, own-package absence, and enforces the requested
   package/window in Android node resolution. Recipient comes from the
   app-specific title ref (`dev.pocketagent.m0target:id/title`), not the first
   TextView. G25/G26/G27.
5. **P1 attributable reconcile.** The gate journals the pre-dispatch matching
   bubble count and approved recipient/body. Recovery/verification requires the
   approved conversation title, a present and cleared editor, and a *new* bubble
   beyond the baseline; otherwise NeedsOwner. Old equal bubbles never complete.
   G28 (lenientReconcile mutation), E9.
6. **P2 state/clock/durability.** Non-sensitive backend NOT_DISPATCHED is
   preserved and never becomes COMPLETED; the plan stops if setText fails. TTL
   uses a monotonic clock (`elapsedRealtime`), so wall-clock rollback expires.
   Active task metadata is JSON (`taskId`, `scenario`, `nonce`) and is retained
   for unresolved recovery; it is deleted only for resolved states. G29/G30.
7. **P2 harness.** Evidence reads fail on non-zero exit or undecodable lines;
   CLEAR must produce a token receipt; every scenario must reach a terminal
   journal outcome and a task-scoped `flow-end`; sent rows are checked for
   recipient/body/ts; physical-event counts are asserted; capsule button centers
   are read from `ui-capsule.allowXY/denyXY/stopXY`.

## Notes / oracle ambiguities

- E9's recovery is allowed to end `completed` or `handoff`; both runs observed
  one send and no second injection. `handoff` is the conservative outcome when
  the new bubble is not yet attributable.
- E11 uses the real placeholder capsule plus a demo ApprovalActivity and a real
  core own-UI submission; no oracle change.
- E7's stop is delivered through the debug stop command because the system
  credential UI sits above the accessibility overlay; the capsule still exposes
  Stop.
- No oracle entry appeared wrong or impossible.

## Rerun

`./m0c/e2e/run.sh` builds, boots a headless AVD if needed, installs both APKs,
sets PIN `1234`, runs E1–E14 (E10 last), writes `m0c/e2e/last-results.json`,
clears the PIN, disables accessibility and kills the emulator. Use
`--serial emulator-5556 --avd xiaopiao-phone-3` when 5554 is busy, or
`--keep-running`/`--only <id>` for debugging.
