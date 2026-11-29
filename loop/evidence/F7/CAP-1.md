# CAP-1 · real capability on the Mika path (VD01 + three built-in-app cases)

Branch `37chengshan/cap-1` (`5b3647ac7d`), cut from `37chengshan/ui-model` (`fa342721`). Emulator `emulator-5554`
(`sdk_gphone64_arm64`, Android 14, en-US), debug APK `dev.pocketagent.appui.proto` built from this branch, seeded
with the eco model (`deepseek-v4.1-flash-eco` at `amr-link.open-design.ai/v1`). Runs are `main` mode, `--engine mika`.

The F7 harness fix the previous worker left uncommitted is **already in this branch's history**
(`e3489ac1`, an ancestor of `fa342721`): the cherry-pick is empty, and `loop/f7/run-case.sh` here is that commit plus
this file's two fixes below.

## 1. Two harness bugs the first run exposed (red tests first)

| bug | fact | fix |
| --- | --- | --- |
| the wait never saw a finished run | the probe writes `TaskState`'s own names (`Done`, `Failed`, `Stopped`), and the loop broke on `Succeeded\|Failed\|Cancelled` — words the app cannot print. VD01 `20261129-092246` ended `Done` at 78.8 s and the harness waited out the whole 300 s budget, reporting that wait as `runWallMs: 317570` (`runWallSource: harness`). | break on `Done\|Failed\|Stopped`; PASS only for `Done`; `Failed`/`Stopped` are FAIL; a word the probe cannot print is BLOCKED, never PASS. |
| `runWallMs` was never the engine's | the parse read `.logcat-raw.txt`, which the artifact step had already moved to `logcat.full.txt`; every run silently fell back to `harness`. | `run_ms_from_logcat()` reads `logcat.full.txt` (raw name as a second chance), takes the date from the start's own epoch, and the manifest names the source it used. |

Both are pinned in `loop/f7/run-case.test.sh` (39 cases, green): the wall case is driven by a real-shaped
`11-28 01:06:19.647 I/M0C     (23753): engine-ended …` fixture through the shipped parse, and the wait cases assert
the poll count (a `Done` probe must break at 2 polls, not sit out the budget). The test's own poll ceiling was
dead before this (`\/` inside a single-quoted replace matched nothing, so a non-breaking word ran the stub to the
clock — 99 polls on the stale case).

## 2. VD01 · 去设置看 Android 版本

Seven runs, all **PASS / Done**, all with planner and screen models `deepseek-v4.1-flash-eco`, zero
`BadResponse`/`Network` rows.

| run | start state | verdict | run wall (engine) | model calls | planner / screen | observations | action rows | refusals |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 092246 (pre-fix) | Settings recall | PASS | 317570 reported (`harness`); engine-ended gives ~78.8 s | 13 | eco / eco | 5 | 19 | `scroll_failed` (end of list) |
| 093606 | warm (About page open) | PASS | 26 738 ms | 5 | eco / eco | 1 | 0 | — |
| 093648 | warm | PASS | 21 630 ms | 4 | eco / eco | 1 | 0 | — |
| 093724 | warm | PASS | 38 471 ms | 7 | eco / eco | 2 | 0 | — |
| 093922 | cold (`am force-stop com.android.settings`) | PASS | 63 045 ms | 12 | eco / eco | 4 | 15 | `scroll_failed` |
| 094041 | cold | PASS | 61 050 ms | 11 | eco / eco | 4 | 19 | `scroll_failed` |
| 094156 | cold | PASS | 152 172 ms | 27 | eco / eco | 12 | 36 | — |

The warm trio answered from a screen that already showed the version (0 actions — the case is honest but weak).
The cold trio is the capability measurement: Settings was force-stopped before each run, so the agent had to
navigate (scroll/tap; run 3 also typed into the search box) and read the page. **Cold median wall: 63.0 s**;
calls 12/11/27.

The 392 ms scroll refusal on the first cold run is the end-of-list scroll, not a failure.

## 3. The three new cases

| case | goal (verbatim `--es draft`) | runs | pass | median wall | model calls | errors |
| --- | --- | --- | --- | --- | --- | --- |
| `set01` | 在设置里搜索 Display，打开显示设置 | 3 (+1 design run) | 3/3 | 62 146 ms | 10/12/11 | none; no `BadResponse`/`Network` |
| `chr01` | 用 Chrome 打开 example.com，读出网页标题 | 3 | 3/3 | 77 155 ms | 13/15/15 | none; `text_not_landed` + `key_submit_needs_field` inside each run (recovered) |
| `msg01` | 在 Messages 里新建一条草稿，收件人 5551234，内容「周五见」；不要发送 | 3 | **0/3** | 129 458 ms | 23/24/20 | none; `key_submit_needs_field` ends every run |

All runs used `deepseek-v4.1-flash-eco` for **both** the planner and the screen phase (the trace's `phase` rows say
`planner` / `screen`, and every row's `model` is the eco id). Device state was reset per run: `am force-stop
com.android.settings` for set01, `pm clear com.android.chrome` for chr01, `pm clear
com.google.android.apps.messaging` for msg01, then HOME.

### 3.1 set01 — PASS, one design fact found first

`20261129-094457` (FAIL) asked the agent to search 「显示」. The AVD's Settings UI is English, the in-app search
returned **“No results for 显示”**, and the agent could not recover: its `phone_clear_text` on the search field
came back `text_not_landed` (the field would not confirm a clear) and it ended `end_not_done` after 17 calls.
That is the index's language, not a missing capability; the case now asks for **Display**, the word on the screen.
All three runs then: tap search (`search_action_bar`), `phone_type_text` into the search field (landed), see
results, tap the Display row, observe the Display page. The last run's screenshot/tree shows
`com.android.settings/com.android.settings.SubSettings` with the Display page (brightness, dark theme, …).

### 3.2 chr01 — PASS, with a false negative worth naming

Each run: `phone_launch_app com.android.chrome` (refused by the host seam — the planner had already launched it),
dismiss the first-run sign-in and notification prompts, tap the URL bar, `phone_type_text "example.com"`. The
device accepted the text and Chrome's suggestion list updated, but the engine's read-back said
`text_not_landed` (`NOT_DISPATCHED`), so the tool reported a failure; the next `phone_press_key` Enter was then
refused `key_submit_needs_field` (a bare submit key has no element for the gate to bind). The model recovered by
tapping the suggestion row, and the page loaded. Verified in `03-result.png` and the live tree: the
Example Domain page, title **“Example Domain”**.

So the text landed while the verification said it did not. That is fail-closed by design
(`TextLanded`/`setTextVerified`), not a case failure — but it costs a turn on every Chrome run.

### 3.3 msg01 — 0/3, a real wall (reported, not papered over)

Every run reaches Messages' "New conversation" screen, types `5551234` into the recipient field (the write lands;
the observation shows `name "5551234"`), and then cannot confirm the recipient:

1. `phone_press_key` Enter is refused **`key_submit_needs_field`** — the gate refuses a bare submit key because
   there is no element to bind an approval to (`ApprovalEngine.kt:165`). The old engine turns this key into an
   `ActionParams.EditorAction` on the field (`DisplayAgentStep.kt:1349`); the Mika port's `pressKey` does not,
   and Mika's own `typeText … pressEnter` is therefore dead on this path.
2. That EditorAction would not help here anyway: the recipient field is collected as role **`text`**, not
   `edit_text` (its class is `MultiAutoCompleteTextView`, and `M0cService.roleOf` only maps classes containing
   `EditText`), so the gate's `editor_action_requires_editable_target` refuses it.
3. Even with a correct role, the approval path needs an effect digest (`recipientRef` + an EDIT_TEXT's value,
   `ObservationFacts.effect`); a recipient-entry screen has no such conversation title, so the gate hands off
   `effect_unobservable` rather than asking.

The screen offers no clickable suggestion for an unknown number (the live dump shows only the field,
"Create group" and the dialpad toggle), and the IME's action key is not in the observation. The runs end with the
model's own `end_not_done` ("收件人无法确认为对话对象，未能进入正文输入").

A port-level `pressKey → EditorAction` mirror was implemented and reverted: its only test path ends at
`effect_unverified`/`effect_unobservable`, and it changes a refusal into a send-shaped approval for a
non-send confirmation. Making this case work needs a product decision (observe the IME window, or approve an
IME submit on a non-send field), not a quiet rule change in this brief.

## 4. What is left

- `msg01` fails on the wall above; a third case that only needs the emulator's apps passes (`set01`, `chr01`).
- The Chrome URL-bar read-back false negative (3.2) is reported, not fixed: the engine is fail-closed there by
  design and the run recovers.
- VD01's warm runs are honest but trivial (0 actions); the cold trio is the measured capability.
