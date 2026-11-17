# T5-fix6c — ⑤ unified flight cleanup, ⑥ id-scoped gesture waits

## ⑤ DispatchGate flight slot

Mechanism:
- `m0c-core/.../DispatchGate.kt:188` `permitHeld` declared before the held region.
- A single outer `try/finally` spans acquire, refusal branches, finalCheck/rebind,
  commit and await completion; the only release site is
  `DispatchGate.kt:378-383` (`if (permitHeld) serviceFlight.release(permitId)`).
- Removed the inner await-result release and the per-branch releases; commit
  exceptions still return `UNKNOWN / commit_exception` with `NeedsOwner` semantics.

Tests:
- `R5ContractTest.k16_commit_exception_releases_service_flight_slot` (commit throws).
- `R5ContractTest.k19_rebind_exception_releases_service_flight_slot` (rebind throws).
- RED on pre-fix `DispatchGate`:
```text
R5ContractTest > k19_rebind_exception_releases_service_flight_slot() FAILED
```
- GREEN after fix: `BUILD SUCCESSFUL`, K19 passes.

## ⑥ Gesture completion registry

Mechanism:
- `m0c-core/.../GestureCompletionRegistry.kt:23-30`: `completed(id)` returns
  immediately for a non-current id; it does not touch the current latch.
- `:32-39`: `cancelled(id)` also checks id before `countDown`.
- `M0cService.kt:542-553`: callbacks pass the `gestureId` captured at dispatch.
- `M0cService.kt:572`: `awaitGesture(kind, gestureId)` uses the id captured by
  that `InputCommit`, not a global `currentId()` read at await time.

Tests:
- `R5ContractTest.k20_old_gesture_completion_cannot_wake_new_waiter`
- `R5ContractTest.k21_cancelled_wrong_id_does_not_wake_current_waiter`
- RED with the pre-fix registry:
```text
R5ContractTest > k20_old_gesture_completion_cannot_wake_new_waiter() FAILED
        at ...R5ContractTest.k20…(R5ContractTest.kt:371)
```
- GREEN after fix: all tests pass.

## Verification

- `./gradlew :m0c-core:test --offline`: **99 tests, 0 failures**.
- R5 Android on own `emulator-5556` (animations ON): **8/8**:
  A06, A01, A10, A05, A02, A03, A04, A07 all pass.
- 5554/5560 untouched during this task.

No commits.
