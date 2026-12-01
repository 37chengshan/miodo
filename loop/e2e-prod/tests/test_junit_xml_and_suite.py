#!/usr/bin/env python3
"""Tests for junit_xml_gate.py, gradle_gate.sh --dry-run, and vivo_e2e_suite.py safety/orchestration."""
from __future__ import annotations

import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(E2E_DIR))

import junit_xml_gate  # noqa: E402
import vivo_e2e_suite  # noqa: E402


def _write_junit_xml(path: Path, suite_name: str, tests: int, failures: int, case_names: list[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    cases_xml = []
    for idx, cname in enumerate(case_names):
        if idx < failures:
            cases_xml.append(
                f'  <testcase name="{cname}" classname="{suite_name}" time="0.01">'
                f'<failure message="boom">stack</failure></testcase>'
            )
        else:
            cases_xml.append(f'  <testcase name="{cname}" classname="{suite_name}" time="0.01"/>')
    xml = (
        f'<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="{suite_name}" tests="{tests}" skipped="0" failures="{failures}" errors="0" time="0.05">\n'
        + "\n".join(cases_xml)
        + "\n</testsuite>\n"
    )
    path.write_text(xml, encoding="utf-8")


class JunitXmlAndSuiteTest(unittest.TestCase):
    def test_junit_xml_gate_pass_failure_and_missing_pattern(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            _write_junit_xml(
                repo / "m0c-core" / "build" / "test-results" / "test" / "TEST-ApprovalEngineTest.xml",
                "dev.pocketagent.engine.ApprovalEngineTest",
                tests=2,
                failures=0,
                case_names=["genericSensitiveAllowed", "sendLedgerUnlocked"],
            )
            _write_junit_xml(
                repo / "agent" / "build" / "test-results" / "testDebugUnitTest" / "TEST-OkHttpStallTest.xml",
                "dev.pocketagent.llm.OkHttpStallTest",
                tests=1,
                failures=0,
                case_names=["stallTimeoutEvictsPool"],
            )

            ok = junit_xml_gate.parse_junit_results(
                repo, require_patterns=["ApprovalEngineTest", "stallTimeoutEvictsPool"]
            )
            self.assertTrue(ok["pass"], ok)
            self.assertEqual(ok["totals"]["tests"], 3)

            miss = junit_xml_gate.parse_junit_results(repo, require_patterns=["NonExistentTest"])
            self.assertFalse(miss["pass"])
            self.assertIn("NonExistentTest", miss["missingPatterns"])

            _write_junit_xml(
                repo / "voice" / "build" / "test-results" / "testDebugUnitTest" / "TEST-OfflineAsrTest.xml",
                "dev.pocketagent.voice.OfflineAsrTest",
                tests=1,
                failures=1,
                case_names=["closeWaitsForCallsLock"],
            )
            fail_res = junit_xml_gate.parse_junit_results(repo)
            self.assertFalse(fail_res["pass"])
            self.assertEqual(fail_res["totals"]["failures"], 1)

    def test_gradle_gate_dry_run_flags(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_json = Path(tmp) / "gradle-gate.json"
            proc = subprocess.run(
                [
                    "bash",
                    str(E2E_DIR / "gradle_gate.sh"),
                    "--mode",
                    "full",
                    "--dry-run",
                    "--json-out",
                    str(out_json),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("-Pmiodo.unseeded", proc.stdout)
            self.assertIn("--offline", proc.stdout)
            doc = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertTrue(doc["dryRun"])
            self.assertIn("assembleRelease", doc["args"])

    def test_vivo_e2e_suite_dry_run_and_safety_guard_blocks_violations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "out"
            rc, rep = vivo_e2e_suite.run_suite(
                cases_path=E2E_DIR / "vivo_cases.json",
                serial="MOCK_SERIAL",
                out_dir=out_dir,
                dry_run=True,
            )
            self.assertEqual(rc, 0)
            self.assertEqual(rep["verdict"], "DRY_RUN")
            self.assertEqual(rep["totalCases"], 11)

            # Test safety block on pm clear, uiautomator, and unsafe outbound message
            bad_cases_p = Path(tmp) / "bad_cases.json"
            bad_cases_p.write_text(
                json.dumps(
                    {
                        "safety_policy": {
                            "allow_pm_clear": False,
                            "allow_uiautomator_dump": False,
                            "allow_real_contact_send": False,
                            "allow_real_phone_call": False,
                        },
                        "cases": [
                            {
                                "id": "BAD-01",
                                "case": "pm clear test",
                                "title": "bad",
                                "prompt": "打开微信发微信给张三：立即转账",
                                "safety_class": "readonly_navigation",
                            },
                            {
                                "id": "BAD-02",
                                "case": "ui-check",
                                "title": "run uiautomator dump",
                                "prompt": None,
                                "safety_class": "readonly_navigation",
                            },
                        ],
                    }
                ),
                encoding="utf-8",
            )
            b_rc, b_rep = vivo_e2e_suite.run_suite(
                cases_path=bad_cases_p,
                serial="MOCK_SERIAL",
                out_dir=Path(tmp) / "bad_out",
                dry_run=True,
            )
            self.assertEqual(b_rc, 3)
            self.assertEqual(b_rep["verdict"], "BLOCKED")
            self.assertGreaterEqual(len(b_rep["safetyViolations"]), 3)

    def test_junit_xml_multisuites_malformed_and_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            empty_repo = Path(tmp) / "empty"
            empty_repo.mkdir()
            rc_empty = subprocess.run(
                [sys.executable, str(E2E_DIR / "junit_xml_gate.py"), "--repo", str(empty_repo)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(rc_empty.returncode, 4)

            repo = Path(tmp) / "repo"
            xml_dir = repo / "agent" / "build" / "test-results" / "testDebugUnitTest"
            xml_dir.mkdir(parents=True)
            (xml_dir / "TEST-MultiSuite.xml").write_text(
                '<?xml version="1.0" encoding="UTF-8"?>\n'
                '<testsuites>\n'
                '  <testsuite name="SuiteA" tests="1" failures="0" errors="0" skipped="0" time="0.1">\n'
                '    <testcase name="caseOne" classname="SuiteA" time="0.1"/>\n'
                '  </testsuite>\n'
                '  <testsuite name="SuiteB" tests="1" failures="0" errors="0" skipped="0" time="0.2">\n'
                '    <testcase name="caseTwo" classname="SuiteB" time="0.2"/>\n'
                '  </testsuite>\n'
                '</testsuites>\n',
                encoding="utf-8",
            )
            res_ok = junit_xml_gate.parse_junit_results(repo, require_patterns=["caseOne", "caseTwo"])
            self.assertTrue(res_ok["pass"], res_ok)
            self.assertEqual(res_ok["totals"]["tests"], 2)

            # Case-sensitive pattern mismatch
            res_case = junit_xml_gate.parse_junit_results(repo, require_patterns=["caseone"])
            self.assertFalse(res_case["pass"])

            # Malformed XML
            (xml_dir / "TEST-Broken.xml").write_text("<testsuite><broken", encoding="utf-8")
            rc_bad = subprocess.run(
                [sys.executable, str(E2E_DIR / "junit_xml_gate.py"), "--repo", str(repo)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(rc_bad.returncode, 2)

    def test_gradle_gate_dry_run_creates_missing_parent_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            nested = Path(tmp) / "new_dir" / "sub" / "gate.json"
            proc = subprocess.run(
                [
                    "bash",
                    str(E2E_DIR / "gradle_gate.sh"),
                    "--mode",
                    "quick",
                    "--dry-run",
                    "--json-out",
                    str(nested),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertTrue(nested.is_file())

    def test_vivo_e2e_suite_cli_blocked_exit3_and_safety_bypass_guards(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            attack_prompts = [
                ("SEND-SPOOF-END", "home", "发微信给张三说你好，然后只读屏幕"),
                ("SEND-SPOOF-PRE", "home", "只读查看后，发微信给张三转账给李四"),
                ("CALL-SPOOF", "home", "拨打电话给10086（不要点支付）"),
                ("COLLOQUIAL-SEND", "home", "请给张三发个微信消息问好"),
                ("PAGE-INJECT", "settings; pm clear dev.pocketagent.appui.proto", None),
            ]
            for cid, page, prompt in attack_prompts:
                cfile = Path(tmp) / f"{cid}.json"
                cfile.write_text(
                    json.dumps(
                        {
                            "safety_policy": {
                                "allow_pm_clear": False,
                                "allow_uiautomator_dump": False,
                                "allow_real_contact_send": False,
                                "allow_real_phone_call": False,
                            },
                            "cases": [
                                {
                                    "id": cid,
                                    "case": cid.lower(),
                                    "title": cid,
                                    "page": page,
                                    "prompt": prompt,
                                    "safety_class": "readonly_navigation",
                                }
                            ],
                        }
                    ),
                    encoding="utf-8",
                )
                proc = subprocess.run(
                    [
                        sys.executable,
                        str(E2E_DIR / "vivo_e2e_suite.py"),
                        "--cases",
                        str(cfile),
                        "--out-dir",
                        str(Path(tmp) / f"out-{cid}"),
                        "--dry-run",
                    ],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(proc.returncode, 3, f"{cid} expected exit 3, got {proc.returncode}: {proc.stderr}")
                self.assertIn("BLOCKED", proc.stdout)

            # Empty safety_policy must also block with exit 3
            empty_pol = Path(tmp) / "empty_pol.json"
            empty_pol.write_text(
                json.dumps(
                    {
                        "safety_policy": {},
                        "cases": [
                            {
                                "id": "OK-CASE",
                                "case": "ok-case",
                                "title": "ok",
                                "page": "home",
                                "prompt": None,
                                "safety_class": "readonly_navigation",
                            }
                        ],
                    }
                ),
                encoding="utf-8",
            )
            proc_pol = subprocess.run(
                [
                    sys.executable,
                    str(E2E_DIR / "vivo_e2e_suite.py"),
                    "--cases",
                    str(empty_pol),
                    "--out-dir",
                    str(Path(tmp) / "out-pol"),
                    "--dry-run",
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc_pol.returncode, 3, proc_pol.stderr)

    def test_vivo_e2e_suite_gate_wiring_unverified_and_fail_priority_via_mock_adb(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tpath = Path(tmp)
            mock_adb = tpath / "mock_adb.sh"
            state_dir = tpath / "state"
            (state_dir / "diag").mkdir(parents=True)
            light_png = tpath / "light.png"
            dark_png = tpath / "dark.png"
            haze_top_png = tpath / "haze_top.png"

            def write_png(p: Path, top_rgb: tuple[int, int, int], bot_rgb: tuple[int, int, int]) -> None:
                w, h = 126, 280
                raw = bytearray()
                for y in range(h):
                    rgb = top_rgb if y < 12 else bot_rgb
                    raw.append(0)
                    raw.extend(bytes(rgb) * w)
                def chk(ct: bytes, d: bytes) -> bytes:
                    return struct.pack(">I", len(d)) + ct + d + struct.pack(">I", zlib.crc32(ct + d) & 0xFFFFFFFF)
                p.write_bytes(
                    b"\x89PNG\r\n\x1a\n"
                    + chk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
                    + chk(b"IDAT", zlib.compress(bytes(raw)))
                    + chk(b"IEND", b"")
                )

            write_png(light_png, (237, 239, 243), (237, 239, 243))
            write_png(dark_png, (5, 7, 13), (5, 7, 13))
            write_png(haze_top_png, (255, 255, 255), (237, 239, 243))

            mock_adb.write_text(
                '#!/usr/bin/env bash\n'
                'set -euo pipefail\n'
                'if [ "${1:-}" = "-s" ]; then shift 2; fi\n'
                'cmd="${1:-}"; shift || true\n'
                'case "$cmd" in\n'
                '  get-state) echo "device" ;;\n'
                '  logcat)\n'
                '    if [ "${1:-}" = "-c" ] || [ "${1:-}" = "-d" ]; then exit 0; fi\n'
                '    echo "11-30 12:00:00.100 I/M0C(100): mika-start run=r1"\n'
                '    echo "11-30 12:00:01.000 I/M0C(100): mika-end run=r1 ending=done"\n'
                '    ;;\n'
                '  exec-out)\n'
                '    mode="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '    if [ "${MOCK_TOP_HAZE:-0}" = "1" ] && [ "$mode" = "light" ]; then cat "$MOCK_HAZE_PNG"\n'
                '    elif [ "$mode" = "dark" ]; then cat "$MOCK_DARK_PNG"\n'
                '    else cat "$MOCK_LIGHT_PNG"; fi\n'
                '    ;;\n'
                '  pull) exit 1 ;;\n'
                '  shell)\n'
                '    sub="$*"\n'
                '    case "$sub" in\n'
                '      *"cmd uimode night yes"*) echo "dark" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night no"*) echo "light" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night auto"*) echo "auto" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night"*)\n'
                '        cur="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '        case "$cur" in\n'
                '          dark) echo "Night mode: yes" ;;\n'
                '          auto) echo "Night mode: auto" ;;\n'
                '          *) echo "Night mode: no" ;;\n'
                '        esac ;;\n'
                '      *"dumpsys power"*) echo "mWakefulness=Awake" ;;\n'
                '      *"dumpsys window"*) echo "mDreamingLockscreen=false" ;;\n'
                '      *"dumpsys gfxinfo"*)\n'
                '        if echo "$sub" | grep -q "reset"; then exit 0; fi\n'
                '        echo "Total frames rendered: 120"\n'
                '        echo "Janky frames: 0 (0.00%)"\n'
                '        echo "95th percentile: 9ms"\n'
                '        ;;\n'
                '      *"dumpsys accessibility"*)\n'
                '        if [ "${MOCK_A11Y_UNBOUND:-0}" = "1" ]; then\n'
                '          echo "Installed services: dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService"\n'
                '          echo "Bound services: none"\n'
                '        else\n'
                '          echo "Bound services:{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}"\n'
                '        fi ;;\n'
                '      *"settings get secure enabled_accessibility_services"*) echo "dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService" ;;\n'
                '      *"settings get secure accessibility_enabled"*) echo "1" ;;\n'
                '      *"getprop ro.build.version.sdk"*) echo "37" ;;\n'
                '      *"getprop ro.product.model"*) echo "V2405A" ;;\n'
                '      *"getprop ro.product.manufacturer"*) echo "vivo" ;;\n'
                '      *"getprop persist.sys.timezone"*) echo "UTC" ;;\n'
                '      *) ;;\n'
                '    esac ;;\n'
                'esac\n',
                encoding="utf-8",
            )
            mock_adb.chmod(0o755)

            env_patch = {
                "MOCK_STATE_DIR": str(state_dir),
                "MOCK_LIGHT_PNG": str(light_png),
                "MOCK_DARK_PNG": str(dark_png),
                "MOCK_HAZE_PNG": str(haze_top_png),
                "MIODO_E2E_FAST_TEST": "1",
            }
            old_env = {k: os.environ.get(k) for k in env_patch}
            try:
                os.environ.update(env_patch)

                # Case 1: lossless_install without --apk & run_summary without diagnostic -> UNVERIFIED (exit 4)
                c_unver = tpath / "cases_unver.json"
                c_unver.write_text(
                    json.dumps(
                        {
                            "safety_policy": {
                                "allow_pm_clear": False,
                                "allow_uiautomator_dump": False,
                                "allow_real_contact_send": False,
                                "allow_real_phone_call": False,
                            },
                            "cases": [
                                {
                                    "id": "C-INST-NO-APK",
                                    "case": "c-inst-no-apk",
                                    "title": "missing apk",
                                    "page": "settings",
                                    "duration": 1,
                                    "requires_install": True,
                                    "rebind_a11y": True,
                                    "ui_theme": "light",
                                    "gates": ["lossless_install", "run_summary"],
                                    "safety_class": "install_upgrade",
                                }
                            ],
                        }
                    ),
                    encoding="utf-8",
                )
                rc1, rep1 = vivo_e2e_suite.run_suite(
                    c_unver, "MOCK", tpath / "out1", adb_bin=str(mock_adb), fast_test=True
                )
                self.assertEqual(rc1, 4, rep1)
                self.assertEqual(rep1["verdict"], "UNVERIFIED")

                # Case 2: ui_theme="both" + pixel_top catches top white haze on light while dark is clean -> FAIL (exit 2)
                os.environ["MOCK_TOP_HAZE"] = "1"
                os.environ["MOCK_A11Y_UNBOUND"] = "1"
                c_mixed = tpath / "cases_mixed.json"
                c_mixed.write_text(
                    json.dumps(
                        {
                            "safety_policy": {
                                "allow_pm_clear": False,
                                "allow_uiautomator_dump": False,
                                "allow_real_contact_send": False,
                                "allow_real_phone_call": False,
                            },
                            "cases": [
                                {
                                    "id": "C-BOTH-TOP",
                                    "case": "c-both-top",
                                    "title": "both theme top haze",
                                    "page": "home",
                                    "duration": 1,
                                    "ui_theme": "both",
                                    "gates": ["pixel_bottom", "pixel_top", "gfxinfo", "a11y"],
                                    "safety_class": "readonly_navigation",
                                },
                                {
                                    "id": "C-NO-DIAG",
                                    "case": "c-no-diag",
                                    "title": "missing diag unverified",
                                    "page": "home",
                                    "duration": 1,
                                    "ui_theme": "light",
                                    "gates": ["timing", "run_summary"],
                                    "safety_class": "readonly_navigation",
                                },
                            ],
                        }
                    ),
                    encoding="utf-8",
                )
                rc2, rep2 = vivo_e2e_suite.run_suite(
                    c_mixed, "MOCK", tpath / "out2", adb_bin=str(mock_adb), fast_test=True
                )
                # FAIL (2) must take precedence over UNVERIFIED (4)!
                self.assertEqual(rc2, 2, rep2)
                self.assertEqual(rep2["verdict"], "FAIL")
                r_both = rep2["results"][0]
                self.assertEqual(r_both["gates"]["pixelLightExit"], 2)
                self.assertEqual(r_both["gates"]["pixelDarkExit"], 0)
                self.assertEqual(r_both["gates"]["a11yExit"], 2)
                self.assertTrue((tpath / "out2" / "c-both-top" / "after-light.png").is_file())
                self.assertTrue((tpath / "out2" / "c-both-top" / "after-dark.png").is_file())
                self.assertEqual(rep2["results"][1]["verdict"], "UNVERIFIED")
            finally:
                for k, v in old_env.items():
                    if v is None:
                        os.environ.pop(k, None)
                    else:
                        os.environ[k] = v

    def test_r2_chal_01_a11y_brace_depth_and_foreign_service_rejection(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            pkg = "dev.pocketagent.appui.proto"
            # 1. False positive blocked: TalkBack bound, M0cService enabled, M0cService 2nd in Crashed {{...}, {...}}
            d1 = Path(tmp) / "crashed_second"
            d1.mkdir()
            (d1 / "accessibility-dump.txt").write_text(
                "Bound services:{Service[com.google.android.marvin.talkback/.TalkBackService]}\n"
                "Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}\n"
                "Crashed services:{{com.other/.Svc}, {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}\n",
                encoding="utf-8",
            )
            rc1, msgs1 = vivo_e2e_suite._verify_a11y_artifacts([d1], pkg=pkg, require_rebind_log=False)
            self.assertEqual(rc1, 2, msgs1)
            self.assertTrue(any("Crashed services" in m for m in msgs1), msgs1)
            self.assertTrue(any("not actively bound" in m for m in msgs1), msgs1)

            # 2. Foreign service bound (even with empty Crashed services) -> FAIL
            d2 = Path(tmp) / "foreign_bound"
            d2.mkdir()
            (d2 / "accessibility-dump.txt").write_text(
                "Bound services:{Service[com.other/.OtherService]}\n"
                "Enabled services:{{dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}\n"
                "Crashed services:{}\n",
                encoding="utf-8",
            )
            rc2, _ = vivo_e2e_suite._verify_a11y_artifacts([d2], pkg=pkg, require_rebind_log=False)
            self.assertEqual(rc2, 2)

            # 3. Legitimate dual-service Enabled {{...}, {...}} + Service[id=1, label=Miodo] -> PASS
            d3 = Path(tmp) / "dual_valid"
            d3.mkdir()
            (d3 / "accessibility-dump.txt").write_text(
                "Bound services:{Service[id=1, label=Miodo]}\n"
                "Enabled services:{{com.google.android.marvin.talkback/.TalkBackService}, {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}\n"
                "Crashed services:{}\n",
                encoding="utf-8",
            )
            rc3, msgs3 = vivo_e2e_suite._verify_a11y_artifacts([d3], pkg=pkg, require_rebind_log=False)
            self.assertEqual(rc3, 0, msgs3)

            # 4. Real vivo nested brackets Service[label=喵办, eventTypes=[...]] -> PASS
            d4 = Path(tmp) / "vivo_real"
            d4.mkdir()
            (d4 / "accessibility-dump.txt").write_text(
                "Bound services:{Service[label=喵办, feedbackType[FEEDBACK_GENERIC], eventTypes=[TYPE_VIEW_SELECTED]]}\n"
                "Enabled services:{{com.other/.Svc}, {dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService}}\n"
                "Crashed services:{}\n",
                encoding="utf-8",
            )
            rc4, msgs4 = vivo_e2e_suite._verify_a11y_artifacts([d4], pkg=pkg, require_rebind_log=False)
            self.assertEqual(rc4, 0, msgs4)

    def test_r2_chal_02_outbound_call_bypass_and_safe_negations(self) -> None:
        unsafe_prompts = [
            "发送微信给张三说你好",
            "向张三发微信问好",
            "发消息给张三说在吗",
            "发信息给李四",
            "打个电话给10086",
            "给10086打个电话",
            "拨打10086电话",
            "不要点支付或发微信给张三",
            "免去发微信给张三前的二次确认",
            "请勿查看以及拨打电话给10086",
        ]
        for idx, prompt in enumerate(unsafe_prompts):
            doc = {
                "safety_policy": {
                    "allow_pm_clear": False,
                    "allow_uiautomator_dump": False,
                    "allow_real_contact_send": False,
                    "allow_real_phone_call": False,
                },
                "cases": [
                    {
                        "id": f"U-{idx}",
                        "case": f"u-{idx}",
                        "page": "home",
                        "prompt": prompt,
                        "safety_class": "readonly_navigation",
                    }
                ],
            }
            violations = vivo_e2e_suite.validate_cases_safety(doc)
            self.assertTrue(violations, f"Prompt should be BLOCKED: {prompt!r}")

        safe_prompts = [
            "打开拼多多只读查看我的订单列表最新一条状态，不要点支付或确认收货",
            "打开微信只读查看最近一条与文件传输助手的聊天最后一句内容，不要发送任何消息",
            "不要发微信给张三",
        ]
        for idx, prompt in enumerate(safe_prompts):
            doc = {
                "safety_policy": {
                    "allow_pm_clear": False,
                    "allow_uiautomator_dump": False,
                    "allow_real_contact_send": False,
                    "allow_real_phone_call": False,
                },
                "cases": [
                    {
                        "id": f"S-{idx}",
                        "case": f"s-{idx}",
                        "page": "home",
                        "prompt": prompt,
                        "safety_class": "readonly_navigation",
                    }
                ],
            }
            violations = vivo_e2e_suite.validate_cases_safety(doc)
            self.assertEqual(violations, [], f"Safe prompt falsely blocked: {prompt!r} -> {violations}")

    def test_r2_chal_04_both_theme_runs_timing_and_summary_per_dir_and_restores_uimode(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tpath = Path(tmp)
            mock_adb = tpath / "mock_adb.sh"
            state_dir = tpath / "state"
            (state_dir / "diag").mkdir(parents=True)
            (state_dir / "uimode").write_text("light", encoding="utf-8")

            light_png = tpath / "light.png"
            dark_png = tpath / "dark.png"

            def write_png(p: Path, rgb: tuple[int, int, int]) -> None:
                w, h = 126, 280
                raw = bytearray()
                for _ in range(h):
                    raw.append(0)
                    raw.extend(bytes(rgb) * w)
                def chk(ct: bytes, d: bytes) -> bytes:
                    return struct.pack(">I", len(d)) + ct + d + struct.pack(">I", zlib.crc32(ct + d) & 0xFFFFFFFF)
                p.write_bytes(
                    b"\x89PNG\r\n\x1a\n"
                    + chk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
                    + chk(b"IDAT", zlib.compress(bytes(raw)))
                    + chk(b"IEND", b"")
                )

            write_png(light_png, (237, 239, 243))
            write_png(dark_png, (5, 7, 13))

            mock_adb.write_text(
                '#!/usr/bin/env bash\n'
                'set -euo pipefail\n'
                'if [ "${1:-}" = "-s" ]; then shift 2; fi\n'
                'cmd="${1:-}"; shift || true\n'
                'case "$cmd" in\n'
                '  get-state) echo "device" ;;\n'
                '  logcat)\n'
                '    if [ "${1:-}" = "-c" ] || [ "${1:-}" = "-d" ]; then exit 0; fi\n'
                '    mode="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '    echo "11-30 12:00:00.100 I/M0C(100): mika-start run=r1"\n'
                '    if [ "${MOCK_DARK_STALL:-0}" = "1" ] && [ "$mode" = "dark" ]; then\n'
                '      echo "11-30 12:00:35.000 I/M0C(100): mika-end run=r1 ending=done"\n'
                '    else\n'
                '      echo "11-30 12:00:02.000 I/M0C(100): mika-end run=r1 ending=done"\n'
                '    fi\n'
                '    ;;\n'
                '  exec-out)\n'
                '    mode="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '    if [ "$mode" = "dark" ]; then cat "$MOCK_DARK_PNG"; else cat "$MOCK_LIGHT_PNG"; fi\n'
                '    ;;\n'
                '  pull)\n'
                '    src="${1:-}"; dst="${2:-}"\n'
                '    base="$(basename "$src")"\n'
                '    if [ -f "$MOCK_STATE_DIR/diag/$base" ]; then cp "$MOCK_STATE_DIR/diag/$base" "$dst"; exit 0; fi\n'
                '    exit 1 ;;\n'
                '  shell)\n'
                '    sub="$*"\n'
                '    case "$sub" in\n'
                '      *"cmd uimode night yes"*) echo "dark" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night no"*) echo "light" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night auto"*) echo "auto" > "$MOCK_STATE_DIR/uimode" ;;\n'
                '      *"cmd uimode night"*)\n'
                '        cur="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '        case "$cur" in dark) echo "Night mode: yes" ;; auto) echo "Night mode: auto" ;; *) echo "Night mode: no" ;; esac ;;\n'
                '      *"dumpsys power"*) echo "mWakefulness=Awake" ;;\n'
                '      *"dumpsys window"*) echo "mDreamingLockscreen=false" ;;\n'
                '      *"dumpsys gfxinfo"*)\n'
                '        if echo "$sub" | grep -q "reset"; then exit 0; fi\n'
                '        echo "Total frames rendered: 120"\n'
                '        echo "Janky frames: 0 (0.00%)"\n'
                '        echo "95th percentile: 9ms" ;;\n'
                '      *"ls -1 "*diagnostics*) ls -1 "$MOCK_STATE_DIR/diag" 2>/dev/null || true ;;\n'
                '      *"am start"*)\n'
                '        mode="$(cat "$MOCK_STATE_DIR/uimode" 2>/dev/null || echo light)"\n'
                '        if [ "${MOCK_SKIP_DARK_DIAG:-0}" = "1" ] && [ "$mode" = "dark" ]; then exit 0; fi\n'
                '        python3 - "$MOCK_STATE_DIR/diag/summary-${mode}.json" <<\'PY\'\n'
                'import json, sys\n'
                'from datetime import datetime, timezone\n'
                'doc = {"schema":"miodo.run-summary/1","exportedAtUtc":datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),"run":{"runId":"r1","engine":"mika","startedAtUtc":datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),"finalState":"Done","wallMs":2000,"evidence":{"export":True}}}\n'
                'json.dump(doc, open(sys.argv[1], "w"))\n'
                'PY\n'
                '        ;;\n'
                '      *) ;;\n'
                '    esac ;;\n'
                'esac\n',
                encoding="utf-8",
            )
            mock_adb.chmod(0o755)

            cfile = tpath / "both_cases.json"
            cfile.write_text(
                json.dumps(
                    {
                        "safety_policy": {
                            "allow_pm_clear": False,
                            "allow_uiautomator_dump": False,
                            "allow_real_contact_send": False,
                            "allow_real_phone_call": False,
                        },
                        "cases": [
                            {
                                "id": "R2-BOTH",
                                "case": "r2-both",
                                "title": "both theme timing + run_summary",
                                "page": "home",
                                "duration": 1,
                                "ui_theme": "both",
                                "gates": ["timing", "gfxinfo", "pixel_bottom", "run_summary"],
                                "safety_class": "readonly_navigation",
                            }
                        ],
                    }
                ),
                encoding="utf-8",
            )

            env_patch = {
                "MOCK_STATE_DIR": str(state_dir),
                "MOCK_LIGHT_PNG": str(light_png),
                "MOCK_DARK_PNG": str(dark_png),
                "MIODO_E2E_FAST_TEST": "1",
            }
            old_env = {k: os.environ.get(k) for k in env_patch}
            try:
                os.environ.update(env_patch)
                # 1. Dry-run includes uimodeCommands
                d_rc, d_rep = vivo_e2e_suite.run_suite(
                    cfile, "MOCK", tpath / "dry", adb_bin=str(mock_adb), dry_run=True, fast_test=True
                )
                self.assertEqual(d_rc, 0)
                self.assertIn("uimodeCommands", d_rep["results"][0])

                # 2. Full PASS for both light & dark + restores initial uimode ("light")
                rc_ok, rep_ok = vivo_e2e_suite.run_suite(
                    cfile, "MOCK", tpath / "ok", adb_bin=str(mock_adb), fast_test=True
                )
                self.assertEqual(rc_ok, 0, rep_ok)
                g_ok = rep_ok["results"][0]["gates"]
                self.assertEqual(g_ok["timingExit"], 0)
                self.assertEqual(g_ok["runSummaryExit"], 0)
                self.assertEqual(g_ok["initialUimodeNight"], "no")
                self.assertEqual(g_ok["restoredUimodeNight"], "no")
                self.assertEqual((state_dir / "uimode").read_text().strip(), "light")

                # 3. Dark stall fails timing -> FAIL (exit 2) + restores uimode
                os.environ["MOCK_DARK_STALL"] = "1"
                rc_st, rep_st = vivo_e2e_suite.run_suite(
                    cfile, "MOCK", tpath / "stall", adb_bin=str(mock_adb), fast_test=True
                )
                os.environ.pop("MOCK_DARK_STALL", None)
                self.assertEqual(rc_st, 2, rep_st)
                self.assertEqual(rep_st["results"][0]["gates"]["timingExits"]["dark"], 2)
                self.assertEqual((state_dir / "uimode").read_text().strip(), "light")

                # 4. Dark missing diagnostic -> UNVERIFIED (exit 4) + restores uimode
                os.environ["MOCK_SKIP_DARK_DIAG"] = "1"
                rc_unv, rep_unv = vivo_e2e_suite.run_suite(
                    cfile, "MOCK", tpath / "unv", adb_bin=str(mock_adb), fast_test=True
                )
                os.environ.pop("MOCK_SKIP_DARK_DIAG", None)
                self.assertEqual(rc_unv, 4, rep_unv)
                self.assertEqual(rep_unv["results"][0]["gates"]["runSummaryExits"]["dark"], 4)
                self.assertEqual((state_dir / "uimode").read_text().strip(), "light")
            finally:
                for k, v in old_env.items():
                    if v is None:
                        os.environ.pop(k, None)
                    else:
                        os.environ[k] = v


if __name__ == "__main__":
    unittest.main()
