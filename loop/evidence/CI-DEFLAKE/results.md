# CI-DEFLAKE results

Branch `fix/ci-deflake` from `d58a650e`. Root causes and fixes: `root-cause.md`.

## The two flaky tests, before the fix

First loop on unmodified `d58a650e`, 20 iterations, `--max-workers=1`, CPU burners saturating the box:

```
PASS=18 FAIL=2   (runs 19-20 reported FAIL)
```

Those two "failures" were a compile error from an edit landing mid-loop (`Variable 'queuedFlow' must be
initialized`), not test failures — recorded here so the number is not read as a clean flake reproduction. The flake
itself was reproduced separately and is documented in `root-cause.md`: with the synchronous publish removed, the
original `aBusySessionQueuesThePlanWithItsApp` fails with CI's own `NoSuchElementException`, and with the button
fix reverted `aButtonPressEndsTheConversationsWindowToo` fails.

## After the fix

20 iterations, serial (`--max-workers=1 -Dorg.gradle.workers.max=1`), CPU burners on (8 busy loops, machine load
average 163 at the end — far above a 2-vCPU GitHub runner):

```
RESULT PASS=20 FAIL=0 elapsed=1401s load=163.82 163.77 163.59
```

Per-iteration logs: `after/run-NN.log`.

## Tests added

| Test | Defect it pins |
| --- | --- |
| `PlanAppPinningTest.aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken` | `queued` lagging the queue store by a dispatch |
| `RealCallControllerTest.aButtonPressEndsTheConversationsWindowToo` | a tap not closing the conversation's confirm window |

Both read a plain field with no sleep, so neither can pass because the machine was fast.

## Mutation verification

| Mutation | Result |
| --- | --- |
| Remove `publishQueued` from `startScheduled` | `aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken` and the original `aBusySessionQueuesThePlanWithItsApp` both FAIL |
| Remove `conversation.closeConfirmWindow()` from `answer` | `aButtonPressEndsTheConversationsWindowToo` FAILS, and `theMicrophoneIsClosedWhileVerifyingAndReopensAfterwards` FAILS |

## Caveat about concurrent builds

A second Gradle build in the same worktree during the first loop produced
`NoSuchFileException: in-progress-results-generic.bin` and `EOFException` in several iterations. Those are two
builds sharing `build/`, not test outcomes. The final run is exclusive and serial; its logs are `after/`.
