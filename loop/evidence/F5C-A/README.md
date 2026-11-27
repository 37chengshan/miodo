# F5C-A · GateScreenPort speaks Mika's ref contract (items 1, 2, 3, 4 port side)

Branch `37chengshan/f5c-port`, from `dfece7c0`. Commit `20acab96`. Offline, fake model only:
`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :mika-loop-core:test :agent:testDebugUnitTest -Pmiodo.unseeded --offline`.

## The screen every test is built on

Attempt 4's own dump: `agent/src/test/resources/f5c/settings-about-row.xml`, copied byte-for-byte from
`loop/evidence/F7/emu-39030874/vd01/20261127-212957/screen-tree.xml`. Settings, scrolled to the bottom. Its shape is why
the alias layer exists:

- the row that says **"About emulated device"** is a `TextView` with `android:id/title`, **not clickable**, `[189,1929][729,2000]`;
- the thing that opens the page is the `LinearLayout` around it, `clickable=true`, **no id of its own**, `[0,1875][1080,2106]`;
- **ten** elements in the table carry `android:id/title`, one per Settings row — the duplicate the model's ref landed on.

The tests parse the dump and run the collector's two rules on it (`m0c-lib/.../ElementCollect.kt`: keep a node with words
or an action; a clickable wrapper speaks for its children). `ElementCollect` is `internal` to `m0c-lib`, so the walk is
repeated in the test rather than called; `theFixtureIsAttempt4sScreenAndKeepsItsDuplicateTitleIds` asserts the result is
that screen (ten `android:id/title`s with ten distinct labels, the About row at the dump's own box).

## Item 1 — the alias layer, keyed by snapshotId

**Why not `RefStabilizer`.** `mika-loop-core/.../uistate/RefStabilizer.kt` is the upstream numbering and its stale rules
(`snapshot_unknown`, `ref_not_in_snapshot`, `ref_retired`, `element_moved`) are exactly what this task asks for. Its table
is `@eN → port ref *string*`, though, and this port's port refs are the host's — ten rows named `android:id/title`. Turning
it on (`stableRefs = true`) would hand the port a unique `@eN`, and the port would then resolve it with
`elements.firstOrNull { it.ref == ref }` and tap the first titled row on the screen. That is the very bug, with an extra
mapping in front of it. `GateScreenPort` therefore owns the numbering and keeps **the element itself** behind each alias —
same numbering, same rules, identity carried through instead of a string. `stableRefs` stays off for this path.

What the port does:

- `issue(observation)` mints `s<N>` as the snapshot id and `@e1..@eN` over the rows the table will show
  (`shown()` = the same predicate as `UiElement.meaningful`), storing `alias → Element` in a read keyed by `s<N>`.
- `render()` prints those aliases. The host's duplicate refs never reach the model.
- `tapRef` resolves `@eN` **only against the read its snapshotId names, and only if that read is the current one**. An
  older read — the model holding a ref from before a re-read — is `snapshot_stale`; a read the port never issued is
  `snapshot_unknown`; an alias not in the current read is `ref_not_in_observation`. All three are `ActionResult.Failed`
  **before an `ActionRequest` exists**, so the device layer sees nothing. `Args.kt`'s `@eN` check is untouched.
- `peek()` (Mika's "read without registering a number") **re-renders the current read against a fresh observation**: same
  snapshot id, same aliases, matched by identity (package, window, host ref, label, value, box). This is not cosmetic —
  `ScreenSession` peeks before every action and on every effect check, so minting a new id there would make the model's
  observation stale a moment after it was issued and refuse every real tap.
- The advertised frame (`width`/`height`) is the read's own, taken when it was minted. An element that appears in a later
  read keeps its host ref and therefore resolves to nothing.

**The row is a control, not a label.** `tapRef` on any element that is not itself actionable re-runs the point rule at the
element's centre, so `@eN` for the words "About emulated device" submits the clickable `LinearLayout` around it. A tap on
the words is a tap on the row a person would tap.

## Item 2 — point taps

- The loop converts the model's 0–999 grid with `toPx(x, snapshot.width)`; `render` advertises the read's own frame, so a
  point that arrives is in device pixels of **that** read.
- `tapXY(x, y)` hit-tests the bound read: every visible, actionable element whose box contains the point, **smallest area
  wins**, submitted as `ActionParams.Tap` on that element's target (the gate judges a named element, which is what the
  point landed on). `point_not_addressable` is returned **only** when no actionable element contains the point.
- Measured frame: the outermost kept element in attempt 4's dump is the settings scroll container, `[0,349][1080,2337]`, so
  the observation advertises **2337** — the exact number attempt 4's model divided by ("the model divided by 2337 on a
  2400-high screen"). The root `FrameLayout` `[0,0][1080,2400]` has no words, no action and no scroll, and the collector
  drops it; advertising 2400 would be a frame no row of the table lives in.
- `swipe` stays refused, as it was. It is not in this task's acceptance, and turning a refused gesture into a submitted one
  is a widening of what the loop can do on its own.

## Item 3 — back() and pressKey()

Both now go through `submitGlobal`, which is the old loop's global-action path (`DisplayAgentStep.kt:1200-1210,1330-1360`):
`ActionParams.Back` / `ActionParams.Key` with the **window** as target (`ref = ""`, the foreground app's package, window id
and type, the run's display). The window is read fresh, because nothing about it depends on an alias. No readable window is
`no_foreground_window` rather than a guessed package. Same `submitTarget` as everything else: stop latch, ledger, display
binding, journal. `back()` is `ActionParams.Back`, so the gate's `actsOnTheWindow` arm and `BACK` sensitivity rule apply
unchanged.

## Item 4 — the model's call id (port side only)

- `GateScreenPort.currentCallId` is set by the adapter, from a new defaulted hook on Mika's side:
  `ToolDispatcher.onCallId: ((String) -> Unit)? = null`, invoked in `ToolDispatcher.run` next to `ctx.callId = call.id`.
  Defaulted/nullable, so worker B's branch and every existing caller compile unchanged.
- `ActionRequest.toolCallId` **and** `actionId` are that call id; the target ref is gone from both. Two taps on one row are
  two different calls. With no call id the port falls back to its own `a<N>` sequence, which is still unique per action —
  never the ref.
- `RunEvent.ModelReply` gains `toolCallId: String? = null`, filled by `AgentLoop` from the executed call (`calls.action?.id`),
  defaulted so every producer and every replay fixture still parses. That is the field the card half (worker B) pairs by;
  `MikaRun.EventBridge` itself is untouched here.

## Test table

`:agent:testDebugUnitTest --tests dev.pocketagent.agent.mika.MikaRefContractTest` — 15 tests, all green.

| test | what it proves |
| --- | --- |
| `theModelSeesAliasesNeverTheHostsDuplicateRefs` | every row carries `@eN`, aliases unique, and the host data really does repeat `android:id/title` (≥5) |
| `tappingTheAliasOfAboutEmulatedDeviceSubmitsThatRow` | the alias the model saw for "About emulated device" submits the clickable row (`LinearLayout`'s ref, its window, its package, its box), never the `TextView` |
| `aStaleSnapshotIdCommitsNothing` | a ref from a read that is no longer current → `snapshot_stale`, **0** submits |
| `anUnknownSnapshotIdOrAliasCommitsNothing` | `s999` → `snapshot_unknown`; `@e999` → `ref_not_in_observation`; **0** submits, both recorded `NOT_DISPATCHED` |
| `anAliasFromAnotherReadNamesTheOtherReadsRowNotThisOne` | two reads both number `@eN`; naming the first read's alias while looking at the second → `snapshot_stale`, 0 submits |
| `theObservationAdvertisesTheFrameItsCoordinatesAreIn` | `1080 × 2337`, the frame attempt 4's model divided by |
| `aPointTapAtTheRowsCentreHitsTheSameElementAsItsAlias` | row centre in the advertised frame (through `normalize`+`toPx`) → same target ref as the alias |
| `aPointThatSitsOnNothingActionableIsTheOnlyPointRefusal` | a point below the frame → `point_not_addressable`, 0 submits |
| `aPointOnTheWordsOfTheRowIsTheRowToo` | a point on the words resolves to the row, not the words |
| `theSmallestControlWinsNotTheLargestContainer` | a clickable page container under the point is not picked; the row inside it is |
| `backReachesTheGateAsOneBackAction` | one `ActionParams.Back`, target = foreground app + this run's display |
| `backOnAScreenWithNoReadableWindowIsRefusedRatherThanGuessed` | `no_foreground_window`, 0 submits |
| `twoTapsOnOneElementAreTwoDifferentCalls` | same alias tapped twice with `call_1`/`call_2` → two requests carry those ids, distinct actionIds, same target ref |
| `withoutACallIdThePortStillNeverRepeatsOne` | with no call id, two actions still get two distinct keys |
| `theFixtureIsAttempt4sScreenAndKeepsItsDuplicateTitleIds` | the fixture is attempt 4's screen: 10 `android:id/title`s, distinct labels, About row at `[189,1929][729,2000]`, outermost kept box `[0,349][1080,2337]` |

Existing tests updated for the new contract (`Safe01GatePortTest`, `Stop01RunTest`): snapshot id is `s1`, refs are `@eN`,
`tapRef` takes the snapshot it was given, a point with no control under it is the refusal case.

## Mutations (`loop/evidence/F5C-A/mutations.txt`), each run and observed red

| mutation | red |
| --- | --- |
| alias table ignores snapshotId (`lookup` returns `current`) | `aStaleSnapshotIdCommitsNothing`, `anUnknownSnapshotIdOrAliasCommitsNothing`, `anAliasFromAnotherReadNamesTheOtherReadsRowNotThisOne` (3 failed) |
| hit-test picks the largest element (`maxByOrNull`) | `theSmallestControlWinsNotTheLargestContainer` (1 failed) |
| `toolCallId` back to the ref | `twoTapsOnOneElementAreTwoDifferentCalls`, `withoutACallIdThePortStillNeverRepeatsOne` (2 failed) |

## Open risks

- **`peek()` is load-bearing.** It keeps the current read's aliases; if a future producer stops calling `peek` before
  acting and instead calls `snapshot()`, every action will be bound to a read one step older than the tap — correct (the
  model did see it) but it costs one extra read per step. Watch the latency, not the correctness.
- **Identity matching in `peek`.** An element whose label *and* box changed between the issue and the peek loses its alias
  (it is shown under its host ref and refused if named). That is the safe direction, but a ripple animation inside a row
  can do it; the model then gets `ref_not_in_observation` and must re-read.
- **Frame = outermost kept element.** On a screen whose outermost element is smaller than the display (status/nav bars, or
  a dropped root as here), the advertised frame is that element's bottom/right. `toPx` and `normalize` agree inside the
  port because both use the same frame, but a coordinate the model invents past it is refused rather than clamped.
- **`swipe` still refused** (deliberate, out of scope).
- **Item 4's card half is worker B's**: this branch only guarantees the id is in `ActionRequest.toolCallId`/`actionId` and in
  `RunEvent.ModelReply.toolCallId`. Until B pairs on it, `EventBridge` still keys by tool name; nothing here changes two
  same-tool calls from overwriting each other in the card.
- **Items 5–8** (trace turn/attempt, observe-trace, ending reasons, the 15 s timer) are the other worker's and untouched.
- `mika-loop-core` has no compile-time link to `GateScreenPort`; the `onCallId` hook is the only new surface, and it is
  defaulted, so nothing outside the Mika path can see it.
