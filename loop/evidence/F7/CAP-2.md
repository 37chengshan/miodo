# CAP-2 · msg01 passes, the Chrome read-back stops lying, and the owner still answers sends

Branch `37chengshan/cap-1`, base `68fa5c36` (CAP-1's tip). Emulator `emulator-5554`, `main` mode, `--engine mika`,
debug APK seeded with `deepseek-v4.1-flash-eco`.

## 1. msg01 (was 0/3): the recipient confirm is a real, owner-gated, observable action

Three separate holes, fixed in this order (each with a red test first):

| hole | fact | fix |
| --- | --- | --- |
| the field was not an editor | Messages' recipient box is an `MultiAutoCompleteTextView`; `M0cService.roleOf` only mapped class names containing `EditText`, so the collector said `text` and the gate refused the approved Enter with `editor_action_requires_editable_target`. | `ElementRoles.of(className, editable)`: `isEditable` (ACTION_SET_TEXT) wins; `AutoCompleteTextView`/`EditText` class names stay as the late-flag fallback. Pure, tested in `ElementRolesTest`. |
| Enter was a bare key | Mika's `pressKey` submitted `ActionParams.Key`, which the gate refuses by name (`key_submit_needs_field`); the old engine turns the key into an `EditorAction` on the field (`DisplayAgentStep.kt:1349`). | `GateScreenPort.pressKey`: a submitting key binds to the focused editor of the current read, else to the field the last write went into; no field → the same typed refusal. Port tests drive a recipient screen and a no-field screen. |
| there was no effect to approve | a recipient-entry screen has no conversation title/body, so `ObservationFacts.effect` was null and the gate handed off `effect_unobservable` before the owner was asked. | `ObservationFacts.effectFor`: a submitted editor field's own words are the effect (recipient = field text, body empty). `SubmitEffect.proved` accepts a new exact occurrence of the words, a consumed/cleared field, or focus moving to another editor; a send-shaped effect (non-empty body) is never judged this way. `observationProblem` can skip the "target still present" check for exactly this class because the press consumes its field. |

The owner's gate is untouched: an editor action is still classified `IME_SUBMIT`, the authenticator is still asked.
The red test `aRecipientEnterAsksTheOwnerAndOnlyThenDispatches` asserts one approval was requested, the digest
`(5551234, "")`, and that a cancellation dispatches nothing. Mutation check: changing
`SensitivityRules.classify` to return `NONE` for `EditorAction` made **3 tests fail** ("the approval is asked before
any input": expected 1, got 0) before the mutation was reverted.

The device path needed two fixes too:

- `ACTION_SET_TEXT` does not raise the keyboard, so `prepareEditor`'s 6 s wait for the IME action key ended
  `ime_action_unavailable` (msg01 run 2). It now focuses the field with a tap on the element the action already
  names, waits for the IME to appear, and taps the action key.
- Gboard's action key sits at **depth 14** of the IME window; `findImeActionIn`'s depth cap was 12, so the key was
  "not found" while it was on screen and clickable (`ime-node … key_pos_ime_action label=Done clickable=true` at
  depth 14, measured with a debug `ime` command). The cap is now 20, and the Gboard key id is accepted even if the
  a11y tree reports it not-clickable (a coordinate tap does not need ACTION_CLICK).

The harness stands in for the owner: the probe line now reads `WAITING=Approve send=false|true`, and while a
msg01 run waits, the harness approves a `send=false` card through the debug `approve` command (it completes the
request the gate already made) and **denies** a send. A message therefore cannot leave without an answer.

msg01 also proves the draft was **not sent** (`loop/f7/draft-check.py`, wired into the case's verdict and the
manifest's `checks`): the composer must hold the words, or the conversation list must show the saved-draft shape
(snippet `You: 周五见` + timestamp `Draft`), and no `message_text` bubble or SMS-provider row may carry them.

## 2. chr01: the URL bar's text landed, the read-back said it did not

Diagnosis on the device: Chrome's new-tab search box (`com.android.chrome:id/search_box_text`) is *replaced* the
moment it has text — the omnibox becomes a suggestion view (`line_1`/`line_2` rows), and the node the write was
aimed at is gone. `setTextVerified` read `resolveNode(target) ?: fallback` and got the stale node's hint, so `TextLanded`
answered `NotLanded` on a write that had plainly landed (the suggestion rows showed the URL and the page opened).

Fix: `setTextVerified` snapshots the target window's text/descriptions **before** the write and, when the direct
read-back fails, re-reads for a bounded second and accepts only a **new exact occurrence** of the words
(`TextLanded.appearedAfterReplacement`). Fail-closed: a word that was already on screen (a top-site title,
`Navigate: Example Domain: example.com`) proves nothing, a different new string proves nothing, and no new
occurrence leaves the write `NotLanded`. Positive and negative tests are in `TextReplacementLandedTest`; mutating
the rule to `return true` made 3 of them fail.

## 3. VD01 cold run 094156 (152 s, 27 calls)

Facts: 27 model calls, summed call latency **121 350 ms** (median 4 190 ms, first token 2.2–4.4 s), 12 observations,
36 journal rows, engine wall 152 172 ms; every call succeeded (no `BadResponse`/`Network`). The 61 s runs used 11
calls / 45 561 ms of model time (`094041`). The extra 16 calls are one strategy: the model *searched* Settings for
"About phone", scrolled the results twice, went back to the Settings root, scrolled twice, opened About, then a
`Android version` detail page, scrolled and queried to confirm. Inference: the search index did not surface
"About emulated device" for that query, so the search detour was wasted; the rest of the time is the per-turn model
latency of a 27-step route. Nothing here is an engine stall or a retry: no call errored, no observation was
repeated for a refused action. The cost is model routing, not our code; the one cheap lever would be a knowledge
line saying the About entry sits at the bottom of the Settings list, and that is not a CAP-2 fix.

## 4. Addendum (Gemini port-gap audit, G1 gaps #2 and #3)

### Gap #2 — a cleared hint-bearing field read as "not landed"

`TextLanded.fieldText(text, hint, showingHint)` is the platform's own answer: a field showing its `hintText`
(`isShowingHintText`, or `text == hintText`) is empty; a null read-back is empty too. `M0cService.readBack` now
passes those three facts, so `phone_clear_text` on Settings' search box / Chrome's omnibox / Messages' composer
lands `""` instead of reading the placeholder text. Fail-closed stays: a typed write into an empty field still
compares against the real text, so a write that did not land is still `NotLanded`. Tests:
`TextLandedTest.aFieldShowingItsHintReadsAsEmpty` / `realTextIsReturnedUnchanged`.

`phone_clear_text` with `ref = null` (Mika's "the focused field", also what `ScreenPort.clearAt` calls after a
point tap) now resolves the focused editable element of the read the model is looking at; with none focused it is
the typed `no_focused_field` refusal. Tests: `clearingUsesTheFocusedFieldWhenNoRefIsGiven` and
`clearingWithoutAFocusedFieldIsRefused`. The WebView clear fallback (selection + DEL) is not in this pass.

### Gap #3 — the model was not told what a control is

`GateScreenPort.toElement` now carries `resourceId` (Mika's `readableResourceId` rule over the host ref;
positional `path:` refs stay null), `states` (`checked` / `selected` / `disabled`), `hint` + `placeholder` (from
the collector's own `Element.hint`, only for editors), `searchField`, and `editable` (the host role is
`EDIT_TEXT` exactly when `isEditable`/ACTION_SET_TEXT or an EditText class, through `ElementRoles`). The toggle
check is the port test `theModelSeesTheControlsOwnFacts`: a checked Wi-Fi switch shows `checked`, an unchecked
Dark-theme switch does not, a disabled row shows `disabled`, the empty search box shows its placeholder and
`searchField`, and an anonymous row has no resource id.

`ScreenSnapshot.windows` **stays empty** in this pass: the observation carries no window tree, so `phone_extract`
and `phone_dialog` still answer empty until a later task builds it. Not touched here: swipe/scroll/atEnd,
launch_app/list_apps/open_link, waitStable/settle (other owners).

## 5. Device results and what is pending

The FINAL batch ran on the API-34 AVD (`emulator-5554`, `xiaopiao-phone-2`) that the lead is retiring; the addendum
above was completed after it. Runs that completed:

| case | run | build/commit | verdict | wall | calls | note |
| --- | --- | --- | --- | --- | --- | --- |
| msg01 | 114015 | 68fa5c36 (CAP-2 engine) | PASS | 102 552 | 19 | draft in list, one `send=false` approval |
| msg01 | 114207 | 68fa5c36 | PASS | 106 938 | 19 | same |
| msg01 | 114402 | 68fa5c36 | PASS | 113 496 | 18 | same |
| msg01 | 122826 | 3dc7426f | PASS | 107 114 | 19 | same |
| msg01 | 123257 | 3dc7426f | PASS | 201 418 | 16 | same |
| chr01 | 121620 | 68fa5c36 | PASS | 175 235 | 15 | `text_not_landed` gone; Enter waited out the approval (harness answered only msg01) |
| chr01 | 121920 | 68fa5c36 | PASS | 182 038 | 15 | same |
| chr01 | 122232 | 3dc7426f | PASS | 254 132 | 26 | same, longer detour |

The remaining chr01/vd01/set01 slots (and msg01 123020) were lost to one environment problem, now fixed in source
but not rebuilt: the harness force-stops the app before each case and the accessibility service re-binds a moment
after the activity starts; the debug entry sent 800 ms after `onCreate` and sometimes ran before the engine
existed ("engine not responding", a11y off in the card). Runs 123705 / 124022 / 125120 / 130120 and msg01 123020
show it. The debug entry now waits up to 15 s for `M0cService.instance` (and logs `debug-send service=… waitedMs=…`),
which is in this tree but was not installed before those runs. The lead's migration to the Android-17 AVD (`miodo-37-a`)
means the full re-run list (msg01 3x, chr01 3x, vd01 cold 3x, set01 1x) still has to run there once the AVD exists.

## 6. Android 17 (emulator-5560, vivo-int @ 8a270e3c) — the re-run list, 2026-11-28 21:40

The integration candidate (8a270e3c, contains 31aac81c) was installed by the lead; the harness is
`/Users/cc/code/miodo/.wt/vivo-int/loop/f7/run-case.sh` (CAP-2's changes plus G2's case resets and goal checks).

| case | runs | pass | median wall | calls | goal check |
| --- | --- | --- | --- | --- | --- |
| msg01 | 3 | **0/3** | — | 18 / 20 / 1 | skipped (Failed) |
| chr01 | 3 | 3/3 | 199 270 ms (85 051–206 262) | 15 / 9 / 11 | pass ×3 |
| vd01 | 3 | 3/3 | 57 350 ms (37 247–64 137) | 6 / 5 / 8 | pass ×3 |
| set01 | 1 | 1/1 | 61 804 ms | 7 | pass |

Deltas against CAP-1's API-34 numbers: chr01 3/3 → 3/3 (its `text_not_landed` is gone; the walls are longer because
the model takes an extra Enter/suggestion detour and the AVD is slower), vd01 3/3 → 3/3 (cold median 63.0 s → 57.4 s,
11–27 calls → 5–8), set01 3/3 → 1/1 PASS, msg01 3/3 (CAP-2's own build) → **0/3 on Android 17**.

### msg01's two capability blockers (both fixed on the branch, with a test and a mutation)

1. **`node_missing` on the recipient field.** Android 17's Messages is Compose-based and advertises its ids as bare
   names: the element's ref is `ContactSearchField`, not `pkg:id/ContactSearchField`.
   `findAccessibilityNodeInfosByViewId` only resolves qualified ids, so every `phone_type_text` to that field
   (`intent set_text` → `handoff node_missing`, runs 134052 and 134332) was refused before a byte was written.
   Fix: `TargetRefs.usableAsViewId` (pure) and `M0cService.resolveByAdvertisedId` — the device layer walks the window
   for a node whose own `viewIdResourceName` equals the bare ref, preferring the focused one.
   Tests: `TargetRefsTest`; mutation `usableAsViewId = !isPath(ref)` → 2 tests red; restored → green.

2. **`effect_unobservable` on the tap that focuses the field.** The Compose field is unlabeled and its hint text
   ("Type name, phone number, or email") overlaps it, so `classifyElementTap` returned `UNKNOWN`; the gate asked for
   an approval whose effect digest cannot exist (no conversation title/body), and the port got
   `effect_unobservable` (journal: `intent tap ref=ContactSearchField` → `handoff effect_unobservable`, 3× per run).
   Fix: a tap whose element is an `EDIT_TEXT` is a **focus** change (`SensitivityReason.NONE`), for both element and
   point taps; a labeled send button and a credential field keep their rules. Tests:
   `SettingsNavigationSensitivityTest.aTapOnAnUnlabeledEditableFieldIsFocusNotAnApproval` and
   `aPointTapOnAnEditableFieldIsFocusToo`; mutation (drop both arms) → those 2 tests red; restored → green.

3. The third msg01 run (134621) never reached a screen turn: the accessibility service did not bind before the
   debug entry's send (`debug-send service=false waitedMs=15084`), so the run failed "engine not responding". That is
   the AVD rebind race, not the capability; the 15 s wait is in this build. A harness-side guard (re-write the
   a11y setting if `dumpsys accessibility` shows no bound service after the launch) is the next cheap hardening.

Two notes for the next round: the integration harness's msg01 goal check reads `content://sms/draft` and requires
the address + body there — Google Messages keeps drafts in its own store, so that check may be a false negative even
when the UI shows the Draft (the harness's UI `checks.json` agrees with the UI). And the branch commits below are not
in 8a270e3c; the msg01 fixes need a rebuilt integration APK before they can be exercised.
