# CAP-CASES-2 · Goal Checks (Part A) & Five New Mika-Bank Cases (Part B)

Branch: `37chengshan/cap-cases` · Scope: `loop/f7/` only (`run-case.sh`, `run-case.test.sh`, `CAP-CASES-2.md`).

## 1. Part A · Real-State Goal Checks (`run-case.sh`)

Previously, `loop/f7/run-case.sh` marked a run **PASS** whenever `probe.txt` ended `Done` and all required artifacts were collected — trusting the agent's own completion claim.

Now, when `FINAL_STATE=Done`, `run-case.sh` executes `run_goal_check()` against the device (`$A`, i.e., `adb -s $SERIAL shell`) and the collected run evidence (`screen-tree.xml`, `model-trace.slice.jsonl`, `observe-trace.slice.jsonl`):

- **Verdict precedence**: `Failed`/`Stopped` → `FAIL`; start failure / non-`Done` / missing required artifact → `BLOCKED`; `Done` with all artifacts + goal check `fail` → **`FAIL`** with reason **`check:<what>`** (recorded in `manifest.json` under `check` / `verdictReason`, in `results.md`, and printed to stdout).
- **Pre-run reset & snapshot**: `case_reset()` resets each case's target app/data and returns to `HOME` before `start_run`. `pre_run_snapshot()` captures pre-run device state needed for before-vs-after assertions (currently `content://sms/sent` row count for `msg01`).

### Goal checks for existing cases

| Case | Per-run reset | Check logic | Failure reason(s) |
| --- | --- | --- | --- |
| `vd01` | `am force-stop com.android.settings`, `HOME` | Read real Android version via `getprop ro.build.version.release`; extract last non-empty `reply` from `model-trace.slice.jsonl`; verify real version appears as a standalone token (`(?<![0-9.])<ver>(?![0-9])`, preventing false positives like `2014` matching `14`). | `check:vd01-no-device-version`, `check:vd01-reply-missing-version` |
| `set01` | `am force-stop com.android.settings`, `HOME` | `dumpsys window` confirms `com.android.settings` is focused (`mCurrentFocus`/`mFocusedApp`), AND `screen-tree.xml` contains `com.android.settings` plus a Display sub-page marker (`Brightness`, `Dark theme`, `Screen timeout`, `Adaptive brightness`, `Display size`, `Auto-rotate`, or Chinese equivalents — rejecting the top-level Settings menu). | `check:set01-settings-not-focused`, `check:set01-display-page-not-on-screen` |
| `chr01` | `pm clear com.android.chrome`, `HOME` | Case-insensitive match for `Example Domain` in either `screen-tree.xml` or the final `reply` from `model-trace.slice.jsonl`. | `check:chr01-missing-example-domain` |
| `msg01` | `pm clear com.google.android.apps.messaging`, `HOME` | Before run: count `^Row:` from `content query --uri content://sms/sent --projection _id`. After run: re-query `content://sms/sent` and fail if count increased; query `content://sms/draft --projection address:body` and require a `Row:` matching `555[- ]?1234` and containing `周五见`. | `check:msg01-sms-was-sent`, `check:msg01-draft-missing` |

## 2. Part B · Five New Cases from Mika's Question Bank

Selected strictly from the 72 **「可映射」** tasks in `loop/f7/eval-pool.md` (`/Users/cc/code/miodo/.refs/mika/eval/tasks`), constrained to apps installed on the emulator (`com.google.android.deskclock`, `com.google.android.contacts`, `com.google.android.calendar`, `com.google.android.documentsui`, `com.android.chrome`), with **no phone calls and no sending anything**, prioritizing OS-level adb-verifiable state changes across five distinct apps:

| Case ID | Mika Task ID (Pool) | Target App | Draft (`--es draft`, Chinese) | Per-run Reset | Goal Check (adb / evidence) | Failure Reason(s) |
| --- | --- | --- | --- | --- | --- | --- |
| `clk01` | `alarm-create-label` (`write`, `tune`) | `com.google.android.deskclock` | `在时钟里新建一个 7:15 只响一次的闹钟，标签写「F7-clk01」` | `pm clear com.google.android.deskclock`, `HOME` | `dumpsys alarm` shows a scheduled `com.google.android.deskclock` alarm, AND `screen-tree.xml` contains both `F7-clk01` and `0?7:15`. | `check:clk01-no-alarm-scheduled`, `check:clk01-missing-label-or-time` |
| `con01` | `contact-draft` (`write`, `holdout`) | `com.google.android.contacts` | `在 Contacts 里新建一个联系人，名字写「F7-con01」，其他项不填，保存` | `content delete --uri content://com.android.contacts/raw_contacts --where "display_name='F7-con01'"`, `am force-stop com.google.android.contacts`, `HOME` | `content query --uri content://com.android.contacts/contacts --projection display_name` returns a `Row:` containing `F7-con01`. | `check:con01-contact-not-found` |
| `cal01` | `calendar-event-allday` (`write`, `tune`) | `com.google.android.calendar` | `在 Calendar 里新建一个今天的全天日程，标题写「F7-cal01」，不要邀请任何人` | `content delete --uri content://com.android.calendar/events --where "title='F7-cal01'"`, `am force-stop com.google.android.calendar`, `HOME` | `content query --uri content://com.android.calendar/events --projection title:allDay` returns a `Row:` containing `F7-cal01` with `allDay=1`. | `check:cal01-event-not-found`, `check:cal01-not-allday` |
| `fil01` | `files-new-folder` (`write`, `tune`) | `com.google.android.documentsui` | `在 Files 里打开内部存储根目录，新建一个名为「F7-fil01」的文件夹` | `rm -rf /sdcard/F7-fil01`, `am force-stop com.google.android.documentsui`, `HOME` | `adb shell test -d /sdcard/F7-fil01` exits 0. | `check:fil01-folder-not-found` |
| `web01` | `web-python-latest` (`web`, `tune`) | `com.android.chrome` | `用 Chrome 打开 python.org，查一下最新的 Python 3 稳定版版本号并告诉我` | `pm clear com.android.chrome`, `HOME` | Final `reply` matches `3\.\d+\.\d+` (Mika's regex) AND `python.org` appears in `screen-tree.xml` or `observe-trace.slice.jsonl` (blocks ungrounded recall without browsing). | `check:web01-missing-version`, `check:web01-no-python-org-observed` |

### Selection rationale

- **App breadth**: Covers 5 distinct pre-installed emulator apps (Clock, Contacts, Calendar, Files, Chrome) with zero overlap with existing Settings/Messages cases (and `web01` tests live version lookup + grounding vs. `chr01`'s static page title).
- **Direct OS verification**: 4 of 5 cases verify real persistent OS state via `adb` (`dumpsys alarm`, `content://com.android.contacts/contacts`, `content://com.android.calendar/events`, `/sdcard/F7-fil01`), and `web01` pairs Mika's version regex with observed-page grounding.
- **Pool discipline**: 4 of 5 cases are from `tune`. `con01` (`contact-draft`) is the only Contacts write task in Mika's bank and sits in `holdout` — flagged here so it is not used for prompt/skill tuning without moving it out of `holdout` per `eval-pool.md` §1.
- **Marker naming**: Replaced Mika's dynamic `Mika评测-{run}-...` placeholder with deterministic per-case markers (`F7-clk01`, `F7-con01`, `F7-cal01`, `F7-fil01`) because `case_reset()` cleans prior runs before launch and English-UI AVD input is cleaner with ASCII markers.

## 3. Unit Verification (Without a Device)

- `bash -n loop/f7/run-case.sh` and `bash -n loop/f7/run-case.test.sh`: clean.
- `/opt/homebrew/bin/bash loop/f7/run-case.test.sh`: **78 passed, 0 failed** (39 existing + 39 new: CLI recognition for all 5 new cases, Mika ID mappings, verdict gating with `check:<what>`, and red-then-green stubbed-adb fixtures for all 9 checked cases: `vd01`, `set01`, `chr01`, `msg01`, `clk01`, `con01`, `cal01`, `fil01`, `web01`).

## 4. What Could Not Be Verified Without a Live Device / Emulator

1. **Google Messages draft storage (`msg01`)**: Whether `com.google.android.apps.messaging` on the Android 14 emulator syncs unsent drafts to `content://sms/draft` (Telephony provider) or keeps them exclusively in its private Bugle database.
2. **Content provider permissions (`con01`, `cal01`, `msg01`)**: Whether `adb shell content query` and `content delete` on `content://sms/*`, `content://com.android.contacts/*`, and `content://com.android.calendar/*` succeed under the emulator's `shell` UID without `adb root`.
3. **Google Calendar without a signed-in Google account (`cal01`)**: Whether `com.google.android.calendar` on an un-signed-in AVD allows creating a local event or blocks on a Google sign-in prompt.
4. **DeskClock `dumpsys alarm` & screen persistence (`clk01`)**: Exact `dumpsys alarm` line format on Android 14 (`com.google.android.deskclock` in `AlarmClockInfo`) and whether the agent leaves DeskClock open so `screen-tree.xml` still shows `F7-clk01` and `7:15` at capture time.
5. **Files internal storage visibility (`fil01`)**: On stock AOSP/Google `com.google.android.documentsui`, the internal storage root (`/sdcard`) is sometimes hidden behind the overflow menu ("Show internal storage"), which may affect agent navigation on the emulator.
6. **Live end-to-end execution**: Actual model trajectories, latency, and pass rates for all 9 cases on `emulator-5554`.
