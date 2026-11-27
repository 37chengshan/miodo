# F4 — 任务卡、ask、审批卡

Branch `f4-ui` from `fb72347c` (F3). Files: `appui/.../ui/{Chat,TaskCard,OwnerCard,TaskRunProjection}.kt` and the
two string files. `TaskNotifier` and `Setup` are F6a's and were not touched.

## What was built

| File | Content |
| --- | --- |
| `TaskRunProjection.kt` (new) | `RunUiEvent` (the producer contract), `TaskRunCard`, the pure `fold`, expiry predicates, `TaskRunCommand`, `TaskRunLedger` (the one place a command is accepted or refused). |
| `TaskCard.kt` | The card draws from the projection when one is fed: plan first, then the collapsible thought stream, then every tool call with one of four outcomes. `projectedState` decides the card's tone, so an approval waits even while the loop is running. With no projection the card is exactly as before. |
| `OwnerCard.kt` | `ApprovalAskCard` — its own card, with action/app/target/effect, a countdown, allow-once / don't-allow / cancel. `ModelAnswerChoices` gained `enabled`, so a closed question's pills stay readable but inert. |
| `Chat.kt` | Optional `runProjection` param: cards per task row, pills bound to the asking bubble (row id **and** exact text), the approval card above the owner strip. Every existing caller passes nothing and is unchanged. |
| `loop/specs/F4-EVENTS.md` (new) | The contract F5 maps Mika's `RunEvent` / `TaskProgress` onto. |

## Test results

`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest :agent:testDebugUnitTest -Pmiodo.unseeded --offline`

See `gradle.txt` for the captured output.

| Suite | Result |
| --- | --- |
| `appui`, new F4 tests | 33 tests in 3 classes, 0 failures |
| `appui`, whole module | 531 tests, 0 failures |
| `agent` | 1658 tests, 0 failures |

`BUILD SUCCESSFUL in 2m 36s`, offline, `-Pmiodo.unseeded`.

## UI01 / ASK01 assertions

| Case | Assertion | Test |
| --- | --- | --- |
| UI01 plan first | The plan leads and keeps its order; a step advance never rebuilds it | `TaskRunProjectionTest.thePlanIsFirstAndCarriesItsOwnStepStates`, `RunUiCopyTest.thePlanComesFirstAndKeepsItsOrder` |
| UI01 thinking | One open thought grows in place; a finished one stays readable; the next is new | `TaskRunProjectionTest.aThoughtStreamsInPlaceAndClosesWhenDone` |
| UI01 tools | A result updates its call; an unknown call is dropped; four outcomes, four sentences | `TaskRunProjectionTest.aToolOutcomeLandsOnItsOwnCallNotBesideIt`, `…theThreeOutcomesStayDistinct`, `RunUiCopyTest.theThreeOutcomesAreThreeDifferentSentences` |
| UI01 reduced motion | Handled by the existing `ThoughtRow` fold, which already opens when the system asks for reduced motion | (existing gate tests) |
| UI01 dark + zh/en | Colours come from `Tint`; every new string exists in `values/` and `values-en/` | `RunUiCopyTest`, resource merge |
| ASK01 one bubble | Pills attach only to the row whose id **and** text match the question | `TaskRunProjectionTest.aQuestionIsItsOwnPhaseAndReplacesAnyApproval` |
| ASK01 same run | An answer for another run is refused | `TaskRunLedgerTest.anAnswerForAnotherRunIsRefused` |
| ASK01 once | A second answer for the same request does nothing | `TaskRunLedgerTest.aSecondAnswerForTheSameRequestDoesNothing` |
| ASK01 expired/late | An expired question or approval is refused | `TaskRunProjectionTest.anExpiredQuestionIsNotAnswerable`, `…anExpiredApprovalIsNotDecidable`, `TaskRunLedgerTest.aLateAnswerAfterTheDeadlineDoesNothing` |
| ASK01 failed hand-off | A refused dispatch does not burn the question | `TaskRunLedgerTest.aFailedHandOffDoesNotBurnTheQuestion` |
| Approval ≠ question | The two are separate channels and separate phases | `TaskRunLedgerTest.aQuestionAndAnApprovalAreNotTheSameChannel`, `TaskRunProjectionTest.aQuestionIsItsOwnPhaseAndReplacesAnyApproval` |

## Mutation verification

Each mutation was applied to production code, the named suite run, the file restored.

| Mutation | Caught by |
| --- | --- |
| A tool result appends instead of updating its call | `TaskRunProjectionTest` (2 tests) |
| Expiry ignored (`answerable` always true) | `TaskRunProjectionTest.anExpiredQuestionIsNotAnswerable` |
| Event ordering ignored (an old `seq` rewinds) | `TaskRunProjectionTest.anOlderSequenceIsDroppedSoAReconnectCannotRewind` |
| A second answer is accepted | `TaskRunLedgerTest.aSecondAnswerForTheSameRequestDoesNothing` |
| `Uncertain` renders as `Committed` | `RunUiCopyTest.theThreeOutcomesAreThreeDifferentSentences` |
| Another run's event is accepted | `TaskRunProjectionTest.anEventFromAnotherRunIsIgnored` |
| A failed hand-off burns the request | `TaskRunLedgerTest.aFailedHandOffDoesNotBurnTheQuestion` |

## Not done here (by design)

- **No producer yet.** `TaskRunLedger.publish` is the only input, and nothing in the app calls it: F5 owns the loop, so
  it also owns the subscription that turns Mika's events into these. That is why `ChatPage`'s parameter is optional.
- **No notification, no setup.** `TaskNotifier` and `Setup` are F6a's.
- **No layout change for the ask bubble.** The pills reuse `ModelAnswerChoices`; the bubble itself is the existing
  assistant row, because "the model's own words in one bubble" is already true of it.
