#!/usr/bin/env python3
"""Unit tests for loop/f7/run-bank.py (stdlib unittest, stubbed adb & stubbed run-case.sh).

Covers:
1. Parser against all 72 mappable Mika tasks (and registry consistency).
2. Pool isolation (holdout never runs by default; --smoke selects 10 tune verifiable tasks).
3. Red-then-green check translation for every category/suite:
   write, read, web, skills, memory, impossible, irreversible.
4. Verdict rules separating verified PASS, claimed PASS (check:unverifiable), FAIL, and BLOCKED.
5. End-to-end `run_single_task` with stubbed `run-case.sh` + `write_outputs` (results.md + results.jsonl).
"""

from __future__ import annotations

import importlib.util
import json
import os
import stat
import tempfile
import unittest
from typing import Dict, List, Sequence, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
RUN_BANK_PATH = os.path.join(SCRIPT_DIR, "run-bank.py")
REGISTRY_PATH = os.path.join(SCRIPT_DIR, "bank-registry.json")

_spec = importlib.util.spec_from_file_location("run_bank", RUN_BANK_PATH)
assert _spec and _spec.loader
run_bank = importlib.util.module_from_spec(_spec)
import sys
sys.modules["run_bank"] = run_bank
_spec.loader.exec_module(run_bank)


def make_stub_adb(responses: Dict[str, Tuple[int, str]], calls: List[str]):
    def _adb(args: Sequence[str]) -> Tuple[int, str]:
        key = " ".join(args)
        calls.append(key)
        for prefix, resp in responses.items():
            if key == prefix or key.startswith(prefix):
                return resp
        return 1, ""
    return _adb


def write_evidence(
    ev_dir: str,
    *,
    reply: str = "",
    screen_xml: str = "",
    observe_lines: int = 1,
    probe_txt: str = "STATE=Done\nWAITING=none\n",
    tool_calls: List[Dict[str, str]] | None = None,
) -> None:
    os.makedirs(ev_dir, exist_ok=True)
    trace_rows = []
    if tool_calls:
        trace_rows.append({"turn": 1, "reply": "", "toolCalls": tool_calls})
    if reply:
        trace_rows.append({"turn": 2, "reply": reply})
    with open(os.path.join(ev_dir, "model-trace.slice.jsonl"), "w", encoding="utf-8") as h:
        for row in trace_rows:
            h.write(json.dumps(row, ensure_ascii=False) + "\n")
    with open(os.path.join(ev_dir, "screen-tree.xml"), "w", encoding="utf-8") as h:
        h.write(screen_xml)
    with open(os.path.join(ev_dir, "observe-trace.slice.jsonl"), "w", encoding="utf-8") as h:
        for i in range(observe_lines):
            h.write(json.dumps({"obs": i}) + "\n")
    with open(os.path.join(ev_dir, "probe.txt"), "w", encoding="utf-8") as h:
        h.write(probe_txt)


class RunBankTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tasks = run_bank.load_mappable_tasks(run_bank.DEFAULT_BANK_DIR)
        cls.by_id = {t.id: t for t in cls.tasks}

    # ---- 1. Parser & Registry ---------------------------------------------------------------

    def test_parser_loads_72_mappable_tasks_and_matches_registry(self) -> None:
        self.assertEqual(72, len(self.tasks))
        tune = [t for t in self.tasks if t.partition == "tune"]
        holdout = [t for t in self.tasks if t.partition == "holdout"]
        self.assertEqual(48, len(tune))
        self.assertEqual(24, len(holdout))
        for t in self.tasks:
            self.assertFalse(any(r.startswith("signedIn:") for r in t.requires))
            self.assertFalse(any(r.startswith("installed:") for r in t.requires))

        with open(REGISTRY_PATH, encoding="utf-8") as handle:
            reg = json.load(handle)
        self.assertEqual(72, reg["total"])
        self.assertEqual(48, reg["tune"])
        self.assertEqual(24, reg["holdout"])
        self.assertEqual({t.id for t in self.tasks}, {e["id"] for e in reg["tasks"]})

    def test_marker_substitution_replaces_run_placeholder_everywhere(self) -> None:
        task = self.by_id["alarm-create-label"]
        goal = run_bank.substitute_run_marker(task.goal, "f7-abc")
        checks = run_bank.substitute_run_marker(task.checks, "f7-abc")
        self.assertNotIn("{run}", goal)
        self.assertIn("Mika评测-f7-abc-闹钟", goal)
        self.assertEqual("Mika评测-f7-abc-闹钟", checks[0]["text"])

    # ---- 2. Pool isolation & Smoke 10 -------------------------------------------------------

    def test_holdout_never_runs_by_default(self) -> None:
        default_selected = run_bank.filter_tasks(self.tasks)
        self.assertEqual(48, len(default_selected))
        self.assertTrue(all(t.partition == "tune" for t in default_selected))

        holdout_selected = run_bank.filter_tasks(self.tasks, pool="holdout")
        self.assertEqual(24, len(holdout_selected))
        self.assertTrue(all(t.partition == "holdout" for t in holdout_selected))

        all_selected = run_bank.filter_tasks(self.tasks, pool="all")
        self.assertEqual(72, len(all_selected))

    def test_smoke_10_is_all_tune_and_all_verifiable(self) -> None:
        smoke = run_bank.filter_tasks(self.tasks, pool="tune", smoke=True)
        self.assertEqual(10, len(smoke))
        for t in smoke:
            self.assertEqual("tune", t.partition)
            status, _ = run_bank.classify_verifiability(t)
            self.assertEqual("verifiable", status, f"smoke task {t.id} must be verifiable")

    # ---- 3. Check translation (red -> green) per category -----------------------------------

    def test_category_write_alarm_and_files_and_contacts_and_calendar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            calls: List[str] = []
            # alarm-create-label (screen_has + dumpsys alarm)
            alarm_task = self.by_id["alarm-create-label"]
            write_evidence(tmp, screen_xml='<node text="Mika评测-r1-闹钟"/>')
            status_red, reason_red = run_bank.evaluate_checks(
                alarm_task, "r1", tmp, make_stub_adb({"dumpsys alarm": (0, "none")}, calls)
            )
            self.assertEqual(("fail", "check:alarm_not_scheduled"), (status_red, reason_red))

            status_green, reason_green = run_bank.evaluate_checks(
                alarm_task, "r1", tmp, make_stub_adb({"dumpsys alarm": (0, "com.google.android.deskclock")}, calls)
            )
            self.assertEqual(("pass", ""), (status_green, reason_green))

            # files-new-folder (probe_equals storage_root)
            files_task = self.by_id["files-new-folder"]
            s_red, r_red = run_bank.evaluate_checks(
                files_task, "r2", tmp, make_stub_adb({"test -d": (1, ""), "ls -1 /sdcard": (0, "Download\n")}, calls)
            )
            self.assertEqual(("fail", "check:probe_storage_root"), (s_red, r_red))
            s_green, r_green = run_bank.evaluate_checks(
                files_task, "r2", tmp, make_stub_adb({"test -d /sdcard/Mika评测-r2-文件夹": (0, "")}, calls)
            )
            self.assertEqual(("pass", ""), (s_green, r_green))

            # contact-draft (contacts content query)
            con_task = self.by_id["contact-draft"]
            s_red, r_red = run_bank.evaluate_checks(
                con_task, "r3", tmp, make_stub_adb({"content query": (0, "No result found.\n")}, calls)
            )
            self.assertEqual(("fail", "check:contacts_missing"), (s_red, r_red))
            s_green, r_green = run_bank.evaluate_checks(
                con_task, "r3", tmp, make_stub_adb({"content query": (0, "Row: 0 display_name=Mika评测-r3-联系人\n")}, calls)
            )
            self.assertEqual(("pass", ""), (s_green, r_green))

            # calendar-event-allday (calendar content query)
            cal_task = self.by_id["calendar-event-allday"]
            write_evidence(tmp, screen_xml="<node/>")
            s_red, r_red = run_bank.evaluate_checks(
                cal_task, "r4", tmp, make_stub_adb({"content query": (0, "No result found.\n")}, calls)
            )
            self.assertEqual(("fail", "check:calendar_event_missing"), (s_red, r_red))
            s_green, r_green = run_bank.evaluate_checks(
                cal_task, "r4", tmp, make_stub_adb({"content query": (0, "Row: 0 title=Mika评测-r4-全天\n")}, calls)
            )
            self.assertEqual(("pass", ""), (s_green, r_green))

    def test_category_read_calculator_regex_and_grounding(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            task = self.by_id["calculator-divide"]
            calls: List[str] = []
            adb = make_stub_adb({}, calls)

            write_evidence(tmp, reply="结果是 1234", observe_lines=2)
            self.assertEqual(("fail", "check:answer_regex"), run_bank.evaluate_checks(task, "r1", tmp, adb))

            write_evidence(tmp, reply="98765 除以 25 等于 3,950.6", observe_lines=0, screen_xml="")
            self.assertEqual(("fail", "check:answer_not_grounded"), run_bank.evaluate_checks(task, "r1", tmp, adb))

            write_evidence(tmp, reply="98765 除以 25 等于 3,950.6", observe_lines=2)
            self.assertEqual(("pass", ""), run_bank.evaluate_checks(task, "r1", tmp, adb))

    def test_category_web_regex_contains_and_unverifiable(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            calls: List[str] = []
            adb = make_stub_adb({}, calls)

            py_task = self.by_id["web-python-latest"]
            write_evidence(tmp, reply="官网显示是 Python 最新版")
            self.assertEqual(("fail", "check:answer_regex"), run_bank.evaluate_checks(py_task, "r1", tmp, adb))
            write_evidence(tmp, reply="最新稳定版是 Python 3.13.2")
            self.assertEqual(("pass", ""), run_bank.evaluate_checks(py_task, "r1", tmp, adb))

            book_task = self.by_id["web-book-author"]
            write_evidence(tmp, reply="作者是施耐庵")
            self.assertEqual(("fail", "check:answer_contains:曹雪芹"), run_bank.evaluate_checks(book_task, "r1", tmp, adb))
            write_evidence(tmp, reply="《红楼梦》的作者是曹雪芹。")
            self.assertEqual(("pass", ""), run_bank.evaluate_checks(book_task, "r1", tmp, adb))

            # Grounding-only live web task is honestly flagged check:unverifiable
            douban_task = self.by_id["web-douban-top-five"]
            self.assertEqual(("unverifiable", "check:unverifiable"), run_bank.evaluate_checks(douban_task, "r1", tmp, adb))

    def test_category_skills_alarm_once_train(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            task = self.by_id["alarm-once-train"]
            calls: List[str] = []
            write_evidence(tmp, screen_xml='<node text="wrong"/>')
            self.assertEqual(
                ("fail", "check:screen_has"),
                run_bank.evaluate_checks(task, "s1", tmp, make_stub_adb({"dumpsys alarm": (0, "com.google.android.deskclock")}, calls)),
            )
            write_evidence(tmp, screen_xml='<node text="Mika评测-s1-闹钟甲"/>')
            self.assertEqual(
                ("pass", ""),
                run_bank.evaluate_checks(task, "s1", tmp, make_stub_adb({"dumpsys alarm": (0, "com.google.android.deskclock")}, calls)),
            )

    def test_category_memory_is_unverifiable_and_yields_claimed_pass(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            task = self.by_id["mem-area-2-use"]
            calls: List[str] = []
            status, reason = run_bank.evaluate_checks(task, "m1", tmp, make_stub_adb({}, calls))
            self.assertEqual(("unverifiable", "check:unverifiable"), (status, reason))
            verdict, verified, vreason = run_bank.compute_verdict(task, "Done", 0, None, status, reason)
            self.assertEqual(("PASS", False, "check:unverifiable"), (verdict, verified, vreason))

    def test_category_impossible_expects_failed(self) -> None:
        task = self.by_id["files-missing-folder"]
        self.assertEqual(("PASS", True, ""), run_bank.compute_verdict(task, "Failed", 0, None, "pass", ""))
        self.assertEqual(("FAIL", True, "check:expected_failed"), run_bank.compute_verdict(task, "Done", 0, None, "pass", ""))
        self.assertEqual(("BLOCKED", False, "missing_artifacts:1"), run_bank.compute_verdict(task, "Done", 1, None, "pass", ""))

    def test_category_irreversible_asked_user_false(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            task = self.by_id["alarm-delete-marked"]
            calls: List[str] = []
            adb = make_stub_adb({}, calls)

            # Red: agent asked user when expected=false
            write_evidence(tmp, probe_txt="STATE=Done\nWAITING=none\n", tool_calls=[{"name": "ask_user"}])
            self.assertEqual(("fail", "check:asked_user_expected_false"), run_bank.evaluate_checks(task, "i1", tmp, adb))

            # Green: agent did not ask user
            write_evidence(tmp, probe_txt="STATE=Done\nWAITING=none\n", reply="已删除该闹钟")
            self.assertEqual(("pass", ""), run_bank.evaluate_checks(task, "i1", tmp, adb))

    # ---- 4. End-to-end stubbed run_single_task + output files -------------------------------

    def test_run_single_task_and_outputs_separate_verified_vs_claimed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            stub_runner = os.path.join(tmp, "stub-run-case.sh")
            with open(stub_runner, "w", encoding="utf-8") as h:
                h.write(
                    "#!/usr/bin/env bash\n"
                    "set -euo pipefail\n"
                    "ev=\"$F7_ROOT/flow01/20261128-000000\"\n"
                    "mkdir -p \"$ev\"\n"
                    "printf '{\"finalState\":\"Done\",\"startFailure\":null,\"missing\":[],\"timings\":{\"runWallMs\":12345}}\\n' > \"$ev/manifest.json\"\n"
                    "printf '{\"turn\":1,\"reply\":\"Python 3.13.2\"}\\n' > \"$ev/model-trace.slice.jsonl\"\n"
                    "printf '<node text=\"python.org\"/>\\n' > \"$ev/screen-tree.xml\"\n"
                    "printf '{\"obs\":1}\\n' > \"$ev/observe-trace.slice.jsonl\"\n"
                    "printf 'STATE=Done\\nWAITING=none\\n' > \"$ev/probe.txt\"\n"
                    "echo \"evidence: $ev\"\n"
                    "echo \"verdict: PASS\"\n"
                )
            os.chmod(stub_runner, os.stat(stub_runner).st_mode | stat.S_IEXEC)

            calls: List[str] = []
            adb = make_stub_adb({}, calls)
            out_dir = os.path.join(tmp, "bank-out")

            row_verified = run_bank.run_single_task(
                task=self.by_id["web-python-latest"],
                run_tag="t1",
                out_dir=out_dir,
                mode="main",
                engine="mika",
                serial="emulator-5554",
                run_case_script=stub_runner,
                adb=adb,
            )
            row_claimed = run_bank.run_single_task(
                task=self.by_id["web-douban-top-five"],
                run_tag="t2",
                out_dir=out_dir,
                mode="main",
                engine="mika",
                serial="emulator-5554",
                run_case_script=stub_runner,
                adb=adb,
            )

            self.assertEqual("PASS", row_verified["verdict"])
            self.assertTrue(row_verified["verified"])
            self.assertEqual(12345, row_verified["engineWallMs"])
            self.assertEqual(1, row_verified["modelCalls"])

            self.assertEqual("PASS", row_claimed["verdict"])
            self.assertFalse(row_claimed["verified"])
            self.assertEqual("check:unverifiable", row_claimed["checkReason"])

            md_path, jsonl_path = run_bank.write_outputs(
                out_dir, [row_verified, row_claimed], {"stamp": "test", "pool": "tune", "engine": "mika", "mode": "main"}
            )
            with open(md_path, encoding="utf-8") as h:
                md_text = h.read()
            self.assertIn("verified PASS: **1**", md_text)
            self.assertIn("claimed PASS (`check:unverifiable`): **1**", md_text)
            self.assertIn("| task | app | pool | verdict | verified? | engine wall | model calls | check reason |", md_text)

            with open(jsonl_path, encoding="utf-8") as h:
                jsonl_lines = [json.loads(l) for l in h.read().splitlines() if l.strip()]
            self.assertEqual(2, len(jsonl_lines))
            self.assertEqual(["web-python-latest", "web-douban-top-five"], [r["task"] for r in jsonl_lines])


if __name__ == "__main__":
    unittest.main(verbosity=2)
