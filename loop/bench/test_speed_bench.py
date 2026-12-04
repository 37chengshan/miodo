#!/usr/bin/env python3
"""speed_bench.py 单元测试（离线验证 logcat 解析与前后对比表生成）。"""

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import speed_bench  # noqa: E402


SAMPLE_LOG = """
12-02 22:57:36.543 30575  4583 I M0C     : appskill-loaded run=m1-abc entries=66 targetPkg=none
12-02 22:57:36.556 30575  4583 I M0C     : mika-start run=m1-abc pkg= display=7 mode=Auto
12-02 22:57:36.617 30575  4583 I M0C     : appskill-match run=m1-abc pkg=none matched=wechat
12-02 22:57:49.281 30575  4583 I M0C     : mika-llm run=m1-abc step=1 model=deepseek-v4.1-flash-eco effort=none images=0 firstMs=-1 ms=12000 in=8000 out=100 reasonTok=0 calls=1 err=none
12-02 22:57:49.296 30575  4583 I M0C     : mika-step run=m1-abc step=1 tool=phone_launch_app llmMs=12000 actionWaitMs=2000 waitMs=0
12-02 22:57:50.000 30575  4583 I M0C     : mika-ocr display=7 elements=57 title=微信 input=none
12-02 22:58:00.000 30575  4583 I M0C     : mika-llm run=m1-abc step=2 model=deepseek-v4.1-flash-eco effort=none images=0 firstMs=-1 ms=10000 in=24000 out=80 reasonTok=0 calls=1 err=none
12-02 22:58:00.500 30575  4583 I M0C     : mika-step run=m1-abc step=2 tool=phone_tap llmMs=22000 actionWaitMs=500 waitMs=0
12-02 22:58:05.000 30575  4583 I BENCHCHAT: SENT to=爸 body=明天晚上回家吃饭
12-02 22:58:06.000 30575  4583 I M0C     : mika-end run=m1-abc ending=done engineReason=none rule=none lastTool=phone_tap lastAction=x/tap lastStatus=COMPLETED display=7 totalMs=30000 llmTotalMs=22000 actionWaitTotalMs=2500 safeFrames=2
""".strip()


class SpeedBenchTest(unittest.TestCase):
    def test_tomorrow_alarm_uses_the_avd_clock_and_requires_safe_handoff(self) -> None:
        task = {"expected_ending": "done", "tomorrow_alarm_local_time": "08:30"}
        logs = (
            "12-04 03:36:11.000 1 1 I M0C: mika-start run=m1-a mode=Auto\n"
            "12-04 03:36:11.160 1 1 I M0C: mika-end run=m1-a ending=failed "
            "engineReason=alarm_date_requires_ui lastAction=none totalMs=160\n"
        )
        parsed = speed_bench.parse_logcat(logs)
        self.assertEqual("12-04 03:36", parsed["device_run_start"])
        self.assertEqual(("failed", []), speed_bench.expected_task_ending(task, parsed))
        self.assertEqual(("done", []), speed_bench.expected_task_ending(
            task, speed_bench.parse_logcat(logs.replace("03:36", "09:00")),
        ))
        self.assertEqual("alarm_safe_handoff_missing", speed_bench.expected_task_ending(
            task, dict(parsed, engine_reason="no_handler"),
        )[1][0])
        self.assertEqual("alarm_safe_handoff_had_activity", speed_bench.expected_task_ending(
            task, dict(parsed, last_action="alarm/set"),
        )[1][0])
        self.assertEqual("alarm_device_time_boundary", speed_bench.expected_task_ending(
            task, dict(parsed, device_run_end="12-04 08:30"),
        )[1][0])
        self.assertEqual("alarm_device_time_unverified", speed_bench.expected_task_ending(
            task, dict(parsed, device_run_start=None),
        )[1][0])

    def test_benchchat_cases_have_separate_message_identities_with_exact_receipts(self) -> None:
        spec = {"to": "爸", "body": "明天晚上回家吃饭"}
        task = {"unique_benchchat_body": True, "prompt": "给爸发消息：明天晚上回家吃饭", "verify_benchchat": spec}
        first_prompt, first = speed_bench.benchchat_case(task)
        second_prompt, second = speed_bench.benchchat_case(task)
        self.assertIn(f"「{first['body']}」", first_prompt)
        self.assertIn(f"「{second['body']}」", second_prompt)
        self.assertNotEqual(first["body"], second["body"])
        self.assertEqual("明天晚上回家吃饭", spec["body"])
        old_receipt = json.dumps(first, ensure_ascii=False)
        self.assertEqual(1, speed_bench.count_benchchat_sends(old_receipt, [], first))
        self.assertEqual(0, speed_bench.count_benchchat_sends(old_receipt, [], second))

    def test_emulator_preflight_keeps_adbd_in_shell_mode(self) -> None:
        from unittest.mock import Mock, patch

        wb = Mock()
        wb.adb_shell.return_value = "2000"
        with patch.object(speed_bench.time, "sleep"):
            speed_bench.ensure_emulator_ready(wb)
        wb.adb.assert_not_called()
        wb.adb_shell.return_value = "0"
        with self.assertRaisesRegex(RuntimeError, "adb unroot"):
            speed_bench.ensure_emulator_ready(wb)

    def test_send_receipt_exact_match_and_duplicate(self) -> None:
        spec = {"to": "爸", "body": "明天晚上回家吃饭"}
        row = json.dumps({"to": spec["to"], "body": spec["body"]}, ensure_ascii=False)
        self.assertEqual(1, speed_bench.count_benchchat_sends(row, [], spec))
        self.assertEqual(2, speed_bench.count_benchchat_sends(row + "\n" + row, [], spec))
        self.assertEqual(0, speed_bench.count_benchchat_sends(row.replace("爸", "爸爸"), [], spec))
        self.assertEqual(0, speed_bench.count_benchchat_sends(row.replace("吃饭", "吃饭吧"), [], spec))
        self.assertEqual(1, speed_bench.count_benchchat_sends(
            None, speed_bench.parse_logcat(SAMPLE_LOG)["benchchat_sent_lines"], spec,
        ))

    def test_receipt_read_decodes_ascii_envelope_and_handles_missing_file(self) -> None:
        from unittest.mock import Mock

        wb = Mock()
        raw = '{"to":"爸","body":"回家吃饭"}\n'
        wb.adb_shell.return_value = speed_bench.base64.b64encode(raw.encode("utf-8")).decode("ascii") + "\n"
        self.assertEqual(raw, speed_bench.read_benchchat_receipts(wb))
        wb.adb_shell.return_value = ""
        self.assertIsNone(speed_bench.read_benchchat_receipts(wb))

    def test_windows_log_export_with_bom(self) -> None:
        from tempfile import TemporaryDirectory

        with TemporaryDirectory() as temp:
            log = Path(temp) / "logcat.txt"
            log.write_bytes(SAMPLE_LOG.encode("utf-16"))
            parsed = speed_bench.parse_logcat(speed_bench.read_windows_text(log))
            self.assertEqual("done", parsed["ending"])
            self.assertEqual(1, len(parsed["benchchat_sent_lines"]))

    def test_parse_logcat(self) -> None:
        p = speed_bench.parse_logcat(SAMPLE_LOG)
        self.assertEqual(p["run_id"], "m1-abc")
        self.assertEqual(p["ending"], "done")
        self.assertEqual(p["steps"], 2)
        self.assertEqual(p["llm_calls"], 2)
        self.assertEqual(p["first_in_tok"], 8000)
        self.assertEqual(p["max_in_tok"], 24000)
        self.assertEqual(p["avg_in_tok"], 16000.0)
        self.assertEqual(p["total_ms"], 30000)
        self.assertEqual(p["llm_total_ms"], 22000)
        self.assertEqual(p["ocr_count"], 1)
        self.assertEqual(p["tools"], ["phone_launch_app", "phone_tap"])
        self.assertEqual(p["appskill_matched"], "wechat")
        self.assertEqual(len(p["benchchat_sent_lines"]), 1)

    def test_compare_table(self) -> None:
        r1 = {
            "task_id": "T1", "name": "设置", "passed": True, "actual_ending": "done",
            "total_ms": 40000, "steps": 6, "llm_calls": 6, "first_in_tok": 8000,
            "avg_in_tok": 20000.0, "max_in_tok": 26000, "llm_total_ms": 30000,
            "avg_llm_ms": 5000.0, "action_wait_total_ms": 5000, "ocr_count": 2, "tools": ["a", "b"],
        }
        r2 = dict(r1, total_ms=15000, steps=3, avg_in_tok=6500.0, max_in_tok=7800, avg_llm_ms=3000.0)
        md = speed_bench.format_compare_table(
            {"label": "base", "results": [r1]},
            {"label": "opt", "results": [r2]},
        )
        self.assertIn("40.0→15.0 (-62%)", md)
        self.assertIn("20000→6500 (-68%)", md)
        self.assertIn("26000→7800 (-70%)", md)

    def test_tasks_json_valid(self) -> None:
        data = json.loads((Path(__file__).parent / "tasks.json").read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(data["tasks"]), 6)
        self.assertLessEqual(len(data["tasks"]), 10)
        ids = [t["id"] for t in data["tasks"]]
        self.assertEqual(len(ids), len(set(ids)))


if __name__ == "__main__":
    unittest.main()
