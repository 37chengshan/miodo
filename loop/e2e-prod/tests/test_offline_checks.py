#!/usr/bin/env python3
"""Fixture-based tests for offline_checks.py (PASS baseline & negative security/compliance violations)."""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(E2E_DIR))

import offline_checks  # noqa: E402


def _make_clean_repo(root: Path, init_git: bool = True) -> None:
    (root / "NOTICE").write_text("Mika Apache-2.0\nMikaRun.kt\n", encoding="utf-8")
    (root / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c").mkdir(parents=True)
    (root / "m0c-lib" / "src" / "main" / "AndroidManifest.xml").write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '  <uses-permission android:name="android.permission.WRITE_SECURE_SETTINGS" />\n'
        "</manifest>\n",
        encoding="utf-8",
    )
    (root / "m0c-lib" / "build.gradle.kts").write_text(
        'dependencies { implementation(project(":m0c-core")) }\n',
        encoding="utf-8",
    )
    (root / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c" / "CleanService.kt").write_text(
        "package dev.pocketagent.m0c\nclass CleanService\n",
        encoding="utf-8",
    )
    (root / "appui" / "src" / "main" / "java" / "dev" / "pocketagent" / "appui").mkdir(parents=True)
    (root / "appui" / "src" / "main" / "AndroidManifest.xml").write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android">\n'
        "  <application />\n"
        "</manifest>\n",
        encoding="utf-8",
    )
    (root / "appui" / "src" / "main" / "java" / "dev" / "pocketagent" / "appui" / "MainActivity.kt").write_text(
        "package dev.pocketagent.appui\n"
        "fun setup(w: Any) {\n"
        "  isNavigationBarContrastEnforced = false\n"
        "  isStatusBarContrastEnforced = false\n"
        "}\n",
        encoding="utf-8",
    )
    (root / "appui" / "build.gradle.kts").write_text(
        "android {\n"
        '  defaultConfig { applicationId = "dev.pocketagent.appui.proto"; ndk { abiFilters += "arm64-v8a" } }\n'
        '  androidResources { noCompress += listOf("webp", "mp4") }\n'
        "}\n"
        '// -Pmiodo.unseeded\nval u = providers.gradleProperty("miodo.unseeded")\n',
        encoding="utf-8",
    )
    if init_git:
        subprocess.run(["git", "init"], cwd=str(root), capture_output=True, check=True)
        subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=str(root), check=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=str(root), check=True)
        subprocess.run(["git", "add", "."], cwd=str(root), capture_output=True, check=True)
        subprocess.run(["git", "commit", "-m", "init"], cwd=str(root), capture_output=True, check=True)


def _build_synthetic_apk(apk_path: Path, abi: str = "arm64-v8a", mp4_compress: int = zipfile.ZIP_STORED) -> None:
    with zipfile.ZipFile(apk_path, "w") as zf:
        zf.writestr(f"lib/{abi}/libsherpa.so", b"\x7fELF" + b"\x00" * 32)
        zi = zipfile.ZipInfo("assets/mascot/miodo/idle.mp4")
        zi.compress_type = mp4_compress
        zf.writestr(zi, b"\x00\x00\x00\x18ftypmp42" * 10)
        zf.writestr("META-INF/CERT.RSA", b"FAKECERT")


class OfflineChecksTest(unittest.TestCase):
    def test_clean_repo_and_valid_apk_pass(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            apk = Path(tmp) / "app.apk"
            _build_synthetic_apk(apk)

            with mock.patch.object(offline_checks, "_find_apksigner", return_value=None):
                report = offline_checks.run_all_checks(repo, apk=apk, max_apk_mb=10.0, skip_motion_audit=True)
            self.assertTrue(report["pass"], f"Expected PASS, got failed={report['failedIds']}: {report}")

    def test_apk_apksigner_baseline_sha_match_and_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            apk = Path(tmp) / "signed.apk"
            _build_synthetic_apk(apk)

            fake_proc = subprocess.CompletedProcess(
                args=["apksigner"],
                returncode=0,
                stdout="Signer #1 certificate SHA-256 digest: aabbccdd11223344\n",
                stderr="",
            )
            with mock.patch.object(offline_checks, "_find_apksigner", return_value="/mock/apksigner"):
                with mock.patch("subprocess.run", return_value=fake_proc):
                    ok = offline_checks.check_apk(apk, max_apk_mb=10.0, baseline_sha="AABBCCDD11223344")
                    self.assertTrue(ok["pass"], ok)
                    bad = offline_checks.check_apk(apk, max_apk_mb=10.0, baseline_sha="deadbeef")
                    self.assertFalse(bad["pass"])
                    self.assertIn("mismatch", " ".join(bad["violations"]))

    def test_tracked_forbidden_file_and_hardcoded_secret_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            (repo / "local.properties").write_text("sdk.dir=/fake\n", encoding="utf-8")
            subprocess.run(["git", "add", "local.properties"], cwd=str(repo), check=True)

            agent_src = repo / "agent" / "src" / "main" / "java" / "dev" / "pocketagent"
            agent_src.mkdir(parents=True)
            fake_key = "sk-" + "testSecretKey1234567890"
            (agent_src / "Leak.kt").write_text(f'val k = "{fake_key}"\n', encoding="utf-8")

            report = offline_checks.run_all_checks(repo, skip_motion_audit=True)
            self.assertFalse(report["pass"])
            self.assertIn("R4-SEC-01", report["failedIds"])

    def test_pairing_code_log_and_poki_isolation_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            (repo / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c" / "PairingCodeReader.kt").write_text(
                'fun read(pairingCode: String) { Log.i("M0C", "code=$pairingCode") }\n',
                encoding="utf-8",
            )
            (repo / "appui" / "src" / "main" / "java" / "dev" / "pocketagent" / "appui" / "ThreadsDrawer.swift").write_text(
                "// PolyForm Noncommercial\n",
                encoding="utf-8",
            )
            report = offline_checks.run_all_checks(repo, skip_motion_audit=True)
            self.assertIn("R4-SEC-01", report["failedIds"])
            self.assertIn("R4-SEC-02", report["failedIds"])

    def test_missing_notice_and_reverse_import_and_manifest_gates_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            # Missing NOTICE registration for newly ported Mika file
            agent_src = repo / "agent" / "src" / "main" / "java" / "dev" / "pocketagent"
            agent_src.mkdir(parents=True)
            (agent_src / "NewPorted.kt").write_text(
                "/** Portions derived from wangzan101/Mika (Apache-2.0) */\nclass NewPorted\n",
                encoding="utf-8",
            )
            # Reverse import in m0c-lib
            (repo / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c" / "BadImport.kt").write_text(
                "import dev.pocketagent.agent.EngineSession\nclass BadImport\n",
                encoding="utf-8",
            )
            # Remove WRITE_SECURE_SETTINGS and add SYSTEM_ALERT_WINDOW
            (repo / "m0c-lib" / "src" / "main" / "AndroidManifest.xml").write_text("<manifest/>\n", encoding="utf-8")
            (repo / "appui" / "src" / "main" / "AndroidManifest.xml").write_text(
                '<manifest><uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/></manifest>\n',
                encoding="utf-8",
            )

            report = offline_checks.run_all_checks(repo, skip_motion_audit=True)
            self.assertIn("R4-SEC-03", report["failedIds"])
            self.assertIn("T1-F08-01", report["failedIds"])
            self.assertIn("T1-F05-01", report["failedIds"])
            self.assertIn("T1-F08-02", report["failedIds"])

    def test_apk_bad_abi_and_compressed_mp4_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)
            apk = Path(tmp) / "bad.apk"
            _build_synthetic_apk(apk, abi="armeabi-v7a", mp4_compress=zipfile.ZIP_DEFLATED)

            report = offline_checks.run_all_checks(repo, apk=apk, skip_motion_audit=True)
            self.assertFalse(report["pass"])
            self.assertIn("R4-SEC-10", report["failedIds"])

    def test_bypass_hardening_redact_multiline_pairing_notice_fqn_and_mascot_limit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            _make_clean_repo(repo)

            # 1. "redact" in comment must NOT exempt hardcoded sk- key
            agent_src = repo / "agent" / "src" / "main" / "java" / "dev" / "pocketagent"
            agent_src.mkdir(parents=True)
            fake_key = "sk-proj-" + "RealLiveSecretKey987654321"
            (agent_src / "SecretBypass.kt").write_text(
                f'val k = "{fake_key}" // TODO: redact later\n',
                encoding="utf-8",
            )

            # 2. Non-pairing file with multiline Log.d + Log.wtf pairing/pinCode
            m0c_dir = repo / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c"
            (m0c_dir / "DeviceCare.kt").write_text(
                'fun f(pinCode: String, pairingCode: String) {\n'
                '  Log.i("M0C", "pin=$pinCode")\n'
                '  Log.wtf(\n    "M0C",\n    "code=$pairingCode"\n  )\n'
                '}\n',
                encoding="utf-8",
            )

            # 3. NOTICE basename collision: NOTICE mentions upstream/Main.kt, repo adds m0c-lib/.../Main.kt
            (repo / "NOTICE").write_text("Mika Apache-2.0\nupstream/foo/Main.kt\n", encoding="utf-8")
            (m0c_dir / "Main.kt").write_text(
                "// Ported from wangzan101/Mika\nclass Main\n",
                encoding="utf-8",
            )

            # 4. m0c-lib fully-qualified reference without import (must fail T1-F08-01),
            # while string literal package ID must NOT trigger
            (m0c_dir / "FqnBypass.kt").write_text(
                'const val P = "dev.pocketagent.appui.proto:inbox"\n'
                'val cls = dev.pocketagent.agent.EngineSession::class\n',
                encoding="utf-8",
            )

            # 5. Oversized mascot asset in APK (> 1.0 MB)
            big_apk = Path(tmp) / "big.apk"
            with zipfile.ZipFile(big_apk, "w") as zf:
                zf.writestr("lib/arm64-v8a/libsherpa.so", b"\x7fELF" + b"\x00" * 16)
                zi = zipfile.ZipInfo("assets/mascot/miodo/huge.mp4")
                zi.compress_type = zipfile.ZIP_STORED
                zf.writestr(zi, b"\x00" * (2 * 1024 * 1024))
                zf.writestr("META-INF/CERT.RSA", b"CERT")

            with mock.patch.object(offline_checks, "_find_apksigner", return_value=None):
                report = offline_checks.run_all_checks(
                    repo,
                    apk=big_apk,
                    max_apk_mb=20.0,
                    max_mascot_mb=1.0,
                    skip_motion_audit=True,
                )
            self.assertIn("R4-SEC-01", report["failedIds"])
            self.assertIn("R4-SEC-03", report["failedIds"])
            self.assertIn("T1-F08-01", report["failedIds"])
            self.assertIn("R4-SEC-10", report["failedIds"])
            sec01 = next(c for c in report["checks"] if c["id"] == "R4-SEC-01")
            self.assertTrue(any("SecretBypass.kt" in v for v in sec01["violations"]), sec01["violations"])
            self.assertTrue(any("DeviceCare.kt:2" in v for v in sec01["violations"]), sec01["violations"])
            self.assertTrue(any("DeviceCare.kt:3" in v for v in sec01["violations"]), sec01["violations"])

    def test_motion_audit_fixture_pass_and_fail(self) -> None:
        motion_sh = E2E_DIR.parents[1] / "loop" / "tools" / "motion-audit.sh"
        self.assertTrue(motion_sh.is_file())
        with tempfile.TemporaryDirectory() as tmp:
            ok_dir = Path(tmp) / "ok"
            ok_dir.mkdir()
            (ok_dir / "GoodMotion.kt").write_text(
                "val s = spring<Float>()\n"
                "val d = tween<Float>(durationMillis = 300) // ambient\n",
                encoding="utf-8",
            )
            p_ok = subprocess.run(["bash", str(motion_sh), str(ok_dir)], capture_output=True, text=True, check=False)
            self.assertEqual(p_ok.returncode, 0, p_ok.stdout + p_ok.stderr)

            bad_dir = Path(tmp) / "bad"
            bad_dir.mkdir()
            (bad_dir / "BadMotion.kt").write_text(
                "val d = tween<Float>(durationMillis = 300)\n",
                encoding="utf-8",
            )
            p_bad = subprocess.run(["bash", str(motion_sh), str(bad_dir)], capture_output=True, text=True, check=False)
            self.assertNotEqual(p_bad.returncode, 0)
            self.assertIn("BadMotion.kt", p_bad.stdout + p_bad.stderr)


    def test_r2_chal_03_comments_nested_logs_templates_and_clean_block_comments(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            # 1. Negative cases: tail // [redacted], nested parens Log.d, ${...} template & multiline dot FQN
            bad_repo = Path(tmp) / "bad_repo"
            bad_repo.mkdir()
            _make_clean_repo(bad_repo, init_git=False)

            agent_src = bad_repo / "agent" / "src" / "main" / "java" / "dev" / "pocketagent"
            agent_src.mkdir(parents=True)
            sneaky_sk = "sk-proj-" + "LiveBypassSecret1234567890"
            (agent_src / "Sneaky.kt").write_text(
                f'val realKey = "{sneaky_sk}" // [redacted]\n',
                encoding="utf-8",
            )
            (agent_src / "LogNested.kt").write_text(
                'fun f(pinCode: String) {\n'
                '  Log.d("M0C", tagPrefix() + "pairingCode=$pinCode")\n'
                '}\n',
                encoding="utf-8",
            )
            m0c_dir = bad_repo / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c"
            (m0c_dir / "FqnMultiline.kt").write_text(
                'val s = "ref=${dev.pocketagent.agent.EngineSession.TAG}"\n'
                'val c = dev.pocketagent.agent\n'
                '  .EngineSession::class\n',
                encoding="utf-8",
            )
            rep_bad = offline_checks.run_all_checks(bad_repo, skip_motion_audit=True)
            self.assertIn("R4-SEC-01", rep_bad["failedIds"], rep_bad)
            self.assertIn("T1-F08-01", rep_bad["failedIds"], rep_bad)
            sec01 = next(c for c in rep_bad["checks"] if c["id"] == "R4-SEC-01")
            self.assertTrue(any("Sneaky.kt:1" in v for v in sec01["violations"]), sec01["violations"])
            self.assertTrue(any("LogNested.kt:2" in v for v in sec01["violations"]), sec01["violations"])
            f08 = next(c for c in rep_bad["checks"] if c["id"] == "T1-F08-01")
            self.assertGreaterEqual(len(f08["violations"]), 2, f08["violations"])

            # 2. Positive case: block comment without leading * + pure literal pairingCode prompt
            clean_repo = Path(tmp) / "clean_repo"
            clean_repo.mkdir()
            _make_clean_repo(clean_repo, init_git=False)
            clean_m0c = clean_repo / "m0c-lib" / "src" / "main" / "java" / "dev" / "pocketagent" / "m0c"
            revoked_sk = "sk-proj-" + "ExampleCommentedOut123456"
            (clean_m0c / "CleanDoc.kt").write_text(
                "/*\n"
                "Architecture note: previously used dev.pocketagent.agent.EngineSession\n"
                f"Example revoked token: {revoked_sk}\n"
                'println("pairingCode=000000")\n'
                "*/\n"
                "fun check() {\n"
                '  val url = "https://example.com/v1"\n'
                '  Log.d("M0C", "pairingCode missing in shared prefs")\n'
                "}\n",
                encoding="utf-8",
            )
            rep_ok = offline_checks.run_all_checks(clean_repo, skip_motion_audit=True)
            self.assertTrue(rep_ok["pass"], f"Expected CleanDoc to PASS, got: {rep_ok}")


if __name__ == "__main__":
    unittest.main()
