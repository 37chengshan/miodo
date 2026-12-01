#!/usr/bin/env python3
"""E2E 真机回归聚合报告生成器 (e2e-report.py)。

对齐 `loop/f7/run-summary.py` (`miodo.run-summary/1`) 四态裁决原则：
- `BLOCKED`：设备离线、锁屏、APK 未安装或前置安全/静态门禁未通过导致场景未运行。
- `FAIL`：任一自动化 Checker 返回 `exit 1` (`FAIL`)、runner 异常退出（非 0/3/4）或任务 `Failed`。
- `UNVERIFIED`：缺少 `report.json`、任一 Checker 返回 `exit 2` (`UNVERIFIED`)、或需视觉复核的场景缺少非空 `contact-sheet.jpg`（以及启用 `--require-visual-signoff` 时未签字）。
- `PASS`：自动化 Checker 全部返回 `exit 0`、`report.json` 完整、且需视觉复核场景已产出非空 `contact-sheet.jpg` 并附带索引供人工/Final-Milestone 复查。

退出码约定（对齐 `loop/f7/vivo-run.sh`）：
  0 = PASS, 2 = FAIL, 3 = BLOCKED, 4 = UNVERIFIED
"""

import sys

sys.dont_write_bytecode = True

import argparse
import datetime
import json
import os
import subprocess
from typing import Any, Dict, List, Optional, Tuple

os.environ.setdefault("PYTHONDONTWRITEBYTECODE", "1")


SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
CHECKERS_DIR = os.path.join(SCRIPT_DIR, "checkers")
STATE_EXIT_MAP = {"PASS": 0, "FAIL": 2, "BLOCKED": 3, "UNVERIFIED": 4}


def _load_json(path: str) -> Optional[Dict[str, Any]]:
    if not os.path.isfile(path):
        return None
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def _file_info(path: str, base_dir: str) -> Dict[str, Any]:
    exists = os.path.isfile(path)
    size = os.path.getsize(path) if exists else 0
    return {
        "path": os.path.relpath(path, base_dir) if exists else None,
        "present": exists,
        "bytes": size,
    }


def _run_checker(
    checker_name: str,
    scene_dir: str,
    package: str,
    options: Dict[str, Any],
    pairing_codes: List[str],
    runner_meta: Optional[Dict[str, Any]],
) -> Dict[str, Any]:
    script_path = os.path.join(CHECKERS_DIR, f"{checker_name}.py")
    if not os.path.isfile(script_path):
        return {
            "name": checker_name,
            "command": f"{checker_name}.py {scene_dir}",
            "exit": 2,
            "status": "UNVERIFIED",
            "metrics": {},
            "reasons": [f"未找到检查器脚本: {script_path}"],
            "warnings": [],
        }

    cmd: List[str] = [sys.executable, "-B", script_path, scene_dir, "--json"]
    if checker_name == "chk_install":
        cmd.extend(["--package", package])
        apk_used = bool(runner_meta and runner_meta.get("apkInstalled"))
        if options.get("requireInstall") or (options.get("requireInstallOnApk") and apk_used):
            cmd.append("--require-install")
    elif checker_name == "chk_gfx":
        cmd.extend(["--package", package])
        if "minTotalFrames" in options:
            cmd.extend(["--min-frames", str(options["minTotalFrames"])])
        if "maxJankPct" in options:
            cmd.extend(["--max-jank-pct", str(options["maxJankPct"])])
        if "maxP95Ms" in options:
            cmd.extend(["--max-p95-ms", str(options["maxP95Ms"])])
    elif checker_name == "chk_diag":
        if "maxTotalSec" in options:
            cmd.extend(["--max-total-sec", str(options["maxTotalSec"])])
        if options.get("requireDone") is False:
            cmd.append("--allow-stopped")
        if options.get("requireDiag") is False:
            cmd.append("--allow-missing-diag")
    elif checker_name == "chk_logcat":
        if options.get("forbidSvcDestroy"):
            cmd.append("--forbid-svc-destroy")
        for code in pairing_codes:
            if code.strip():
                cmd.extend(["--pairing-code", code.strip()])

    proc = subprocess.run(cmd, capture_output=True, text=True)
    parsed: Optional[Dict[str, Any]] = None
    try:
        parsed = json.loads(proc.stdout)
    except Exception:
        parsed = None

    if isinstance(parsed, dict):
        status = parsed.get("status") or ("PASS" if proc.returncode == 0 else "FAIL" if proc.returncode == 1 else "UNVERIFIED")
        return {
            "name": checker_name,
            "command": " ".join(cmd),
            "exit": proc.returncode,
            "status": status,
            "metrics": parsed.get("metrics") or {},
            "reasons": parsed.get("reasons") or [],
            "warnings": parsed.get("warnings") or [],
        }

    return {
        "name": checker_name,
        "command": " ".join(cmd),
        "exit": proc.returncode if proc.returncode != 0 else 2,
        "status": "FAIL" if proc.returncode == 1 else "UNVERIFIED",
        "metrics": {},
        "reasons": [f"检查器输出非 JSON (exit={proc.returncode}): {(proc.stderr or proc.stdout).strip()[:200]}"],
        "warnings": [],
    }


def evaluate_scene(
    scene_cfg: Dict[str, Any],
    run_dir: str,
    package: str,
    pairing_codes: List[str],
    require_visual_signoff: bool,
) -> Dict[str, Any]:
    scene_id = scene_cfg["id"]
    scene_dir = os.path.join(run_dir, scene_id)
    runner_meta = _load_json(os.path.join(scene_dir, "runner-meta.json"))
    report_doc = _load_json(os.path.join(scene_dir, "report.json"))

    evidence_files = {
        "reportJson": _file_info(os.path.join(scene_dir, "report.json"), run_dir),
        "contactSheet": _file_info(os.path.join(scene_dir, "contact-sheet.jpg"), run_dir),
        "recordingMp4": _file_info(os.path.join(scene_dir, "recording.mp4"), run_dir),
        "gfxinfo": _file_info(os.path.join(scene_dir, "gfxinfo.txt"), run_dir),
        "accessibilityDump": _file_info(os.path.join(scene_dir, "accessibility-dump.txt"), run_dir),
        "logcatRaw": _file_info(os.path.join(scene_dir, "logcat-raw.txt"), run_dir),
        "logcatFiltered": _file_info(os.path.join(scene_dir, "logcat-filtered.txt"), run_dir),
        "latestDiagnostic": _file_info(os.path.join(scene_dir, "latest-diagnostic.json"), run_dir),
        "installLog": _file_info(os.path.join(scene_dir, "install.log"), run_dir),
    }

    visual_required = bool(scene_cfg.get("visualReviewRequired", True))
    cs_info = evidence_files["contactSheet"]
    cs_ok = bool(cs_info["present"] and cs_info["bytes"] > 0)
    signoff_file = os.path.join(scene_dir, "visual-signoff.ok")
    signed_off = os.path.isfile(signoff_file)

    visual_review = {
        "required": visual_required,
        "contactSheetPresent": cs_ok,
        "contactSheetBytes": cs_info["bytes"],
        "contactSheetPath": cs_info["path"],
        "focus": scene_cfg.get("visualReviewFocus", ""),
        "signedOff": signed_off,
        "pendingManualReview": visual_required and cs_ok and not signed_off,
    }

    base_entry: Dict[str, Any] = {
        "schema": "miodo.run-summary/1",
        "id": scene_id,
        "shortId": scene_cfg.get("shortId", scene_id),
        "t4Refs": scene_cfg.get("t4Refs", []),
        "features": scene_cfg.get("features", []),
        "description": scene_cfg.get("description", ""),
        "runnerMeta": runner_meta,
        "report": report_doc,
        "evidenceFiles": evidence_files,
        "visualReview": visual_review,
        "checkers": [],
        "verdict": {"state": "UNVERIFIED", "reason": "尚未完成评估"},
    }

    # 1) 目录不存在 -> UNVERIFIED 或从 run-blocked.json 判断 BLOCKED
    if not os.path.isdir(scene_dir):
        base_entry["verdict"] = {
            "state": "UNVERIFIED",
            "reason": f"缺少场景证据目录 {scene_id}/",
        }
        return base_entry

    # 2) 若 runner-meta 明确记录被锁屏/离线/前置阻断 -> BLOCKED
    if runner_meta:
        r_exit = runner_meta.get("runnerExit")
        if runner_meta.get("blocked") is True or r_exit in (3, 4):
            base_entry["verdict"] = {
                "state": "BLOCKED",
                "reason": runner_meta.get("blockedReason") or f"设备/前置条件阻断 (runnerExit={r_exit})",
            }
            return base_entry

    # 3) 运行配置的全部客观 checkers
    checker_names: List[str] = scene_cfg.get("checkers") or []
    checker_opts_map: Dict[str, Any] = scene_cfg.get("checkerOptions") or {}
    checker_results: List[Dict[str, Any]] = []
    for cname in checker_names:
        res = _run_checker(
            checker_name=cname,
            scene_dir=scene_dir,
            package=package,
            options=checker_opts_map.get(cname) or {},
            pairing_codes=pairing_codes,
            runner_meta=runner_meta,
        )
        checker_results.append(res)
    base_entry["checkers"] = checker_results

    # 4) 客观四态裁决（优先级：FAIL > UNVERIFIED > PASS）
    fail_reasons: List[str] = []
    unverified_reasons: List[str] = []

    if runner_meta and runner_meta.get("runnerExit") not in (None, 0, 3, 4):
        fail_reasons.append(f"vivo-auto-record.sh 非正常退出 exit={runner_meta.get('runnerExit')}")

    for c in checker_results:
        if c["status"] == "FAIL" or c["exit"] == 1:
            fail_reasons.append(f"{c['name']}: {'; '.join(c['reasons'])}")
        elif c["status"] == "UNVERIFIED" or c["exit"] not in (0, 1):
            unverified_reasons.append(f"{c['name']}: {'; '.join(c['reasons'])}")

    if not checker_results:
        unverified_reasons.append("未配置任何自动化 checker（依据 miodo.run-summary/1 不得判 PASS）")

    if report_doc is None:
        unverified_reasons.append("缺少或无法解析 report.json")
    else:
        ended_line = (report_doc.get("endedLine") or "").strip()
        if any(tok in ended_line for tok in ("model-failed", "plan-failed", "ending=failed")):
            fail_reasons.append(f"report.json endedLine 显示任务失败: {ended_line[:120]}")

    if visual_required and not cs_ok:
        unverified_reasons.append("需要视觉核验但缺少或空的 contact-sheet.jpg")
    elif visual_required and require_visual_signoff and not signed_off:
        unverified_reasons.append("启用了 --require-visual-signoff 但缺少 visual-signoff.ok 人工确认标记")

    if fail_reasons:
        base_entry["verdict"] = {"state": "FAIL", "reason": " | ".join(fail_reasons)}
    elif unverified_reasons:
        base_entry["verdict"] = {"state": "UNVERIFIED", "reason": " | ".join(unverified_reasons)}
    else:
        note = "全部自动化 checker 通过"
        if visual_review["pendingManualReview"]:
            note += "（已附 contact-sheet.jpg 待视觉复核）"
        base_entry["verdict"] = {"state": "PASS", "reason": note}

    return base_entry


def _select_scenarios(
    all_scenarios: List[Dict[str, Any]],
    run_dir: str,
    scenes_arg: Optional[str],
    run_meta: Optional[Dict[str, Any]],
) -> List[Dict[str, Any]]:
    if scenes_arg:
        wanted = [s.strip() for s in scenes_arg.split(",") if s.strip()]
        selected: List[Dict[str, Any]] = []
        for w in wanted:
            for sc in all_scenarios:
                if w in (sc["id"], sc.get("shortId")):
                    if sc not in selected:
                        selected.append(sc)
        return selected

    if run_meta and isinstance(run_meta.get("selectedScenes"), list) and run_meta["selectedScenes"]:
        wanted_set = set(run_meta["selectedScenes"])
        matched = [sc for sc in all_scenarios if sc["id"] in wanted_set or sc.get("shortId") in wanted_set]
        if matched:
            return matched

    # 未传 --scenes 且 run-meta.json 缺失或无有效 selectedScenes 时，返回全量场景（缺失目录按 UNVERIFIED 计入）
    return list(all_scenarios)


def _aggregate_verdict(scene_entries: List[Dict[str, Any]], run_blocked: Optional[Dict[str, Any]]) -> Tuple[str, str]:
    states = [s["verdict"]["state"] for s in scene_entries]
    if "FAIL" in states:
        failed_ids = [s["id"] for s in scene_entries if s["verdict"]["state"] == "FAIL"]
        return "FAIL", f"以下场景未通过: {', '.join(failed_ids)}"

    if run_blocked and run_blocked.get("blocked", True) is not False:
        return "BLOCKED", run_blocked.get("reason") or "执行前置条件阻塞"

    if not scene_entries:
        return "UNVERIFIED", "未匹配到任何可评估场景"

    if "BLOCKED" in states:
        blocked_ids = [s["id"] for s in scene_entries if s["verdict"]["state"] == "BLOCKED"]
        return "BLOCKED", f"以下场景被设备或前置门禁阻塞: {', '.join(blocked_ids)}"
    if "UNVERIFIED" in states:
        unv_ids = [s["id"] for s in scene_entries if s["verdict"]["state"] == "UNVERIFIED"]
        return "UNVERIFIED", f"以下场景证据不足或未复核: {', '.join(unv_ids)}"
    return "PASS", f"全部 {len(scene_entries)} 个场景自动化检查通过"


def _render_markdown(doc: Dict[str, Any]) -> str:
    verdict = doc["verdict"]
    counts = doc["counts"]
    lines: List[str] = [
        f"# Miodo-Prod-1130 真机 E2E 回归汇总报告",
        "",
        f"- **Schema**: `{doc['schema']}`（兼容 `{doc['protocol']}`）",
        f"- **生成时间 (UTC)**: `{doc['generatedAtUtc']}`",
        f"- **证据目录**: `{doc['runDir']}`",
        f"- **总结论**: **{verdict['state']}** — {verdict['reason']}",
        f"- **统计**: Total={counts['total']} | PASS={counts['PASS']} | FAIL={counts['FAIL']} | BLOCKED={counts['BLOCKED']} | UNVERIFIED={counts['UNVERIFIED']}",
        "",
        "## 场景结果总表",
        "",
        "| 场景 ID | T4 映射 | 状态 | 无障碍绑定 | 120Hz (frames / jank / p95) | 耗时 (total / LLM / act) | 视觉抽帧图 | 判定说明 |",
        "| :--- | :--- | :---: | :--- | :--- | :--- | :--- | :--- |",
    ]

    for sc in doc["scenarios"]:
        c_map = {c["name"]: c for c in sc["checkers"]}
        inst_c = c_map.get("chk_install")
        gfx_c = c_map.get("chk_gfx")
        diag_c = c_map.get("chk_diag")

        a11y_cell = "-"
        if inst_c:
            im = inst_c.get("metrics") or {}
            a11y_cell = f"{inst_c['status']} (bound={im.get('boundServicePresent')})"

        gfx_cell = "-"
        if gfx_c:
            gm = gfx_c.get("metrics") or {}
            gfx_cell = f"{gm.get('totalFrames')} / {gm.get('jankyPct')}% / {gm.get('p95Ms')}ms"

        diag_cell = "-"
        if diag_c:
            dm = diag_c.get("metrics") or {}
            diag_cell = f"{dm.get('totalSec')}s / {dm.get('llmTotalMs')}ms / {dm.get('actionTotalMs')}ms"

        vr = sc["visualReview"]
        cs_cell = f"`{vr['contactSheetPath']}` ({vr['contactSheetBytes']}B)" if vr["contactSheetPresent"] else ("缺失" if vr["required"] else "-")
        t4_str = ", ".join(sc.get("t4Refs") or [])
        reason_clean = sc["verdict"]["reason"].replace("\n", " ").replace("|", "/")
        lines.append(
            f"| `{sc['id']}` | {t4_str} | **{sc['verdict']['state']}** | {a11y_cell} | {gfx_cell} | {diag_cell} | {cs_cell} | {reason_clean} |"
        )

    lines.extend(["", "## 视觉复核清单（`contact-sheet.jpg`）", ""])
    for sc in doc["scenarios"]:
        vr = sc["visualReview"]
        if vr["required"]:
            mark = "已附图" if vr["contactSheetPresent"] else "缺图 (UNVERIFIED)"
            lines.append(f"- **`{sc['id']}`** [{mark}]: {vr['focus']} (`{vr['contactSheetPath'] or 'missing'}`)")

    return "\n".join(lines) + "\n"


def generate_report(
    scenarios_path: str,
    run_dir: str,
    out_json: Optional[str] = None,
    out_md: Optional[str] = None,
    scenes_arg: Optional[str] = None,
    pairing_codes: Optional[List[str]] = None,
    require_visual_signoff: bool = False,
) -> Dict[str, Any]:
    cfg = _load_json(scenarios_path)
    if not cfg:
        raise FileNotFoundError(f"无法读取 scenarios.json: {scenarios_path}")

    package = cfg.get("package", "dev.pocketagent.appui.proto")
    all_scenarios = cfg.get("scenarios") or []
    run_meta = _load_json(os.path.join(run_dir, "run-meta.json"))
    run_blocked = _load_json(os.path.join(run_dir, "run-blocked.json"))

    if run_blocked and not any(os.path.isdir(os.path.join(run_dir, sc["id"])) for sc in all_scenarios):
        selected: List[Dict[str, Any]] = []
    else:
        selected = _select_scenarios(all_scenarios, run_dir, scenes_arg, run_meta)

    codes = list(pairing_codes or [])
    scene_entries = [
        evaluate_scene(sc, run_dir, package, codes, require_visual_signoff)
        for sc in selected
    ]

    counts = {"total": len(scene_entries), "PASS": 0, "FAIL": 0, "BLOCKED": 0, "UNVERIFIED": 0}
    for s in scene_entries:
        st = s["verdict"]["state"]
        counts[st] = counts.get(st, 0) + 1

    overall_state, overall_reason = _aggregate_verdict(scene_entries, run_blocked)
    doc: Dict[str, Any] = {
        "schema": "miodo.e2e-suite/1",
        "protocol": "miodo.run-summary/1",
        "generatedAtUtc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "runDir": os.path.abspath(run_dir),
        "scenariosConfig": os.path.abspath(scenarios_path),
        "runMeta": run_meta,
        "runBlocked": run_blocked,
        "counts": counts,
        "verdict": {"state": overall_state, "reason": overall_reason},
        "scenarios": scene_entries,
    }

    out_json_path = out_json or os.path.join(run_dir, "summary.json")
    out_md_path = out_md or os.path.join(run_dir, "summary.md")
    os.makedirs(os.path.dirname(os.path.abspath(out_json_path)), exist_ok=True)
    os.makedirs(os.path.dirname(os.path.abspath(out_md_path)), exist_ok=True)

    with open(out_json_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, indent=2)
        f.write("\n")
    with open(out_md_path, "w", encoding="utf-8") as f:
        f.write(_render_markdown(doc))

    return doc


def main(argv: List[str] = None) -> int:
    parser = argparse.ArgumentParser(description="生成 Miodo 真机 E2E 回归 summary.json 与 summary.md")
    parser.add_argument("--scenarios", default=os.path.join(SCRIPT_DIR, "scenarios.json"), help="scenarios.json 路径")
    parser.add_argument("--run-dir", required=True, help="本次真机回归输出根目录（含各场景子目录）")
    parser.add_argument("--out-json", default=None, help="输出 summary.json 路径（默认 <run-dir>/summary.json）")
    parser.add_argument("--out-md", default=None, help="输出 summary.md 路径（默认 <run-dir>/summary.md）")
    parser.add_argument("--scenes", default=None, help="仅评估指定场景（逗号分隔，如 S1,S2）")
    parser.add_argument("--pairing-code", action="append", default=[], help="测试配对码防泄露检查（可多次传入）")
    parser.add_argument("--require-visual-signoff", action="store_true", help="要求存在 visual-signoff.ok 才判 PASS")
    args = parser.parse_args(argv)

    doc = generate_report(
        scenarios_path=args.scenarios,
        run_dir=args.run_dir,
        out_json=args.out_json,
        out_md=args.out_md,
        scenes_arg=args.scenes,
        pairing_codes=args.pairing_code,
        require_visual_signoff=args.require_visual_signoff,
    )
    state = doc["verdict"]["state"]
    print(f"[e2e-report] {state}: {doc['verdict']['reason']} -> {args.out_json or os.path.join(args.run_dir, 'summary.json')}")
    return STATE_EXIT_MAP.get(state, 4)


if __name__ == "__main__":
    sys.exit(main())
