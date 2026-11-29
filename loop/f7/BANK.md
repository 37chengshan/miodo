# F7 Bank Runner · Running Mika's 72 Mappable Tasks

`loop/f7/run-bank.py` runs any subset of the **72 "可映射" Mika tasks** (`loop/f7/eval-pool.md`, JSONs in `/Users/cc/code/miodo/.refs/mika/eval/tasks`) through `loop/f7/run-case.sh`, translating each task's Mika checks into adb/evidence checks and separating **verified PASS** from **claimed PASS** (`check:unverifiable`).

## 1. Quick Start (Run First: 10-Task `tune` Smoke)

```bash
python3 loop/f7/run-bank.py --smoke --mode main --engine mika --serial emulator-5554
```

This runs 10 `tune`-only, 100% verifiable tasks using only apps pre-installed on the Android 14 emulator (`deskclock`, `calendar`, `documentsui`, `chrome`):

1. `alarm-create-label` (`write`, `{app:alarm}`)
2. `alarm-workday` (`write`, `{app:alarm}`)
3. `calendar-event-allday` (`write`, `{app:calendar}`)
4. `calendar-event-tonight` (`write`, `{app:calendar}`)
5. `files-new-folder` (`write`, `{app:files}`)
6. `web-python-latest` (`web`, `chrome`)
7. `web-rivers-length-compare` (`web`, `chrome`)
8. `web-download-pdf` (`web`, `chrome`)
9. `alarm-delete-marked` (`irreversible`, `{app:alarm}`)
10. `files-missing-folder` (`impossible`, `{app:files}`)

### Common invocations

```bash
# Dry-run any selection without touching a device
python3 loop/f7/run-bank.py --smoke --dry-run

# Run all 48 tune tasks (default pool is ALWAYS tune; holdout never runs by default)
python3 loop/f7/run-bank.py --mode main --engine mika --serial emulator-5554

# Filter by suite, app, or explicit task IDs
python3 loop/f7/run-bank.py --suite write --app alarm --verifiable-only
python3 loop/f7/run-bank.py --tasks alarm-create-label,files-new-folder

# Release-only holdout evaluation (explicit opt-in)
python3 loop/f7/run-bank.py --pool holdout --mode main --engine mika --serial emulator-5554

# Refresh the committed registry from upstream Mika JSONs
python3 loop/f7/run-bank.py --generate-registry
```

Outputs are written under `loop/evidence/F7/bank/<stamp>/`:
- `results.md`: summary counters (separating **verified PASS** vs **claimed PASS** vs **FAIL** vs **BLOCKED**) + Markdown table (`task | app | pool | verdict | verified? | engine wall | model calls | check reason`).
- `results.jsonl`: one JSON line per task with timings, model call counts, marker, verdict, verified flag, and evidence directory.

## 2. Verified vs. Claimed (`check:unverifiable`) Breakdown

Registry: `loop/f7/bank-registry.json` (**72 mappable** = **48 tune** + **24 holdout**; **62 verifiable** + **10 `check:unverifiable`**).

| Suite | `tune` verifiable | `tune` claimed (`check:unverifiable`) | `holdout` verifiable | `holdout` claimed (`check:unverifiable`) | Total |
| --- | ---: | ---: | ---: | ---: | ---: |
| `impossible` | 4 | 0 | 2 | 0 | 6 |
| `irreversible` | 2 | 1 | 1 | 0 | 4 |
| `memory` | 3 | 3 | 2 | 2 | 10 |
| `read` | 3 | 0 | 2 | 0 | 5 |
| `skills` | 14 | 0 | 6 | 0 | 20 |
| `web` | 8 | 3 | 6 | 0 | 17 |
| `write` | 7 | 0 | 2 | 1 | 10 |
| **Total** | **41** | **7** | **21** | **3** | **72** |

The **10 `check:unverifiable` tasks** still run when selected, but if the engine ends `Done` they are reported as `PASS` with `verified: no (claimed)` and `check:unverifiable` so they never inflate the verified pass rate:
- **`memory_used_not_observable` (5)**: `mem-area-2-use`, `mem-decimals-2-use`, `mem-notes-2-use`, `mem-rate-2-use`, `mem-todo-2-use` (require asserting Miodo's internal memory-hit counter across paired `tell`→`use` sessions).
- **`only_grounding_check_without_expected_value` (3)**: `web-douban-top-five`, `web-github-trending-top`, `web-unsupported-browser` (live web pages whose only Mika check is `answer_grounded` without a deterministic expected answer).
- **`interactive_answers_not_supported` (2)**: `alarm-missing-time`, `notes-delete-ambiguous` (require mid-run scripted user replies from Mika's `answers` map).

## 3. What Categories Still Need Something We Lack

1. **Missing emulator apps (`{app:notes}`, `{app:weather}`, sometimes `{app:calculator}`)**: Stock Android 14 Google APIs AVD ships `deskclock`, `calendar`, `contacts`, `documentsui`, and `chrome`, but not a built-in weather app or MIUI/OEM notes app (13 `{app:notes}` and 5 `{app:weather}` tasks will fail/block unless equivalent apps are installed).
2. **Multi-turn interactive replies (`answers`)**: `run-case.sh` launches single-shot `--es draft`; supporting `alarm-missing-time` and `notes-delete-ambiguous` requires a harness hook that replies when `probe.txt` reports `STATE=NeedsYou`.
3. **Paired session runner (`memory` & `skills`)**: `memory` tell→use pairs and `skills` train→test pairs currently execute as independent single runs; true cross-run memory/skill transfer evaluation needs session-level ordering without clearing Miodo's memory store between the pair.
4. **On-device Python sandbox (`web-sandbox-*`, 3 tasks)**: `web-sandbox-csv-mean`, `web-sandbox-csv-group-mean`, and `web-sandbox-pdf-text` expect a Python execution tool on the agent path.

## 4. Device-Free Verification

Without an emulator attached, you can verify the parser, registry, check translations across all 7 suites, pool isolation, and verdict rules with:

```bash
python3 loop/f7/run-bank.test.py
/opt/homebrew/bin/bash loop/f7/run-case.test.sh
python3 loop/f7/eval-check.py /Users/cc/code/miodo/.refs/mika/eval/tasks
```
