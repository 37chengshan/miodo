#!/usr/bin/env python3
"""Multi-case real-device E2E suite orchestrator for Miodo-Prod-1130.

Enforces R4 static safety guards before executing any case, coordinates vivo-record-driver.sh,
lossless_install_check.sh, timing_parser.py, gfxinfo_gate.py, ui_pixel_gate.py, motion-audit.sh,
accessibility dump verification, and loop/f7/run-summary.py.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import struct
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

FORBIDDEN_TOOL_RE = re.compile(r"\b(?:pm\s+clear|uiautomator|phonedriver)\b", re.IGNORECASE)

# Detect unsafe outbound actions unless locally negated in the same clause
UNSAFE_SEND_OR_CALL_RE = re.compile(
    r"(?:发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)给|"
    r"给[^\n，,。.;；!！?？]{1,16}?发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)?|"
    r"向[^\n，,。.;；!！?？]{1,16}?发(?:送)?(?:个|条|一条)?(?:微信|短信|消息|信息)|"
    r"发送(?:任何)?(?:微信|短信|消息|信息)(?!按钮|开关|栏|图标)|"
    r"(?:拨)?打(?:个|一通|通)?电话给|"
    r"(?:给|向)[^\n，,。.;；!！?？]{1,16}?(?:拨)?打(?:个|一通|通)?电话|"
    r"拨打[^\n，,。.;；!！?？]{0,16}?电话|"
    r"立即支付|确认收货|转账给)"
)
LOCAL_NEGATION_RE = re.compile(
    r"(?:不要|禁止|切勿|严禁|不可|不得|请勿|无需|不用|别|不能|零真实)(?:点|去|触发|进行|随便|随意)?$"
)
SAFE_PAGE_RE = re.compile(r"^[A-Za-z0-9_.-]+$")

_VERDICT_RANK = {
    "PASS": 1,
    "UNVERIFIED": 2,
    "BLOCKED": 3,
    "FAIL": 4,
}
_VERDICT_EXIT = {
    "PASS": 0,
    "FAIL": 2,
    "BLOCKED": 3,
    "UNVERIFIED": 4,
}


def _combine_verdict(current: str, candidate: str) -> str:
    if _VERDICT_RANK.get(candidate, 4) > _VERDICT_RANK.get(current, 1):
        return candidate
    return current


def _rc_to_verdict(rc: int) -> str:
    if rc == 0:
        return "PASS"
    if rc == 3:
        return "BLOCKED"
    if rc == 4:
        return "UNVERIFIED"
    return "FAIL"


def _has_local_negation(text: str, match_start: int, matched_text: str = "") -> bool:
    prefix = text[max(0, match_start - 20) : match_start]
    clause = re.split(r"[，,。.;；!！?？\n()（）]", prefix)[-1]
    if matched_text == "确认收货" and re.search(
        r"(?:不要|禁止|切勿|严禁|不可|不得|请勿|无需|不用|别|不能)点?支付或$",
        clause,
    ):
        return True
    if re.search(r"(?:或|以及|并|但|然后|再)", clause):
        sub_after_conj = re.split(r"(?:或|以及|并|但|然后|再)", clause)[-1]
        return bool(LOCAL_NEGATION_RE.search(sub_after_conj))
    return bool(LOCAL_NEGATION_RE.search(clause))


def validate_cases_safety(cases_doc: dict[str, Any]) -> list[str]:
    violations: list[str] = []
    policy = cases_doc.get("safety_policy")
    if not isinstance(policy, dict):
        violations.append("safety_policy is missing or not an object")
    else:
        for flag in (
            "allow_pm_clear",
            "allow_uiautomator_dump",
            "allow_real_contact_send",
            "allow_real_phone_call",
        ):
            if policy.get(flag) is not False:
                violations.append(f"safety_policy.{flag} must be explicitly false")

    for case in cases_doc.get("cases") or []:
        cid = case.get("id", "unknown")
        page_val = str(case.get("page") or "")
        if page_val and not SAFE_PAGE_RE.fullmatch(page_val):
            violations.append(f"{cid}: invalid or injectable page field={page_val!r}")

        fields_to_scan = [
            str(case.get("case") or ""),
            str(case.get("title") or ""),
            page_val,
            str(case.get("prompt") or ""),
            str(case.get("notes") or ""),
            " ".join(str(x) for x in (case.get("taps") or [])),
            " ".join(str(x) for x in (case.get("swipes") or [])),
        ]
        blob = " ".join(fields_to_scan)
        if FORBIDDEN_TOOL_RE.search(blob):
            violations.append(f"{cid}: forbidden tool/command pattern detected in case definition")

        prompt = str(case.get("prompt") or "")
        if prompt:
            for m in UNSAFE_SEND_OR_CALL_RE.finditer(prompt):
                if not _has_local_negation(prompt, m.start(), m.group(0)):
                    violations.append(f"{cid}: unsafe real-world outbound/payment/call prompt: {prompt!r}")
                    break

        if case.get("safety_class") not in {
            "readonly_navigation",
            "readonly_cross_app",
            "controlled_target",
            "install_upgrade",
        }:
            violations.append(f"{cid}: invalid or missing safety_class={case.get('safety_class')!r}")

    return violations


def _build_driver_cmd(
    e2e_dir: Path,
    case: dict[str, Any],
    serial: str,
    case_out: Path,
    apk: Path | None,
    allow_install_flag: bool,
    fast_test: bool,
) -> list[str]:
    cname = case["case"]
    cmd = [
        "bash",
        str(e2e_dir / "vivo-record-driver.sh"),
        "--serial",
        serial,
        "--case",
        cname,
        "--duration",
        str(case.get("duration", 20)),
        "--out",
        str(case_out),
    ]
    if allow_install_flag and case.get("requires_install") and apk is not None:
        cmd.extend(["--install", str(apk)])
    elif case.get("rebind_a11y") or case.get("requires_install"):
        cmd.append("--rebind-a11y")
    if case.get("page"):
        cmd.extend(["--page", str(case["page"])])
    if case.get("prompt"):
        cmd.extend(["--prompt", str(case["prompt"])])
        tap_send = case.get("tap_send")
        if isinstance(tap_send, list) and len(tap_send) == 2:
            cmd.extend(["--tap-send", str(tap_send[0]), str(tap_send[1])])
    for tp in case.get("taps") or []:
        cmd.extend(["--tap", str(tp)])
    for sw in case.get("swipes") or []:
        cmd.extend(["--swipe", str(sw)])
    if case.get("wait_end"):
        cmd.append("--wait-end")
    if fast_test:
        cmd.append("--fast-test")
    return cmd


def _png_dimensions(path: Path) -> tuple[int, int] | None:
    try:
        hdr = path.read_bytes()[:24]
        if len(hdr) >= 24 and hdr[:8] == b"\x89PNG\r\n\x1a\n" and hdr[12:16] == b"IHDR":
            w, h = struct.unpack(">II", hdr[16:24])
            if w > 0 and h > 0:
                return w, h
    except OSError:
        pass
    return None


def _compute_top_rect_arg(img_path: Path) -> str:
    dims = _png_dimensions(img_path)
    if dims is None:
        return "0,0,1260,120"
    w, h = dims
    top_h = max(1, round(h * 120 / 2800))
    return f"0,0,{w},{top_h}"


def _extract_brace_block(text: str, key: str) -> str:
    parts: list[str] = []
    for m in re.finditer(rf"{re.escape(key)}[ \t]*", text):
        idx = m.end()
        if idx < len(text) and text[idx] == "{":
            depth = 0
            i = idx
            n = len(text)
            while i < n:
                ch = text[i]
                if ch == "{":
                    depth += 1
                elif ch == "}":
                    depth -= 1
                    if depth == 0:
                        break
                i += 1
            inner = text[idx + 1 : i] if depth == 0 else text[idx + 1 :]
        else:
            line_end = text.find("\n", idx)
            inner = text[idx : len(text) if line_end == -1 else line_end]
        inner = inner.strip()
        if inner:
            parts.append(inner)
    return " ".join(parts)


def _extract_service_entries(bound_str: str) -> list[str]:
    entries: list[str] = []
    pos = 0
    marker = "Service["
    n = len(bound_str)
    while True:
        idx = bound_str.find(marker, pos)
        if idx == -1:
            break
        depth = 0
        i = idx + len("Service")
        start = i + 1
        while i < n:
            ch = bound_str[i]
            if ch == "[":
                depth += 1
            elif ch == "]":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        entries.append(bound_str[start:i] if depth == 0 else bound_str[start:])
        pos = i + 1
    return entries


def _verify_a11y_artifacts(
    case_out_dirs: list[Path],
    pkg: str,
    require_rebind_log: bool,
) -> tuple[int, list[str]]:
    errors: list[str] = []
    unverified_reasons: list[str] = []

    if require_rebind_log:
        rebind_logs = [d / "a11y-rebind.log" for d in case_out_dirs if (d / "a11y-rebind.log").is_file()]
        if not rebind_logs:
            unverified_reasons.append("missing a11y-rebind.log")
        else:
            for rlog in rebind_logs:
                txt = rlog.read_text(encoding="utf-8", errors="ignore")
                if "WARNING: Failed to verify accessibility service rebind" in txt:
                    errors.append(f"{rlog}: accessibility rebind failed")
                elif "Accessibility rebound OK" not in txt:
                    errors.append(f"{rlog}: missing 'Accessibility rebound OK'")

    dumps = [d / "accessibility-dump.txt" for d in case_out_dirs if (d / "accessibility-dump.txt").is_file()]
    if not dumps:
        unverified_reasons.append("missing accessibility-dump.txt")
    else:
        for dump_p in dumps:
            a11y_text = dump_p.read_text(encoding="utf-8", errors="ignore")
            if not a11y_text.strip():
                unverified_reasons.append(f"{dump_p}: empty accessibility-dump.txt")
                continue
            bound_str = _extract_brace_block(a11y_text, "Bound services:")
            enabled_str = _extract_brace_block(a11y_text, "Enabled services:")
            crashed_str = _extract_brace_block(a11y_text, "Crashed services:")

            crashed_hit = ("M0cService" in crashed_str) or (pkg in crashed_str)
            if crashed_hit:
                errors.append(f"{dump_p}: M0cService listed in Crashed services")

            if re.search(r"accessibility_enabled\s*=\s*(?:0|false)\b", a11y_text, re.IGNORECASE):
                errors.append(f"{dump_p}: accessibility_enabled is disabled")

            bound_nonempty = bool(bound_str) and bound_str.lower() not in {"none", "null", "{}"}
            direct_bound = ("M0cService" in bound_str) or (pkg in bound_str)
            enabled_has_target = ("M0cService" in enabled_str) or (pkg in enabled_str)

            anon_label_bound = False
            if not direct_bound and bound_nonempty and enabled_has_target and not crashed_hit:
                for svc in _extract_service_entries(bound_str):
                    if "M0cService" in svc or pkg in svc:
                        direct_bound = True
                        break
                    has_foreign_pkg = bool(
                        re.search(r"(?:[A-Za-z_][A-Za-z0-9_]*\.[A-Za-z_][A-Za-z0-9_.]*|/)", svc)
                    )
                    if has_foreign_pkg:
                        continue
                    m_lbl = re.search(r"\blabel=([^,\]]+)", svc)
                    if m_lbl:
                        lbl = m_lbl.group(1).strip()
                        if lbl in {"Miodo", "喵办", "M0cService", pkg}:
                            anon_label_bound = True
                            break
                    else:
                        anon_label_bound = True
                        break

            if not (bound_nonempty and (direct_bound or anon_label_bound)):
                errors.append(f"{dump_p}: M0cService not actively bound in Bound services")

    if errors:
        return 2, errors
    if unverified_reasons:
        return 4, unverified_reasons
    return 0, []


def run_suite(
    cases_path: Path,
    serial: str,
    out_dir: Path,
    apk: Path | None = None,
    case_ids: list[str] | None = None,
    dry_run: bool = False,
    adb_bin: str = "adb",
    fast_test: bool | None = None,
) -> tuple[int, dict[str, Any]]:
    cases_doc = json.loads(cases_path.read_text(encoding="utf-8"))
    all_cases = cases_doc.get("cases") or []
    pkg = (cases_doc.get("device_profile") or {}).get("package", "dev.pocketagent.appui.proto")
    use_fast = (os.environ.get("MIODO_E2E_FAST_TEST") == "1") if fast_test is None else fast_test

    safety_violations = validate_cases_safety(cases_doc)
    if safety_violations:
        report = {
            "schema": "miodo.e2e-prod.suite-report/1",
            "runSummaryContract": "miodo.run-summary/1",
            "generatedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "serial": serial,
            "dryRun": dry_run,
            "verdict": "BLOCKED",
            "exitCode": 3,
            "totalCases": len(all_cases),
            "counts": {"PASS": 0, "FAIL": 0, "BLOCKED": len(all_cases), "UNVERIFIED": 0},
            "safetyViolations": safety_violations,
            "results": [],
        }
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "suite-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        return 3, report

    selected = all_cases
    if case_ids:
        wanted = set(case_ids)
        selected = [c for c in selected if c.get("id") in wanted or c.get("case") in wanted]

    e2e_dir = Path(__file__).resolve().parent
    repo_root = e2e_dir.parents[1]
    out_dir.mkdir(parents=True, exist_ok=True)

    results: list[dict[str, Any]] = []
    env = os.environ.copy()
    env["ADB_BIN"] = adb_bin

    for case in selected:
        cid = case["id"]
        cname = case["case"]
        gates = case.get("gates") or []
        ui_theme = case.get("ui_theme") or "light"
        case_out = out_dir / cname
        case_out.mkdir(parents=True, exist_ok=True)

        if dry_run:
            if ui_theme == "both":
                light_cmd = _build_driver_cmd(e2e_dir, case, serial, case_out / "light", apk, False, use_fast)
                dark_cmd = _build_driver_cmd(e2e_dir, case, serial, case_out / "dark", apk, False, use_fast)
                uimode_query = [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night"]
                uimode_light = [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night", "no"]
                uimode_dark = [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night", "yes"]
                uimode_restore = [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night", "<initial>"]
                cmds = [uimode_query, uimode_light, light_cmd, uimode_dark, dark_cmd, uimode_restore]
                results.append(
                    {
                        "id": cid,
                        "case": cname,
                        "verdict": "DRY_RUN",
                        "themes": ["light", "dark"],
                        "gates": gates,
                        "command": light_cmd,
                        "driverCommands": [light_cmd, dark_cmd],
                        "uimodeCommands": [uimode_query, uimode_light, uimode_dark, uimode_restore],
                        "commands": cmds,
                    }
                )
            else:
                cmd = _build_driver_cmd(
                    e2e_dir,
                    case,
                    serial,
                    case_out,
                    apk,
                    allow_install_flag=("lossless_install" not in gates),
                    fast_test=use_fast,
                )
                results.append(
                    {
                        "id": cid,
                        "case": cname,
                        "verdict": "DRY_RUN",
                        "themes": [ui_theme],
                        "gates": gates,
                        "command": cmd,
                    }
                )
            continue

        case_verdict = "PASS"
        gate_outcomes: dict[str, Any] = {}
        driver_dirs: list[Path] = []

        # 1. lossless_install gate (if declared or requires_install)
        has_lossless_gate = "lossless_install" in gates or bool(case.get("requires_install"))
        if has_lossless_gate:
            if apk is None:
                gate_outcomes["losslessInstallExit"] = 4
                gate_outcomes["losslessInstallError"] = "--apk not provided for requires_install/lossless_install case"
                case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
            else:
                lic_cmd = [
                    "bash",
                    str(e2e_dir / "lossless_install_check.sh"),
                    "--serial",
                    serial,
                    "--apk",
                    str(apk),
                    "--pkg",
                    pkg,
                    "--out-dir",
                    str(case_out),
                    "--json-out",
                    str(case_out / "lossless-install.json"),
                ]
                if use_fast:
                    lic_cmd.append("--fast-test")
                lic = subprocess.run(lic_cmd, env=env, capture_output=True, text=True, check=False)
                gate_outcomes["losslessInstallExit"] = lic.returncode
                if lic.returncode != 0:
                    case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(lic.returncode))

        # 2. Run driver (dual round if ui_theme == "both", else single round)
        if ui_theme == "both":
            driver_exits: dict[str, int] = {}
            initial_night_mode: str | None = None
            q_proc = subprocess.run(
                [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
            if q_proc.returncode == 0:
                qm = re.search(r"\b(no|yes|auto)\b", q_proc.stdout.strip(), re.IGNORECASE)
                if qm:
                    initial_night_mode = qm.group(1).lower()
                    gate_outcomes["initialUimodeNight"] = initial_night_mode
            try:
                for sub_theme, night_mode in (("light", "no"), ("dark", "yes")):
                    sub_dir = case_out / sub_theme
                    sub_dir.mkdir(parents=True, exist_ok=True)
                    driver_dirs.append(sub_dir)
                    subprocess.run(
                        [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night", night_mode],
                        env=env,
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    drv_cmd = _build_driver_cmd(e2e_dir, case, serial, sub_dir, apk, False, use_fast)
                    drv_proc = subprocess.run(drv_cmd, env=env, capture_output=True, text=True, check=False)
                    driver_exits[sub_theme] = drv_proc.returncode
                    if drv_proc.returncode != 0:
                        case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(drv_proc.returncode))
                    if (sub_dir / "after.png").is_file():
                        shutil.copy2(sub_dir / "after.png", case_out / f"after-{sub_theme}.png")
                        if sub_theme == "light" and not (case_out / "after.png").is_file():
                            shutil.copy2(sub_dir / "after.png", case_out / "after.png")
            finally:
                if initial_night_mode is not None:
                    subprocess.run(
                        [adb_bin, "-s", serial, "shell", "cmd", "uimode", "night", initial_night_mode],
                        env=env,
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    gate_outcomes["restoredUimodeNight"] = initial_night_mode
            gate_outcomes["driverExits"] = driver_exits
            gate_outcomes["driverExit"] = 0 if all(v == 0 for v in driver_exits.values()) else max(driver_exits.values())
        else:
            driver_dirs.append(case_out)
            drv_cmd = _build_driver_cmd(
                e2e_dir,
                case,
                serial,
                case_out,
                apk,
                allow_install_flag=(not has_lossless_gate),
                fast_test=use_fast,
            )
            drv_proc = subprocess.run(drv_cmd, env=env, capture_output=True, text=True, check=False)
            gate_outcomes["driverExit"] = drv_proc.returncode
            if drv_proc.returncode != 0:
                case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(drv_proc.returncode))

        # 3. timing gate (supports single or multi driver_dirs for ui_theme == "both")
        if "timing" in gates:
            timing_exits: dict[str, int] = {}
            timing_errors: dict[str, str] = {}
            for d in driver_dirs:
                key = d.name if len(driver_dirs) > 1 else "default"
                logcat_p = d / "logcat-raw.txt"
                if not logcat_p.is_file():
                    timing_exits[key] = 4
                    timing_errors[key] = f"missing {logcat_p.name}"
                    case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
                else:
                    diag = d / "latest-diagnostic.json"
                    t_cmd = [
                        sys.executable,
                        str(e2e_dir / "timing_parser.py"),
                        "--logcat",
                        str(logcat_p),
                        "--out-dir",
                        str(d),
                    ]
                    if diag.is_file():
                        t_cmd.extend(["--diagnostic", str(diag)])
                    tp = subprocess.run(t_cmd, capture_output=True, text=True, check=False)
                    timing_exits[key] = tp.returncode
                    if tp.returncode != 0:
                        case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(tp.returncode))
            if len(driver_dirs) > 1:
                gate_outcomes["timingExits"] = timing_exits
            if timing_errors:
                gate_outcomes["timingError"] = "; ".join(f"{k}: {v}" for k, v in timing_errors.items())
            worst_t = "PASS"
            for rc_val in timing_exits.values():
                worst_t = _combine_verdict(worst_t, _rc_to_verdict(rc_val))
            gate_outcomes["timingExit"] = _VERDICT_EXIT[worst_t]

        # 4. gfxinfo gate
        if "gfxinfo" in gates:
            gfx_targets = [d / "gfxinfo.txt" for d in driver_dirs]
            missing_gfx = [str(p) for p in gfx_targets if not p.is_file()]
            if missing_gfx:
                gate_outcomes["gfxinfoExit"] = 4
                gate_outcomes["gfxinfoError"] = f"missing gfxinfo.txt: {missing_gfx}"
                case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
            else:
                gfx_exits: list[int] = []
                for idx, gfx_p in enumerate(gfx_targets):
                    out_json = case_out / (f"gfx-verdict-{idx}.json" if len(gfx_targets) > 1 else "gfx-verdict.json")
                    gp = subprocess.run(
                        [
                            sys.executable,
                            str(e2e_dir / "gfxinfo_gate.py"),
                            "--gfxinfo",
                            str(gfx_p),
                            "--out",
                            str(out_json),
                        ],
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    gfx_exits.append(gp.returncode)
                    if gp.returncode != 0:
                        case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(gp.returncode))
                gate_outcomes["gfxinfoExit"] = 0 if all(x == 0 for x in gfx_exits) else (2 if 2 in gfx_exits else gfx_exits[0])

        # 5. pixel_bottom & pixel_top gates (supports ui_theme == "both")
        if "pixel_bottom" in gates or "pixel_top" in gates:
            if ui_theme == "both":
                theme_pairs = [
                    ("light", case_out / "after-light.png"),
                    ("dark", case_out / "after-dark.png"),
                ]
            else:
                theme_name = ui_theme if ui_theme in {"light", "dark"} else "light"
                theme_pairs = [(theme_name, case_out / "after.png")]

            pixel_exits: dict[str, int] = {}
            for th, img_p in theme_pairs:
                if not img_p.is_file():
                    pixel_exits[th] = 4
                    gate_outcomes[f"pixel{th.capitalize()}Error"] = f"missing {img_p.name}"
                    case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
                    continue
                p_cmd = [
                    sys.executable,
                    str(e2e_dir / "ui_pixel_gate.py"),
                    "--image",
                    str(img_p),
                    "--theme",
                    th,
                    "--tolerance",
                    "16.0",
                    "--out",
                    str(case_out / f"pixel-verdict-{th}.json"),
                ]
                if "pixel_top" in gates:
                    p_cmd.extend(["--top-rect", _compute_top_rect_arg(img_p)])
                pp = subprocess.run(p_cmd, capture_output=True, text=True, check=False)
                pixel_exits[th] = pp.returncode
                if pp.returncode != 0:
                    case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(pp.returncode))
            if ui_theme == "both":
                gate_outcomes["pixelLightExit"] = pixel_exits.get("light", 4)
                gate_outcomes["pixelDarkExit"] = pixel_exits.get("dark", 4)
            gate_outcomes["pixelExit"] = 0 if all(v == 0 for v in pixel_exits.values()) else (2 if 2 in pixel_exits.values() else 4)

        # 6. a11y gate
        if "a11y" in gates:
            a11y_rc, a11y_msgs = _verify_a11y_artifacts(
                driver_dirs,
                pkg=pkg,
                require_rebind_log=bool(case.get("rebind_a11y") or case.get("requires_install")),
            )
            gate_outcomes["a11yExit"] = a11y_rc
            if a11y_msgs:
                gate_outcomes["a11yMessages"] = a11y_msgs
            if a11y_rc != 0:
                case_verdict = _combine_verdict(case_verdict, _rc_to_verdict(a11y_rc))

        # 7. motion_audit gate
        if "motion_audit" in gates:
            motion_sh = repo_root / "loop" / "tools" / "motion-audit.sh"
            appui_java = repo_root / "appui" / "src" / "main" / "java"
            if not motion_sh.is_file() or not appui_java.is_dir():
                gate_outcomes["motionAuditExit"] = 4
                gate_outcomes["motionAuditError"] = "missing motion-audit.sh or appui/src/main/java"
                case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
            else:
                mp = subprocess.run(
                    ["bash", str(motion_sh), str(appui_java)],
                    cwd=str(repo_root),
                    capture_output=True,
                    text=True,
                    check=False,
                )
                gate_outcomes["motionAuditExit"] = mp.returncode
                if mp.returncode != 0:
                    gate_outcomes["motionAuditOutput"] = (mp.stdout + "\n" + mp.stderr).strip()
                    case_verdict = _combine_verdict(case_verdict, "FAIL")

        # 8. run_summary gate (supports single or multi driver_dirs; missing export MUST be UNVERIFIED, never silent PASS)
        if "run_summary" in gates:
            run_summary_py = repo_root / "loop" / "f7" / "run-summary.py"
            if not run_summary_py.is_file():
                gate_outcomes["runSummaryExit"] = 4
                gate_outcomes["runSummaryState"] = "UNVERIFIED"
                gate_outcomes["runSummaryError"] = "missing loop/f7/run-summary.py"
                case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
            else:
                sum_exits: dict[str, int] = {}
                sum_states: dict[str, str] = {}
                sum_errors: dict[str, str] = {}
                for d in driver_dirs:
                    key = d.name if len(driver_dirs) > 1 else "default"
                    diag_p = d / "latest-diagnostic.json"
                    manifest_p = d / "manifest.json"
                    if not diag_p.is_file() or not manifest_p.is_file():
                        sum_exits[key] = 4
                        sum_states[key] = "UNVERIFIED"
                        sum_errors[key] = "missing latest-diagnostic.json or manifest.json"
                        case_verdict = _combine_verdict(case_verdict, "UNVERIFIED")
                        continue
                    summary_p = d / "summary.json"
                    m_proc = subprocess.run(
                        [
                            sys.executable,
                            str(run_summary_py),
                            "merge",
                            str(diag_p),
                            str(manifest_p),
                            "--out",
                            str(summary_p),
                        ],
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    if m_proc.returncode != 0 or not summary_p.is_file():
                        sum_exits[key] = m_proc.returncode or 1
                        sum_states[key] = "FAIL"
                        sum_errors[key] = m_proc.stderr.strip() or "run-summary merge failed"
                        case_verdict = _combine_verdict(case_verdict, "FAIL")
                        continue
                    chk_exit = 0 if case_verdict == "PASS" else _VERDICT_EXIT.get(case_verdict, 2)
                    v_proc = subprocess.run(
                        [
                            sys.executable,
                            str(run_summary_py),
                            "verdict",
                            str(summary_p),
                            "--checker-exit",
                            str(chk_exit),
                            "--checker-command",
                            "e2e-prod-gates",
                            "--out",
                            str(summary_p),
                        ],
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    try:
                        sum_doc = json.loads(summary_p.read_text(encoding="utf-8"))
                        sub_state = str((sum_doc.get("verdict") or {}).get("state") or "UNVERIFIED")
                    except Exception:
                        sub_state = "FAIL"
                    sum_states[key] = sub_state
                    if sub_state in {"FAIL", "BLOCKED", "UNVERIFIED"}:
                        case_verdict = _combine_verdict(case_verdict, sub_state)
                        sum_exits[key] = v_proc.returncode if v_proc.returncode != 0 else _VERDICT_EXIT[sub_state]
                    elif v_proc.returncode != 0:
                        sum_exits[key] = v_proc.returncode
                        case_verdict = _combine_verdict(case_verdict, "FAIL")
                    else:
                        sum_exits[key] = 0
                if len(driver_dirs) > 1:
                    gate_outcomes["runSummaryExits"] = sum_exits
                    gate_outcomes["runSummaryStates"] = sum_states
                if sum_errors:
                    gate_outcomes["runSummaryError"] = "; ".join(f"{k}: {v}" for k, v in sum_errors.items())
                worst_s = "PASS"
                for st in sum_states.values():
                    worst_s = _combine_verdict(worst_s, st)
                for rc_val in sum_exits.values():
                    if rc_val != 0:
                        worst_s = _combine_verdict(worst_s, _rc_to_verdict(rc_val))
                gate_outcomes["runSummaryState"] = worst_s
                gate_outcomes["runSummaryExit"] = 0 if worst_s == "PASS" else (
                    next((v for v in sum_exits.values() if _rc_to_verdict(v) == worst_s), _VERDICT_EXIT[worst_s])
                )

        results.append(
            {
                "id": cid,
                "case": cname,
                "verdict": case_verdict,
                "gates": gate_outcomes,
                "outDir": str(case_out),
            }
        )

    if dry_run:
        suite_verdict = "DRY_RUN"
        overall_exit = 0
        counts = {"PASS": 0, "FAIL": 0, "BLOCKED": 0, "UNVERIFIED": 0, "DRY_RUN": len(results)}
    else:
        counts = {"PASS": 0, "FAIL": 0, "BLOCKED": 0, "UNVERIFIED": 0}
        suite_verdict = "PASS"
        for r in results:
            v = r["verdict"]
            counts[v] = counts.get(v, 0) + 1
            suite_verdict = _combine_verdict(suite_verdict, v)
        overall_exit = _VERDICT_EXIT[suite_verdict]

    report = {
        "schema": "miodo.e2e-prod.suite-report/1",
        "runSummaryContract": "miodo.run-summary/1",
        "generatedAtUtc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "serial": serial,
        "dryRun": dry_run,
        "verdict": suite_verdict,
        "exitCode": overall_exit,
        "totalCases": len(results),
        "counts": counts,
        "results": results,
    }
    (out_dir / "suite-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return overall_exit, report


def main(argv: list[str] | None = None) -> int:
    default_cases = Path(__file__).resolve().parent / "vivo_cases.json"
    default_out = Path(__file__).resolve().parents[2] / "loop" / "evidence" / "vivo-prod"
    parser = argparse.ArgumentParser(description="Orchestrate Miodo-Prod-1130 vivo E2E test suite")
    parser.add_argument("--cases", default=str(default_cases), help="Path to vivo_cases.json")
    parser.add_argument("--serial", default="10AF3N0RRS003MT", help="ADB serial")
    parser.add_argument("--apk", default=None, help="Optional APK path for install cases")
    parser.add_argument("--out-dir", default=str(default_out), help="Output directory")
    parser.add_argument("--case-ids", default="", help="Optional comma-separated subset of case IDs")
    parser.add_argument("--dry-run", action="store_true", help="Validate safety and emit orchestration plan without ADB")
    parser.add_argument("--adb-bin", default=os.environ.get("ADB_BIN", "adb"), help="ADB binary path")
    parser.add_argument("--fast-test", action="store_true", help="Pass --fast-test to shell drivers (mock-ADB tests)")
    args = parser.parse_args(argv)

    ids = [x.strip() for x in args.case_ids.split(",") if x.strip()] or None
    rc, report = run_suite(
        cases_path=Path(args.cases),
        serial=args.serial,
        out_dir=Path(args.out_dir),
        apk=Path(args.apk) if args.apk else None,
        case_ids=ids,
        dry_run=args.dry_run,
        adb_bin=args.adb_bin,
        fast_test=args.fast_test if args.fast_test else None,
    )
    print(f"vivo_e2e_suite: {report['verdict']} cases={report['totalCases']} exit={rc}")
    return rc


if __name__ == "__main__":
    sys.exit(main())
