# F4 event contract — what the task card, the ask card and the approval card consume

F4 renders runs from one typed event stream and knows nothing about the loop that produces it. F5 maps Mika's
`RunEvent` / `TaskProgress` onto these types; nothing in `appui/.../ui/` needs to change when it does.

Source: `appui/src/main/java/dev/pocketagent/appui/ui/TaskRunProjection.kt`.

## Why it is a separate contract

The device run (`loop/evidence/2026-11-27-jd-m6mini/`) showed the cost of the card reading whatever fields the row
happened to carry: the plan and the goal were dropped before the loop ran, a tool error arrived as prose, and no row
could say whether a send had been committed or was still unconfirmed. A producer-shaped contract with one timeline per
run is what makes those visible instead of inferred.

## The events

Every event carries `runId` (which run it belongs to), `seq` (monotonic within the run — the projection drops anything
not newer, so a reconnect cannot rewind) and `atMs` (wall clock for the card's own clock).

| Event | Fields | Rendered as |
| --- | --- | --- |
| `Started` | `title`, `app`, `plan`, `taskRowId` | The plan, first on the card, with every step `Pending`. `taskRowId` binds the card to its conversation row. |
| `Step` | `index`, `state` | One plan step's state. `index` outside the plan is dropped, never invented. |
| `Thought` | `text` (whole thought so far), `done` | The collapsible thought stream. One open thought that grows; a `done` one stays readable. |
| `ToolCall` | `callId`, `name`, `summary`, `outcome` | One line per call. A result **updates** the call with that id; a result for an unknown id is dropped. |
| `Question` | `requestId`, `prompt`, `options`, `askerRowId`, `modelWords`, `expiresAtMs?` | Phase `Question`. Pills under the bubble whose id **and** exact text match `askerRowId`/`modelWords`. |
| `Approval` | `requestId`, `action`, `app`, `target?`, `effect?`, `expiresAtMs?` | Phase `Takeover`: the approval card, with a countdown and two answers. |
| `Held` | `why`, `resumable` | Phase `Held`. |
| `Ended` | `result`, `reason?`, `answer?` | Phase `Result`. Clears any pending question or approval — a finished run waits for nobody. |

`ToolOutcome` has four values and they are not interchangeable: `Committed` (happened and was observed), `Uncertain`
(sent, needs checking — must never read as done), `Refused` (nothing was sent), `Running`.

## Commands

The card only ever asks for three things, each naming the request it answers so a stale tap cannot act:

| Command | Accepted when |
| --- | --- |
| `Answer(key, text)` | `key.requestId` is the card's open question **and** it has not expired **and** this request has not already been answered. |
| `Decide(key, allow)` | `key.requestId` is the card's open approval, unexpired, undecided. `allow = false` is a refusal and reaches the run as one. |
| `Cancel(runId)` | Always forwarded. |

A command whose hand-off returns false does **not** burn the request: nothing was sent, so the owner may try again.

## Mapping to Mika (F5's job)

| Mika | Here |
| --- | --- |
| `RunEvent.TaskStarted(goal, model)` | `Started(title = goal, app = …, plan = …, taskRowId = …)` |
| `TaskState.Running/...` step advances, `TaskProgress` | `Step(index, state)` |
| `RunEvent.ModelReply` reasoning / streamed thought | `Thought(text, done)` |
| `RunEvent.ToolResult(step, tool, resultJson, callId)` | `ToolCall(callId, name, summary, outcome)` — outcome from `ok`/`changed`/`guard`, never from the model's text |
| `RunEvent.State("waiting_input")` + `Outcome.Input(prompt, options)` | `Question(requestId = waitId, prompt, options, askerRowId, modelWords)` |
| `Outcome.Confirm` / `RunEvent.Confirmation` | `Approval(requestId, action, app, target, effect, expiresAtMs)` |
| `TaskState.WaitingTakeover` | `Approval` when a decision is wanted, `Held` when it is only a lock/absence |
| `RunEvent.TaskEnded(outcome, answerOrReason)` | `Ended(result, reason, answer)` |

## Rules the projection enforces (and the tests that pin them)

| Rule | Test |
| --- | --- |
| One timeline per run; another run's event is ignored | `TaskRunProjectionTest.anEventFromAnotherRunIsIgnored` |
| An older `seq` cannot rewind a step | `TaskRunProjectionTest.anOlderSequenceIsDroppedSoAReconnectCannotRewind` |
| The plan leads and never changes | `TaskRunProjectionTest.thePlanIsFirstAndCarriesItsOwnStepStates` |
| A step index outside the plan is dropped | `TaskRunProjectionTest.anIndexOutsideThePlanIsDroppedRatherThanInventingAStep` |
| A result lands on its call, an unknown one is dropped | `TaskRunProjectionTest.aToolOutcomeLandsOnItsOwnCallNotBesideIt` |
| The three outcomes stay distinct | `TaskRunProjectionTest.theThreeOutcomesStayDistinct`, `RunUiCopyTest.theThreeOutcomesAreThreeDifferentSentences` |
| A question is not a takeover and vice versa | `TaskRunProjectionTest.aQuestionIsItsOwnPhaseAndReplacesAnyApproval` |
| A finished run waits for nobody | `TaskRunProjectionTest.anEndedRunIsAResultAndWaitsForNobody` |
| An expired question/approval is not answerable | `TaskRunProjectionTest.anExpiredQuestionIsNotAnswerable`, `…anExpiredApprovalIsNotDecidable` |
| A command is accepted once | `TaskRunLedgerTest.aSecondAnswerForTheSameRequestDoesNothing`, `…anApprovalIsDecidedOnceAndANoIsCarriedAsANo` |
| A command for another run is refused | `TaskRunLedgerTest.anAnswerForAnotherRunIsRefused` |
| A failed hand-off does not burn the request | `TaskRunLedgerTest.aFailedHandOffDoesNotBurnTheQuestion` |
| Question and approval are different channels | `TaskRunLedgerTest.aQuestionAndAnApprovalAreNotTheSameChannel` |
| With no projection the card is unchanged | `RunUiCopyTest.withNoProjectionTheRowIsUnchanged` |
