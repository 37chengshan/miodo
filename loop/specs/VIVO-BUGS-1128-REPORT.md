# VIVO-BUGS follow-up — H9, H2, C5 report

Branch `37chengshan/selfcheck` (from `0e3803ba`), not pushed. This file is committed with the work.

## 1. H9 — after `engine-ended`, a new sentence starts a new task

**Rule now:** a sentence during an answer-capable owner wait is the answer; a sentence after the task row ended is
a new task; only a run that is **actually working** queues. An older queue entry is not a reason to queue one more.

Changes:

- `agent/.../queue/QueueIntake.kt:84` — `decide(working = ...)`; the `pendingAhead` arm is gone. `QueueReason` now
  has only `Busy`.
- `QueueIntake.runWorking(state, plannerActive, loopActive)` at `QueueIntake.kt:107` — the task row's `endedAt` is
  the authoritative ending. A finished row is not working even if `AgentUiState.thinking` was left on; a live
  planner job after it **is** working (the next send is planning); a loop still unwinding after the row ended is not.
- `EngineSession.runWorkingForQueue()` at `EngineSession.kt:1479` is the one input to `sendInternal`'s decision
  (`EngineSession.kt:2035`), so the rule and the session cannot drift.
- `EngineSession`'s legacy `agent-flow` ending now sets `thinking = false` (`EngineSession.kt:6069`), the root cause
  of the stale `busy` after `engine-ended`.

Red before: with `runWorking` temporarily restored to `state.busy`, `QueueIntakeTest.anEndedTaskWithLeftoverThinkingStartsInsteadOfQueueing`
failed (`EXIT=1`). After the fix it passes, as do the planning-job, handoff-card and approval-wait controls.

## 2. H2 / C2 — mute-failure sentence at most once per app

`MuteNoticeBook` was **global** (one key for the install, explicitly “once for the whole app”), not per app. It is now
per app and persisted as one key per package:

- `MuteNoticeBook.firstTime(app)` / `told(app)` / `forget(app)` (`MuteNoticeBook.kt:26-33`); key is
  `mute_failure_reported_once:<pkg>` (`MuteNoticeBook.kt:36,40`). The app prefs file survives tasks and process
  restarts; a store that cannot write fails closed for that app.
- `EngineSession.muteNoticeOnce(pkg)` (`EngineSession.kt:484`) is called with the mute callback's real `pkg`
  (`EngineSession.kt:3296`). `sayNotice(text, app)` (`EngineSession.kt:504`) uses `dedupeKey = "mute:<pkg>"`.
- `onceNotices` is now keyed by `kind + dedupeKey` (`EngineSession.kt:1852,1902`), so the process-local “once”
  half is per app too, not per `SessionNoticeKind`. The persisted book remains the authority across runs.
- `SessionNotice` / `SessionNoticeKind.MUTE_NOT_WORKED` comments updated; the old “whole app, ever” decision is
  replaced by tt's 11-28 per-app requirement.

Red before: with `firstTime` temporarily restored to the old single global key,
`MuteNoticeBookTest.aSecondAppGetsItsOwnSentence` failed (`EXIT=1`). The per-app test then passed.

Device note: this fixes the **frequency**, not the vivo mute channel. If `MuteOutcome` is still
`OriginalUnknown/Unparsable`, the app still cannot mute; it now says so once per app. The device log keeps every
attempt.

## 3. C5 — where the “only M0 Inbox” allow-list lives, and the Mika path

### The old scripted allow-list

`agent/src/main/java/dev/pocketagent/agent/AgentLogic.kt:37`:

```kotlin
fun mayRunScriptedScenario(pkg: String): Boolean = pkg == "dev.pocketagent.m0target"
```

and the bundled-inbox overload at `AgentLogic.kt:50-51`, `scriptedLaunchComponent` at `AgentLogic.kt:60-66`,
`scriptedRefusal` at `AgentLogic.kt:72`. These are the historical M1-send actor's allow-list: only the standalone
M0 Inbox, or the bundled inbox when the build co-hosts it. In this head they have **no production caller**
(`grep` finds only `AgentLogic.kt` and `ScriptedScenarioResolutionTest`) — the sentence is dead in the current
session.

The current `EngineSession` app check is `AgentLogic.supportsPackage` (`AgentLogic.kt:27`), which returns true for
any non-blank package; the `UnsupportedPkg` branch at `EngineSession.kt:2232` therefore cannot fire for WeChat.
`AppBlocklist` deliberately **does not** contain WeChat (`m0c-core/.../AppBlocklist.kt:13`).

### The Mika path does not use it

The Mika factory passes the plan's own package:

- `EngineSession.kt:3120` — `pkg = plan.pkg` in `MikaRun.Options`;
- `agent/.../mika/MikaRun.kt:70` — the run's `pkg`;
- `agent/.../display/AllowedPackages.kt:51` — the run target is always the first allowed package;
- `AllowedPackages.kt:58-65` refuses only launcher/SystemUI/IME/own/blocklisted packages;
- `agent/.../LaunchTarget.kt:42-49` checks only blocklist, installed, launcher.

So the Mika / general display path can operate WeChat. The **release build still defaults `EngineChoice.Old`**
(`EngineSession.kt:350`); that old path is the general display loop, not the scripted inbox actor.

### The current send-side gate is conversation proof, not an app list

`EngineSession.kt:388-407` builds the send guard with `ConversationReader.byEvidence { it.chatEvidence }`,
`requireProvenConversation = true`. `DraftSendGuard.onApprovalSnapshot` (`crossapp/SendDrafts.kt:470-483`) refuses
`ConversationRead.Unreadable` / `Ambiguous`; `SendEvidence.verifyDraft` (`crossapp/SendEvidence.kt:213-229`) re-checks
the route at the tap. `chatEvidence` is produced only for `trustedChat` whose root package is this app or the
standalone M0 Inbox (`m0c-lib/.../M0cService.kt:886-887,948-953`); WeChat has no such evidence.

Therefore a WeChat **send** would currently be refused as an unreadable conversation, not because “only M0 Inbox
can be operated”. `LaunchTarget` and the blocklist allow WeChat; the send guard does not have a WeChat route.

**What tt would need to approve:** first, a WeChat run through the general/Mika display loop (already allowed
without an app-list change). For the send itself, either (a) add a WeChat conversation-evidence adapter (a route
and outgoing-bubble direction, the same contract `ConversationReader`/`BubbleReader` use for the Inbox), or
(b) explicitly relax `requireProvenConversation` / the send evidence policy for WeChat. Both are policy decisions;
no code was changed for C5.

## Verification

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew \
  :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest \
  -Pmiodo.unseeded --offline
```

`BUILD SUCCESSFUL`, `EXIT=0`: m0c-core 748, m0c-lib 414, agent 2217, appui 752 tests; 0 failures, 0 errors.
Targeted: `QueueIntakeTest` 17, `QueueIntakeWiringTest` 6, `MuteNoticeBookTest` 6, all green. The two red-before
runs and their mutations are recorded above.

## What only a device can prove

- On the vivo, send a sentence after `engine-ended`: it starts a new task, not a queued line. Ask a model
  question, then type the answer: the run resumes instead of the answer waiting in the queue. Send during an
  actual working run: it queues.
- The mute channel still fails on vivo: `mute outcome=OriginalUnknown` should produce one sentence per app, then
  silence for that app across tasks; a second app gets its own first sentence.
- WeChat: it opens under the general/Mika loop; a send is refused for missing conversation evidence until tt
  approves the adapter/policy. This is not testable without the phone and a real WeChat screen.
