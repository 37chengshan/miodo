# CI-DEFLAKE — appui 两个 CI flake 的根因与修复

Branch `fix/ci-deflake` from `d58a650e` (the commit CI first ran on). Two failures reported on `ubuntu-latest`,
both reproducible here only under CPU starvation.

## 1. `PlanAppPinningTest > aBusySessionQueuesThePlanWithItsApp`

**Symptom.** `NoSuchElementException` at the `single()` on `session.queued.value` — "the plan was queued" was
false from the reader's point of view, one dispatch after it had actually been queued.

**Root cause — product code, not the test.** `EngineSession.queued` was a mirror kept by a collector on the
session's scope:

```kotlin
override val queued = MutableStateFlow(followUps.changes.value.filter { … })
    .also { shown -> scope.launch { followUps.changes.collect { shown.value = … } } }
```

The store (`FollowUpQueue._changes`) is updated synchronously by `add`, but the public flow lagged by one
coroutine dispatch. `TriggerHost.startScheduled` enqueues and returns `true` in that same call, so a caller that
reads `queued` right after — the plans page, or this test — races the collector. On a 2-core CI box under load the
collector runs late; on this machine it usually wins. That also explains the "passed on the second try" report.

**Fix.** The mirror is no longer asynchronous-only. `publishQueued(...)` is called on the enqueuing thread from
every mutation (`startScheduled`, `enqueue`, `cancelQueued`, `clearQueue`, `drainQueue`'s claim/remove, and the two
carry-over points), with the collector kept as a safety net for writes outside this instance.

**Regression test.** `PlanAppPinningTest.aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken` reads
`session.queued.value` with **no settle and no sleep**. Reverting the synchronous publish makes it fail at that
line, and makes the original `aBusySessionQueuesThePlanWithItsApp` fail again with the same
`NoSuchElementException` CI reported.

## 2. `RealCallControllerTest > aNewApprovalAfterADecisionCanBeDecidedAgain`

**Symptom.** `AssertionError("no confirm window opened")` at `awaitWindow`, twice in a row on CI.

**Root cause — two layers.**

1. **Product: a button press never ended the question.** `VoiceConversation.speakAndAwaitConfirm` opens a window
   and waits for a phrase *or* its budget. `RealCallController.answer` — the path a **tap** takes — consumed the
   decision and left the conversation's window open, so `ask()` sat in `awaitConfirm` for the rest of the 3 s
   budget. For that whole time the panel stayed on the card and the round stayed active. Mute already knew this and
   called `closeConfirmWindow()`; the button path did not. Fixed by closing the window in `answer`.
2. **Test: the budget was wall-clock.** `confirmTimeoutMs = 3_000` with the default clock meant a starved test
   thread could lose the window before its first poll — a property of the machine, not of the code.

**Fix.** Product: `answer()` now calls `conversation.closeConfirmWindow()`, so a tap ends the round the same way a
phrase does. Test: this file injects a frozen clock (`testClock`), so a window closes only if a test advances it.
The two suites that are *about* expiry (`ChainFix1Test`, `VoiceConversationTest`) inject their own clocks and are
unaffected.

**Regression test.** `RealCallControllerTest.aButtonPressEndsTheConversationsWindowToo` asserts
`conversation.confirmWindow() == 0L` right after `deny()` — a field read, not elapsed time. Reverting the product
fix makes it fail, and makes the original flaky test fail at the panel assertion when the clock is frozen.

## Evidence

- `before/` — the loop run on unmodified `d58a650e` (see `results.md` for the numbers and which runs were
  confounded by a concurrent build in the same worktree).
- `after/` — the same loop on this branch, serial with `--max-workers=1`, plus a CPU burner saturating the box.
- `mutation-*.log` — the two mutations that prove each regression test catches its defect.

## Note on the runs

A parallel Gradle build in the *same worktree* (started while the first loop was running) produced
`NoSuchFileException: in-progress-results-generic.bin` and `EOFException` in some iterations. Those are build
directory collisions, not test results; the final run is serial and exclusive, and its log is the one that counts.
