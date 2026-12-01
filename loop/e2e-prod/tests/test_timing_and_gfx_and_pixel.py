#!/usr/bin/env python3
"""Tests for timing_parser.py, gfxinfo_gate.py, and ui_pixel_gate.py using synthetic logs & PNG images."""
from __future__ import annotations

import json
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(E2E_DIR))

import gfxinfo_gate  # noqa: E402
import timing_parser  # noqa: E402
import ui_pixel_gate  # noqa: E402


def _png_chunk(ctype: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + ctype + data + struct.pack(">I", zlib.crc32(ctype + data) & 0xFFFFFFFF)


def _write_synthetic_png(
    path: Path,
    width: int,
    height: int,
    top_rgb: tuple[int, int, int],
    body_rgb: tuple[int, int, int],
    bottom_rgb: tuple[int, int, int],
    bottom_start_y: int,
    top_end_y: int = 10,
    filter_type: int = 0,
) -> None:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)  # 8-bit RGB
    raw_rows = bytearray()
    prev = bytearray(width * 3)
    for y in range(height):
        if y < top_end_y:
            rgb = top_rgb
        elif y >= bottom_start_y:
            rgb = bottom_rgb
        else:
            rgb = body_rgb
        row_bytes = bytes(rgb) * width
        if filter_type == 0:
            raw_rows.append(0)
            raw_rows.extend(row_bytes)
        elif filter_type == 1:
            raw_rows.append(1)
            filt = bytearray(width * 3)
            for i in range(width * 3):
                left = row_bytes[i - 3] if i >= 3 else 0
                filt[i] = (row_bytes[i] - left) & 0xFF
            raw_rows.extend(filt)
        else:
            raise ValueError(f"Unsupported test filter_type={filter_type}")
        prev[:] = row_bytes

    idat = zlib.compress(bytes(raw_rows))
    png_bytes = b"\x89PNG\r\n\x1a\n" + _png_chunk(b"IHDR", ihdr) + _png_chunk(b"IDAT", idat) + _png_chunk(b"IEND", b"")
    path.write_bytes(png_bytes)


class TimingGfxPixelTest(unittest.TestCase):
    def test_timing_parser_fast_run_and_stall_reconnect_pass(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            log_p = Path(tmp) / "logcat-raw.txt"
            diag_p = Path(tmp) / "latest-diagnostic.json"
            log_p.write_text(
                "11-30 10:00:00.000 I/M0C(100): mika-start run=r1 engine=mika\n"
                "11-30 10:00:02.000 I/M0C(100): plan-ok t=1\n"
                "11-30 10:00:14.500 W/EngineSession(100): WaitReason.ModelSlow stalled 12.5s\n"
                "11-30 10:00:18.200 W/M0C(100): sse-stall evictAll reconnect attempt=1\n"
                "11-30 10:00:22.000 I/M0C(100): open_app com.android.settings\n"
                "11-30 10:00:25.000 I/M0C(100): mika-end run=r1 ending=done llm_ms=6000 action_ms=1200\n",
                encoding="utf-8",
            )
            diag_p.write_text(
                json.dumps(
                    {
                        "schema": "miodo.run-summary/1",
                        "run": {
                            "runId": "r1",
                            "wallMs": 25000,
                            "firstTokenMs": 1800,
                            "finalState": "Done",
                            "turns": [
                                {"turn": 1, "phase": "planner", "durationMs": 2000},
                                {"turn": 2, "phase": "act", "durationMs": 4000},
                            ],
                            "actions": [{"actionId": "a1", "durationMs": 1200}],
                        },
                    }
                ),
                encoding="utf-8",
            )
            res = timing_parser.analyze_timing(log_p, diag_p, max_silent_ms=25000)
            self.assertEqual(res["status"], "PASS")
            self.assertEqual(res["totalWallMs"], 25000)
            self.assertEqual(res["firstTokenMs"], 1800)
            self.assertEqual(res["plannerMs"], 2000)
            self.assertEqual(res["llmTotalMs"], 6000)
            self.assertEqual(res["actionTotalMs"], 1200)
            self.assertGreaterEqual(res["stallReconnectCount"], 1)
            self.assertGreater(res["speedupVs405s"], 15.0)

    def test_timing_parser_owner_wait_deducted_and_unreported_stall_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # Case A: 35s gap is inside mika-owner takeover -> PASS
            log_ok = Path(tmp) / "owner-wait.txt"
            log_ok.write_text(
                "11-30 10:00:00.000 I/M0C(1): mika-start run=r2\n"
                "11-30 10:00:01.000 I/M0C(1): mika-owner-takeover reason=login\n"
                "11-30 10:00:36.000 I/M0C(1): mika-owner-return pkg=com.eg back=ok\n"
                "11-30 10:00:38.000 I/M0C(1): mika-end run=r2 ending=done\n",
                encoding="utf-8",
            )
            res_ok = timing_parser.analyze_timing(log_ok, None, max_silent_ms=25000)
            self.assertEqual(res_ok["status"], "PASS")
            self.assertEqual(res_ok["ownerWaitMs"], 35000)
            self.assertLessEqual(res_ok["maxSilentGapMs"], 2000)

            # Case B: 28s silent hang without ModelSlow / stall warning -> FAIL (STALL_UNREPORTED)
            log_bad = Path(tmp) / "unreported-stall.txt"
            log_bad.write_text(
                "11-30 10:00:00.000 I/M0C(1): mika-start run=r3\n"
                "11-30 10:00:01.000 I/M0C(1): plan-ok t=1\n"
                "11-30 10:00:29.500 I/M0C(1): mika-end run=r3 ending=done\n",
                encoding="utf-8",
            )
            res_bad = timing_parser.analyze_timing(log_bad, None, max_silent_ms=25000)
            self.assertEqual(res_bad["status"], "FAIL")
            self.assertEqual(res_bad["failureCode"], "STALL_UNREPORTED")

    def test_gfxinfo_gate_pass_fail_unverified(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p_pass = Path(tmp) / "pass.txt"
            p_pass.write_text(
                "Total frames rendered: 3719\n"
                "Janky frames: 2 (0.05%)\n"
                "50th percentile: 5ms\n"
                "90th percentile: 9ms\n"
                "95th percentile: 10ms\n"
                "99th percentile: 12ms\n"
                "HISTOGRAM: 5ms=2448 8ms=122 9ms=232 19ms=6\n"
                "95th gpu percentile: 6ms\n",
                encoding="utf-8",
            )
            r_pass = gfxinfo_gate.evaluate_gfxinfo(p_pass)
            self.assertEqual(r_pass["verdict"], "PASS")
            self.assertEqual(r_pass["exitCode"], 0)
            self.assertEqual(r_pass["metrics"]["gt8msCount"], 238)

            p_jank = Path(tmp) / "jank.txt"
            p_jank.write_text(
                "Total frames rendered: 500\n"
                "Janky frames: 8 (1.60%)\n"
                "95th percentile: 11ms\n"
                "99th percentile: 15ms\n",
                encoding="utf-8",
            )
            r_jank = gfxinfo_gate.evaluate_gfxinfo(p_jank)
            self.assertEqual(r_jank["verdict"], "FAIL")
            self.assertEqual(r_jank["exitCode"], 2)

            p_p95 = Path(tmp) / "p95.txt"
            p_p95.write_text(
                "Total frames rendered: 500\n"
                "Janky frames: 1 (0.20%)\n"
                "95th percentile: 14ms\n"
                "99th percentile: 16ms\n",
                encoding="utf-8",
            )
            r_p95 = gfxinfo_gate.evaluate_gfxinfo(p_p95)
            self.assertEqual(r_p95["verdict"], "FAIL")
            self.assertEqual(r_p95["exitCode"], 2)

            p_low = Path(tmp) / "low.txt"
            p_low.write_text(
                "Total frames rendered: 40\n"
                "Janky frames: 0 (0.00%)\n"
                "95th percentile: 8ms\n",
                encoding="utf-8",
            )
            r_low = gfxinfo_gate.evaluate_gfxinfo(p_low, min_frames=100)
            self.assertEqual(r_low["verdict"], "UNVERIFIED")
            self.assertEqual(r_low["exitCode"], 4)

    def test_ui_pixel_gate_light_and_dark_and_white_bar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 126x280 proportional to 1260x2800 (bottom 63px -> y >= 274)
            light_pass = Path(tmp) / "light_pass.png"
            _write_synthetic_png(
                light_pass, 126, 280,
                top_rgb=(237, 239, 243),
                body_rgb=(237, 239, 243),
                bottom_rgb=(237, 239, 243),
                bottom_start_y=273,
                filter_type=1,  # Test Sub filter decoding too
            )
            rp = ui_pixel_gate.evaluate_ui_pixels(light_pass, theme="light")
            self.assertEqual(rp["verdict"], "PASS", rp)
            self.assertEqual(rp["exitCode"], 0)

            light_white_bar = Path(tmp) / "light_white_bar.png"
            _write_synthetic_png(
                light_white_bar, 126, 280,
                top_rgb=(255, 255, 255),
                body_rgb=(237, 239, 243),
                bottom_rgb=(255, 255, 255),
                bottom_start_y=273,
            )
            rf = ui_pixel_gate.evaluate_ui_pixels(light_white_bar, theme="light", top_rect=(0, 0, 126, 10))
            self.assertEqual(rf["verdict"], "FAIL")
            self.assertEqual(rf["exitCode"], 2)
            joined = " ".join(rf["violations"])
            self.assertIn("BOTTOM_WHITE_BAR_DETECTED", joined)
            self.assertIn("TOP_WHITE_HAZE_DETECTED", joined)

            dark_pass = Path(tmp) / "dark_pass.png"
            _write_synthetic_png(
                dark_pass, 126, 280,
                top_rgb=(5, 7, 13),
                body_rgb=(5, 7, 13),
                bottom_rgb=(5, 7, 13),
                bottom_start_y=273,
            )
            rd = ui_pixel_gate.evaluate_ui_pixels(dark_pass, theme="dark")
            self.assertEqual(rd["verdict"], "PASS", rd)

            dark_fail = Path(tmp) / "dark_fail.png"
            _write_synthetic_png(
                dark_fail, 126, 280,
                top_rgb=(5, 7, 13),
                body_rgb=(5, 7, 13),
                bottom_rgb=(255, 255, 255),
                bottom_start_y=273,
            )
            rdf = ui_pixel_gate.evaluate_ui_pixels(dark_fail, theme="dark")
            self.assertEqual(rdf["verdict"], "FAIL")

    def test_timing_parser_rejects_system_noise_keepalive_multi_gap_and_handles_cross_year(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. High-frequency W/libc noise + : keep-alive cannot mask a 28s unreported stall
            noisy_log = Path(tmp) / "noisy-stall.txt"
            lines = ["11-30 10:00:00.000 I/EngineSession(100): mika-start run=r_noise"]
            for sec in range(1, 28):
                lines.append(f"11-30 10:00:{sec:02d}.200 W/libc    (32491): Access denied finding property")
                lines.append(f"11-30 10:00:{sec:02d}.500 I/WifiService(1860): scan results=3")
                if sec in (8, 16, 24):
                    lines.append(f"11-30 10:00:{sec:02d}.800 D/OkHttp  (100): : keep-alive")
            lines.append("11-30 10:00:28.500 I/EngineSession(100): mika-end run=r_noise ending=done")
            noisy_log.write_text("\n".join(lines) + "\n", encoding="utf-8")

            cli = subprocess.run(
                [sys.executable, str(E2E_DIR / "timing_parser.py"), "--logcat", str(noisy_log)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(cli.returncode, 2, cli.stdout + cli.stderr)
            res_noisy = timing_parser.analyze_timing(noisy_log, None, max_silent_ms=25000)
            self.assertEqual(res_noisy["status"], "FAIL")
            self.assertEqual(res_noisy["failureCode"], "STALL_UNREPORTED")
            self.assertGreaterEqual(res_noisy["maxSilentGapMs"], 28000)

            # 2. First gap (30s) unreported, second gap (35s) reported -> MUST still FAIL
            two_gap = Path(tmp) / "two-gap.txt"
            two_gap.write_text(
                "11-30 10:00:00.000 I/M0C(100): mika-start run=r_two\n"
                "11-30 10:00:01.000 I/M0C(100): plan-ok t=1\n"
                "11-30 10:00:31.500 I/M0C(100): open_app com.android.settings\n"
                "11-30 10:01:06.500 W/EngineSession(100): WaitReason.ModelSlow stalled 35s\n"
                "11-30 10:01:08.000 I/M0C(100): mika-end run=r_two ending=done\n",
                encoding="utf-8",
            )
            res_two = timing_parser.analyze_timing(two_gap, None, max_silent_ms=25000)
            self.assertEqual(res_two["status"], "FAIL")
            self.assertEqual(res_two["failureCode"], "STALL_UNREPORTED")
            self.assertEqual(len(res_two["unreportedSilentGaps"]), 1)

            # 3. System noise only without app events or diagnostic -> NO_EVIDENCE FAIL
            sys_only = Path(tmp) / "sys-only.txt"
            sys_only.write_text(
                "11-30 10:00:00.000 W/libc(1): Access denied\n"
                "11-30 10:00:05.000 D/SurfaceFlinger(2): vsync\n",
                encoding="utf-8",
            )
            res_sys = timing_parser.analyze_timing(sys_only, None)
            self.assertEqual(res_sys["status"], "FAIL")
            self.assertEqual(res_sys["failureCode"], "NO_EVIDENCE")

            # 4. Cross-year midnight 12-31 23:59:50 -> 01-01 00:00:15 = 25000ms
            xyear = Path(tmp) / "cross-year.txt"
            xyear.write_text(
                "12-31 23:59:50.000 I/M0C(100): mika-start run=r_ny\n"
                "01-01 00:00:02.000 I/M0C(100): plan-ok t=1\n"
                "01-01 00:00:15.000 I/M0C(100): mika-end run=r_ny ending=done\n",
                encoding="utf-8",
            )
            res_ny = timing_parser.analyze_timing(xyear, None, max_silent_ms=25000)
            self.assertEqual(res_ny["status"], "PASS", res_ny)
            self.assertEqual(res_ny["totalWallMs"], 25000)
            self.assertEqual(res_ny["effectiveWallMs"], 25000)

    def test_gfxinfo_multi_window_selects_largest_window_block(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "multi.txt"
            p.write_text(
                "** Graphics info for pid 100 [com.small.overlay] **\n"
                "Total frames rendered: 10\n"
                "Janky frames: 0 (0.00%)\n"
                "95th percentile: 5ms\n"
                "\n"
                "** Graphics info for pid 200 [dev.pocketagent.appui.proto] **\n"
                "Total frames rendered: 500\n"
                "Janky frames: 25 (5.00%)\n"
                "95th percentile: 22ms\n"
                "99th percentile: 30ms\n",
                encoding="utf-8",
            )
            res = gfxinfo_gate.evaluate_gfxinfo(p)
            self.assertEqual(res["verdict"], "FAIL")
            self.assertEqual(res["exitCode"], 2)
            self.assertEqual(res["metrics"]["totalFrames"], 500)
            self.assertEqual(res["metrics"]["p95Ms"], 22.0)

    def test_ui_pixel_gate_catches_50pct_white_scrim_and_10px_strip_and_default_tolerance_16(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. 540x1200 with 50% white scrim [246, 247, 249] at bottom
            scrim = Path(tmp) / "scrim.png"
            _write_synthetic_png(
                scrim, 540, 1200,
                top_rgb=(237, 239, 243),
                body_rgb=(237, 239, 243),
                bottom_rgb=(246, 247, 249),
                bottom_start_y=1173,
            )
            r_scrim = ui_pixel_gate.evaluate_ui_pixels(scrim, theme="light")
            self.assertEqual(r_scrim["tolerance"], 16.0)
            self.assertEqual(r_scrim["verdict"], "FAIL", r_scrim)
            self.assertEqual(r_scrim["exitCode"], 2)

            # 2. 540x1200 with 10px pure white strip at very bottom (y >= 1190)
            strip = Path(tmp) / "strip10px.png"
            _write_synthetic_png(
                strip, 540, 1200,
                top_rgb=(237, 239, 243),
                body_rgb=(237, 239, 243),
                bottom_rgb=(255, 255, 255),
                bottom_start_y=1190,
            )
            r_strip = ui_pixel_gate.evaluate_ui_pixels(strip, theme="light")
            self.assertEqual(r_strip["verdict"], "FAIL", r_strip)
            self.assertEqual(r_strip["exitCode"], 2)

    def test_r2_chal_05_scrim_3px_divider_top_white_bar_f7f8fa_and_dark_haze(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. Bottom 30% & 40% white scrim -> FAIL (BOTTOM_WHITE_SCRIM_DETECTED)
            for name, rgb in (("scrim30", (242, 244, 247)), ("scrim40", (244, 245, 248))):
                p = Path(tmp) / f"{name}.png"
                _write_synthetic_png(
                    p, 126, 280,
                    top_rgb=(237, 239, 243),
                    body_rgb=(237, 239, 243),
                    bottom_rgb=rgb,
                    bottom_start_y=273,
                )
                r = ui_pixel_gate.evaluate_ui_pixels(p, theme="light")
                self.assertEqual(r["verdict"], "FAIL", f"{name} should FAIL: {r}")
                self.assertIn("BOTTOM_WHITE_SCRIM_DETECTED", " ".join(r["violations"]))

            # 2. Normal 3px white card divider at bottom on 1260x2800-tall (126x2800) & 540x1200 -> PASS
            for w, h, div_y1, div_y2 in ((126, 2800, 2740, 2742), (126, 1200, 1176, 1178)):
                div3 = Path(tmp) / f"div3_{h}.png"
                raw = bytearray()
                for y in range(h):
                    rgb = (250, 250, 250) if div_y1 <= y <= div_y2 else (237, 239, 243)
                    raw.append(0)
                    raw.extend(bytes(rgb) * w)
                ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
                div3.write_bytes(
                    b"\x89PNG\r\n\x1a\n"
                    + _png_chunk(b"IHDR", ihdr)
                    + _png_chunk(b"IDAT", zlib.compress(bytes(raw)))
                    + _png_chunk(b"IEND", b"")
                )
                r_div = ui_pixel_gate.evaluate_ui_pixels(div3, theme="light")
                self.assertEqual(r_div["verdict"], "PASS", f"3px divider (h={h}) should PASS: {r_div}")

            # 3. Top 41% pure white #FFFFFF status bar occlusion -> FAIL (TOP_WHITE_BAR_DETECTED)
            top41 = Path(tmp) / "top41.png"
            _write_synthetic_png(
                top41, 126, 280,
                top_rgb=(255, 255, 255),
                body_rgb=(237, 239, 243),
                bottom_rgb=(237, 239, 243),
                bottom_start_y=273,
                top_end_y=5,  # 5 / 12 = 41.7% of top_rect (0,0,126,12)
            )
            r_top41 = ui_pixel_gate.evaluate_ui_pixels(top41, theme="light", top_rect=(0, 0, 126, 12))
            self.assertEqual(r_top41["verdict"], "FAIL", r_top41)
            self.assertIn("TOP_WHITE_BAR_DETECTED", " ".join(r_top41["violations"]))

            # 4. Normal #F7F8FA light top bar (54.9% and 100%) -> PASS
            top_f7 = Path(tmp) / "top_f7f8fa.png"
            _write_synthetic_png(
                top_f7, 126, 280,
                top_rgb=(247, 248, 250),
                body_rgb=(237, 239, 243),
                bottom_rgb=(237, 239, 243),
                bottom_start_y=273,
                top_end_y=12,
            )
            r_f7 = ui_pixel_gate.evaluate_ui_pixels(top_f7, theme="light", top_rect=(0, 0, 126, 12))
            self.assertEqual(r_f7["verdict"], "PASS", f"#F7F8FA top bar should PASS: {r_f7}")

            # 5. Dark mode top gray-white haze (200,200,200) -> FAIL (TOP_HAZE_OR_COLOR_MISMATCH)
            dark_haze = Path(tmp) / "dark_haze.png"
            _write_synthetic_png(
                dark_haze, 126, 280,
                top_rgb=(200, 200, 200),
                body_rgb=(5, 7, 13),
                bottom_rgb=(5, 7, 13),
                bottom_start_y=273,
                top_end_y=12,
            )
            r_dh = ui_pixel_gate.evaluate_ui_pixels(dark_haze, theme="dark", top_rect=(0, 0, 126, 12))
            self.assertEqual(r_dh["verdict"], "FAIL", r_dh)
            self.assertIn("TOP_HAZE_OR_COLOR_MISMATCH", " ".join(r_dh["violations"]))

    def test_r2_chal_06_reconnect_config_noise_and_deadlock_after_modelslow(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. config reconnectPolicy=none / reconnectEnabled=false must NOT reset silence or count as stall warning
            cfg_log = Path(tmp) / "reconnect-config.txt"
            cfg_log.write_text(
                "11-30 10:00:00.000 I/M0C(100): mika-start run=r_cfg\n"
                "11-30 10:00:01.000 I/M0C(100): plan-ok t=1\n"
                "11-30 10:00:10.000 D/M0C(100): config reconnectPolicy=none\n"
                "11-30 10:00:20.000 D/M0C(100): config reconnectEnabled=false\n"
                "11-30 10:00:30.000 I/M0C(100): mika-end run=r_cfg ending=done\n",
                encoding="utf-8",
            )
            res_cfg = timing_parser.analyze_timing(cfg_log, None, max_silent_ms=25000)
            self.assertEqual(res_cfg["status"], "FAIL", res_cfg)
            self.assertEqual(res_cfg["failureCode"], "STALL_UNREPORTED")
            self.assertEqual(res_cfg["stallReconnectCount"], 0)
            self.assertEqual(res_cfg["stallWarningCount"], 0)

            # 2. Single WaitReason.ModelSlow followed by 53s (> 2 * max_silent_ms) deadlock -> DEADLOCK_AFTER_STALL FAIL
            deadlock_log = Path(tmp) / "deadlock-after-stall.txt"
            deadlock_log.write_text(
                "11-30 10:00:00.000 I/M0C(100): mika-start run=r_dead\n"
                "11-30 10:00:12.000 W/EngineSession(100): WaitReason.ModelSlow\n"
                "11-30 10:01:05.000 I/M0C(100): mika-end run=r_dead ending=done\n",
                encoding="utf-8",
            )
            res_dead = timing_parser.analyze_timing(deadlock_log, None, max_silent_ms=25000)
            self.assertEqual(res_dead["status"], "FAIL", res_dead)
            self.assertEqual(res_dead["failureCode"], "DEADLOCK_AFTER_STALL")
            self.assertEqual(len(res_dead["deadlockAfterStallGaps"]), 1)
            self.assertFalse(res_dead["maxSilentGapReported"])


if __name__ == "__main__":
    unittest.main()
