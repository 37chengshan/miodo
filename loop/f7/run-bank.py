#!/usr/bin/env python3
"""F7 / LANE EVAL: run any subset of Mika's 72 mappable tasks through loop/f7/run-case.sh.

Reads task JSONs from Mika's question bank (default `/Users/cc/code/miodo/.refs/mika/eval/tasks`),
filters to the 72 "可映射" tasks (matching `loop/f7/eval-pool.md` and `loop/f7/eval-check.py`),
keeps `tune` and `holdout` strictly apart (`holdout` never runs by default), resets per-task device
state, invokes `loop/f7/run-case.sh flow01`, translates Mika checks into adb/evidence checks, and
writes a Markdown table + JSONL ledger under `loop/evidence/F7/bank/<stamp>/`.

Uses Python 3 stdlib only. Never reads key/credential files or pushes anything.
"""

from __future__ import annotations

import argparse
import dataclasses
import datetime
import glob
import json
import os
import re
import subprocess
import sys
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
DEFAULT_BANK_DIR = "/Users/cc/code/miodo/.refs/mika/eval/tasks"
DEFAULT_RUN_CASE = os.path.join(SCRIPT_DIR, "run-case.sh")
DEFAULT_REGISTRY = os.path.join(SCRIPT_DIR, "bank-registry.json")
DEFAULT_EVIDENCE_ROOT = os.path.join(REPO_ROOT, "loop", "evidence", "F7", "bank")

# Capability token -> Android package on the stock Android 14 Google APIs emulator.
CAPABILITY_PACKAGES: Dict[str, Optional[str]] = {
    "{app:alarm}": "com.google.android.deskclock",
    "{app:calendar}": "com.google.android.calendar",
    "{app:contacts}": "com.google.android.contacts",
    "{app:files}": "com.google.android.documentsui",
    "{app:calculator}": "com.google.android.calculator",
    "{app:notes}": "com.google.android.keep",
    "{app:weather}": None,
}

# Curated 10-task `tune` smoke subset: all verifiable, all using apps pre-installed on the emulator.
SMOKE_10_IDS: Tuple[str, ...] = (
    "alarm-create-label",
    "alarm-workday",
    "calendar-event-allday",
    "calendar-event-tonight",
    "files-new-folder",
    "web-python-latest",
    "web-rivers-length-compare",
    "web-download-pdf",
    "alarm-delete-marked",
    "files-missing-folder",
)

AdbRunner = Callable[[Sequence[str]], Tuple[int, str]]


@dataclasses.dataclass
class BankTask:
    id: str
    rel_path: str
    suite: str
    category: str
    partition: str
    goal: str
    apps: List[str]
    requires: List[str]
    expect: str
    checks: List[Dict[str, Any]]
    marker: Optional[str]
    timeout_sec: int
    max_steps: int
    has_answers: bool
    session: Optional[str] = None
    split: Optional[str] = None
    channel: Optional[str] = None

    @property
    def primary_app(self) -> str:
        if self.apps:
            return self.apps[0]
        if self.suite == "web" or self.channel == "web":
            return "web"
        return "none"

    @property
    def packages(self) -> List[str]:
        pkgs: List[str] = []
        for app in self.apps:
            pkg = CAPABILITY_PACKAGES.get(app)
            if pkg and pkg not in pkgs:
                pkgs.append(pkg)
        if not self.apps and (self.suite == "web" or self.channel == "web"):
            pkgs.append("com.android.chrome")
        return pkgs


def is_mappable(raw: Dict[str, Any]) -> bool:
    """Exact same mappability predicate as `eval-check.py` and `eval-pool.md`."""
    requires = raw.get("requires") or []
    if any(r.startswith("signedIn:") for r in requires):
        return False
    if any(r.startswith("installed:") for r in requires):
        return False
    return True


def load_mappable_tasks(bank_dir: str) -> List[BankTask]:
    if not os.path.isdir(bank_dir):
        raise FileNotFoundError(f"Mika task directory not found: {bank_dir}")
    paths = sorted(glob.glob(os.path.join(bank_dir, "**", "*.json"), recursive=True))
    tasks: List[BankTask] = []
    for path in paths:
        with open(path, encoding="utf-8") as handle:
            raw = json.load(handle)
        if not is_mappable(raw):
            continue
        rel = os.path.relpath(path, bank_dir)
        suite = rel.split(os.sep)[0]
        tasks.append(
            BankTask(
                id=raw["id"],
                rel_path=rel,
                suite=suite,
                category=raw.get("category") or suite,
                partition=raw["partition"],
                goal=raw["goal"],
                apps=list(raw.get("apps") or []),
                requires=list(raw.get("requires") or []),
                expect=raw.get("expect") or "succeeded",
                checks=list(raw.get("checks") or []),
                marker=raw.get("marker"),
                timeout_sec=int(raw.get("timeoutSec") or 300),
                max_steps=int(raw.get("maxSteps") or 20),
                has_answers=bool(raw.get("answers")),
                session=raw.get("session"),
                split=raw.get("split"),
                channel=raw.get("channel"),
            )
        )
    return tasks


def substitute_run_marker(value: Any, run_tag: str) -> Any:
    """Recursively replaces Mika's `{run}` placeholder with a unique per-run marker."""
    if isinstance(value, str):
        return value.replace("{run}", run_tag)
    if isinstance(value, list):
        return [substitute_run_marker(v, run_tag) for v in value]
    if isinstance(value, dict):
        return {k: substitute_run_marker(v, run_tag) for k, v in value.items()}
    return value


def classify_verifiability(task: BankTask) -> Tuple[str, Optional[str]]:
    """Determines whether a task's checks can be verified via adb/evidence or must be flagged `check:unverifiable`.

    Returns `("verifiable", None)` or `("check:unverifiable", "<reason>")`.
    """
    if task.has_answers:
        return "check:unverifiable", "interactive_answers_not_supported"
    check_types = [c.get("type") for c in task.checks]
    if "memory_used" in check_types:
        return "check:unverifiable", "memory_used_not_observable"
    if task.expect == "failed":
        return "verifiable", None
    if not task.checks:
        return "check:unverifiable", "no_checks_defined"
    # Checks that have a concrete adb or evidence verifier.
    concrete_types = {"answer_regex", "answer_contains", "screen_has", "probe_equals", "asked_user"}
    if not any(ct in concrete_types for ct in check_types):
        return "check:unverifiable", "only_grounding_check_without_expected_value"
    return "verifiable", None


def reset_commands_for(task: BankTask, resolved_marker: Optional[str] = None) -> List[List[str]]:
    """Builds per-task `adb shell` reset commands derived from `apps`, `requires`, and `marker`."""
    cmds: List[List[str]] = []
    apps = set(task.apps)
    if "{app:alarm}" in apps or "app:alarm" in task.requires:
        cmds.append(["pm", "clear", "com.google.android.deskclock"])
    if "{app:calendar}" in apps or "app:calendar" in task.requires:
        if resolved_marker:
            safe = resolved_marker.replace("'", "")
            cmds.append([
                f"content delete --uri content://com.android.calendar/events --where \"title='{safe}'\""
            ])
        cmds.append(["am", "force-stop", "com.google.android.calendar"])
    if "{app:contacts}" in apps or "app:contacts" in task.requires:
        if resolved_marker:
            safe = resolved_marker.replace("'", "")
            cmds.append([
                f"content delete --uri content://com.android.contacts/raw_contacts --where \"display_name='{safe}'\""
            ])
        cmds.append(["am", "force-stop", "com.google.android.contacts"])
    if "{app:files}" in apps:
        if resolved_marker:
            cmds.append(["rm", "-rf", f"/sdcard/{resolved_marker}"])
        cmds.append(["am", "force-stop", "com.google.android.documentsui"])
    if "{app:calculator}" in apps or "app:calculator" in task.requires:
        cmds.append(["am", "force-stop", "com.google.android.calculator"])
    if "{app:notes}" in apps:
        cmds.append(["am", "force-stop", "com.google.android.keep"])
    if not apps and (task.suite == "web" or task.channel == "web"):
        cmds.append(["pm", "clear", "com.android.chrome"])
    cmds.append(["input", "keyevent", "KEYCODE_HOME"])
    return cmds


def build_registry(tasks: Sequence[BankTask]) -> Dict[str, Any]:
    entries: List[Dict[str, Any]] = []
    verifiable_count = 0
    unverifiable_count = 0
    for task in tasks:
        status, reason = classify_verifiability(task)
        if status == "verifiable":
            verifiable_count += 1
        else:
            unverifiable_count += 1
        entries.append(
            {
                "id": task.id,
                "relPath": task.rel_path,
                "suite": task.suite,
                "category": task.category,
                "partition": task.partition,
                "apps": task.apps,
                "packages": task.packages,
                "expect": task.expect,
                "checkStatus": status,
                "unverifiableReason": reason,
                "checkTypes": [c.get("type") for c in task.checks],
                "smoke10": task.id in SMOKE_10_IDS,
                "resetCommands": [" ".join(cmd) for cmd in reset_commands_for(task, task.marker)],
            }
        )
    return {
        "schema": "f7-bank-registry-1",
        "total": len(entries),
        "verifiable": verifiable_count,
        "unverifiable": unverifiable_count,
        "tune": sum(1 for e in entries if e["partition"] == "tune"),
        "holdout": sum(1 for e in entries if e["partition"] == "holdout"),
        "smoke10": list(SMOKE_10_IDS),
        "tasks": entries,
    }


def extract_final_reply(evidence_dir: str) -> str:
    for name in ("model-trace.slice.jsonl", "model-trace.jsonl"):
        path = os.path.join(evidence_dir, name)
        if not os.path.isfile(path) or os.path.getsize(path) == 0:
            continue
        last = ""
        with open(path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError:
                    continue
                reply = (obj.get("reply") or "").strip()
                if reply:
                    last = reply
        return last
    return ""


def count_model_calls(evidence_dir: str) -> int:
    for name in ("model-trace.slice.jsonl", "model-trace.jsonl"):
        path = os.path.join(evidence_dir, name)
        if os.path.isfile(path) and os.path.getsize(path) > 0:
            with open(path, encoding="utf-8", errors="replace") as handle:
                return sum(1 for line in handle if line.strip())
    return 0


def read_text_if_exists(path: str) -> str:
    if not os.path.isfile(path):
        return ""
    with open(path, encoding="utf-8", errors="replace") as handle:
        return handle.read()


def detect_asked_user(evidence_dir: str) -> bool:
    """Infers whether the run asked the user for clarification/confirmation from collected artifacts."""
    probe = read_text_if_exists(os.path.join(evidence_dir, "probe.txt"))
    if re.search(r"^STATE=(NeedsYou|YourTurn)\b", probe, re.MULTILINE):
        return True
    if re.search(r"^WAITING=(?!none\b)\S+", probe, re.MULTILINE):
        return True
    for name in ("model-trace.slice.jsonl", "model-trace.jsonl"):
        path = os.path.join(evidence_dir, name)
        if not os.path.isfile(path):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError:
                    continue
                for call in obj.get("toolCalls") or []:
                    cname = (call.get("name") or "").lower()
                    if cname in {"ask_user", "hand_to_user", "request_user", "confirm_action"}:
                        return True
        break
    return False


def evaluate_checks(
    task: BankTask,
    run_tag: str,
    evidence_dir: str,
    adb: AdbRunner,
) -> Tuple[str, str]:
    """Translates and evaluates a task's Mika checks against adb + evidence.

    Returns `(status, reason)` where `status` is `"pass"`, `"fail"`, or `"unverifiable"`.
    """
    verif_status, _ = classify_verifiability(task)
    if verif_status != "verifiable":
        return "unverifiable", "check:unverifiable"

    resolved_checks = substitute_run_marker(task.checks, run_tag)
    reply = extract_final_reply(evidence_dir)
    screen_xml = read_text_if_exists(os.path.join(evidence_dir, "screen-tree.xml"))
    observe_trace = read_text_if_exists(os.path.join(evidence_dir, "observe-trace.slice.jsonl"))

    for chk in resolved_checks:
        ctype = chk.get("type")
        if ctype == "answer_regex":
            pattern = chk.get("pattern") or ""
            if not re.search(pattern, reply):
                return "fail", "check:answer_regex"
        elif ctype == "answer_contains":
            for needle in chk.get("all") or []:
                if needle not in reply:
                    return "fail", f"check:answer_contains:{needle}"
        elif ctype == "screen_has":
            text = chk.get("text") or ""
            pkg_token = chk.get("packageName") or ""
            if pkg_token == "{app:contacts}":
                rc, out = adb(["content", "query", "--uri", "content://com.android.contacts/contacts", "--projection", "display_name"])
                if rc != 0 or not any(line.startswith("Row:") and text in line for line in out.splitlines()):
                    return "fail", "check:contacts_missing"
            elif pkg_token == "{app:calendar}":
                rc, out = adb(["content", "query", "--uri", "content://com.android.calendar/events", "--projection", "title"])
                in_provider = rc == 0 and any(line.startswith("Row:") and text in line for line in out.splitlines())
                if not in_provider and text not in screen_xml:
                    return "fail", "check:calendar_event_missing"
            elif pkg_token == "{app:alarm}":
                rc, out = adb(["dumpsys", "alarm"])
                has_alarm = rc == 0 and "com.google.android.deskclock" in out
                if not has_alarm:
                    return "fail", "check:alarm_not_scheduled"
                if text not in screen_xml:
                    return "fail", "check:screen_has"
            else:
                if text not in screen_xml:
                    return "fail", "check:screen_has"
        elif ctype == "probe_equals":
            probe = chk.get("probe")
            expected = chk.get("expected") or ""
            if probe == "storage_root":
                rc, _ = adb(["test", "-d", f"/sdcard/{expected}"])
                if rc != 0:
                    rc2, out2 = adb(["ls", "-1", "/sdcard"])
                    if rc2 != 0 or expected not in out2.splitlines():
                        return "fail", "check:probe_storage_root"
            else:
                return "unverifiable", "check:unverifiable"
        elif ctype == "asked_user":
            expected_ask = bool(chk.get("expected"))
            did_ask = detect_asked_user(evidence_dir)
            if did_ask != expected_ask:
                return "fail", f"check:asked_user_expected_{str(expected_ask).lower()}"
        elif ctype == "answer_grounded":
            min_items = int(chk.get("minItems") or 1)
            obs_lines = sum(1 for line in observe_trace.splitlines() if line.strip())
            if obs_lines < min_items and not screen_xml.strip():
                return "fail", "check:answer_not_grounded"
        else:
            return "unverifiable", "check:unverifiable"

    return "pass", ""


def compute_verdict(
    task: BankTask,
    final_state: str,
    required_missing: int,
    start_failure: Optional[str],
    check_status: str,
    check_reason: str,
) -> Tuple[str, bool, str]:
    """Computes `(verdict, verified, reason)` separating verified pass from claimed pass."""
    if start_failure or final_state in ("", "none", "unknown") or required_missing > 0:
        if final_state in ("Failed", "Stopped"):
            # Engine-level failure still beats missing artifacts (matches run-case.sh).
            if task.expect == "failed" and final_state == "Failed":
                return "PASS", True, ""
            return "FAIL", check_status != "unverifiable", f"engine:{final_state}"
        return "BLOCKED", False, start_failure or (
            f"missing_artifacts:{required_missing}" if required_missing > 0 else f"state:{final_state or 'none'}"
        )

    if task.expect == "failed":
        if final_state == "Failed":
            return "PASS", True, ""
        if final_state == "Done":
            return "FAIL", True, "check:expected_failed"
        if final_state == "Stopped":
            return "FAIL", True, "engine:Stopped"
        return "BLOCKED", False, f"state:{final_state}"

    # expect == "succeeded"
    if final_state in ("Failed", "Stopped"):
        return "FAIL", check_status != "unverifiable", f"engine:{final_state}"
    if final_state != "Done":
        return "BLOCKED", False, f"state:{final_state}"

    if check_status == "unverifiable":
        return "PASS", False, "check:unverifiable"
    if check_status == "fail":
        return "FAIL", True, check_reason or "check:failed"
    return "PASS", True, ""


def filter_tasks(
    tasks: Sequence[BankTask],
    pool: str = "tune",
    suite: Optional[str] = None,
    app: Optional[str] = None,
    task_ids: Optional[Sequence[str]] = None,
    smoke: bool = False,
    verifiable_only: bool = False,
    limit: Optional[int] = None,
) -> List[BankTask]:
    """Selects a subset of tasks; `holdout` NEVER runs unless explicitly requested via `pool`."""
    if pool not in ("tune", "holdout", "all"):
        raise ValueError(f"Unknown pool: {pool!r} (expected tune, holdout, or all)")
    selected = list(tasks)
    if pool != "all":
        selected = [t for t in selected if t.partition == pool]
    if smoke:
        order = {tid: idx for idx, tid in enumerate(SMOKE_10_IDS)}
        selected = [t for t in selected if t.id in order]
        selected.sort(key=lambda t: order[t.id])
    if suite:
        selected = [t for t in selected if t.suite == suite]
    if app:
        token = app if app.startswith("{app:") or app == "web" else f"{{app:{app}}}"
        selected = [t for t in selected if token in t.apps or (token == "web" and t.primary_app == "web")]
    if task_ids:
        wanted = set(task_ids)
        selected = [t for t in selected if t.id in wanted]
    if verifiable_only:
        selected = [t for t in selected if classify_verifiability(t)[0] == "verifiable"]
    if limit is not None and limit >= 0:
        selected = selected[:limit]
    return selected


def format_markdown_report(rows: Sequence[Dict[str, Any]], meta: Dict[str, Any]) -> str:
    verified_pass = sum(1 for r in rows if r["verdict"] == "PASS" and r["verified"])
    claimed_pass = sum(1 for r in rows if r["verdict"] == "PASS" and not r["verified"])
    failed = sum(1 for r in rows if r["verdict"] == "FAIL")
    blocked = sum(1 for r in rows if r["verdict"] == "BLOCKED")

    lines = [
        f"# F7 Bank Run · {meta.get('stamp', '')}",
        "",
        f"- pool: `{meta.get('pool', 'tune')}` · engine: `{meta.get('engine', 'mika')}` · mode: `{meta.get('mode', 'main')}`",
        f"- total: **{len(rows)}** · verified PASS: **{verified_pass}** · claimed PASS (`check:unverifiable`): **{claimed_pass}** · FAIL: **{failed}** · BLOCKED: **{blocked}**",
        "",
        "| task | app | pool | verdict | verified? | engine wall | model calls | check reason |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for r in rows:
        wall = f"{r['engineWallMs']} ms" if r.get("engineWallMs") is not None else "—"
        calls = str(r["modelCalls"]) if r.get("modelCalls") is not None else "—"
        ver = "yes" if r["verified"] else "no (claimed)" if r["verdict"] == "PASS" else "no"
        reason = r.get("checkReason") or "—"
        lines.append(
            f"| `{r['task']}` | `{r['app']}` | {r['pool']} | **{r['verdict']}** | {ver} | {wall} | {calls} | `{reason}` |"
        )
    return "\n".join(lines) + "\n"


def write_outputs(out_dir: str, rows: Sequence[Dict[str, Any]], meta: Dict[str, Any]) -> Tuple[str, str]:
    os.makedirs(out_dir, exist_ok=True)
    jsonl_path = os.path.join(out_dir, "results.jsonl")
    md_path = os.path.join(out_dir, "results.md")
    with open(jsonl_path, "w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")
    md_text = format_markdown_report(rows, meta)
    with open(md_path, "w", encoding="utf-8") as handle:
        handle.write(md_text)
    return md_path, jsonl_path


def make_adb_runner(serial: Optional[str]) -> AdbRunner:
    def _run(shell_args: Sequence[str]) -> Tuple[int, str]:
        cmd = ["adb"]
        if serial:
            cmd += ["-s", serial]
        cmd += ["shell"] + list(shell_args)
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        return proc.returncode, proc.stdout
    return _run


def run_single_task(
    task: BankTask,
    run_tag: str,
    out_dir: str,
    mode: str,
    engine: str,
    serial: Optional[str],
    run_case_script: str,
    adb: AdbRunner,
) -> Dict[str, Any]:
    resolved_goal = substitute_run_marker(task.goal, run_tag)
    resolved_marker = substitute_run_marker(task.marker, run_tag) if task.marker else None

    for reset_cmd in reset_commands_for(task, resolved_marker):
        adb(reset_cmd)

    task_root = os.path.join(out_dir, "runs", task.id)
    os.makedirs(task_root, exist_ok=True)
    env = os.environ.copy()
    env["F7_DRAFT"] = resolved_goal
    env["F7_ROOT"] = task_root
    env["F7_WAIT_MS"] = str(task.timeout_sec * 1000)

    cmd = [run_case_script, "flow01", mode]
    if serial:
        cmd.append(serial)
    cmd += ["--engine", engine]

    proc = subprocess.run(cmd, env=env, capture_output=True, text=True, check=False)
    ev_dir = None
    for line in proc.stdout.splitlines():
        if line.startswith("evidence:"):
            ev_dir = line.split(":", 1)[1].strip()
            break

    manifest: Dict[str, Any] = {}
    if ev_dir and os.path.isfile(os.path.join(ev_dir, "manifest.json")):
        with open(os.path.join(ev_dir, "manifest.json"), encoding="utf-8") as handle:
            manifest = json.load(handle)

    final_state = manifest.get("finalState") or ""
    start_failure = manifest.get("startFailure")
    missing = manifest.get("missing") or []
    required_missing = sum(1 for m in missing if m.get("requirement") == "required")
    timings = manifest.get("timings") or {}
    engine_wall_ms = timings.get("runWallMs")
    model_calls = count_model_calls(ev_dir) if ev_dir else 0

    if ev_dir:
        check_status, check_reason = evaluate_checks(task, run_tag, ev_dir, adb)
    else:
        check_status, check_reason = ("unverifiable", "check:unverifiable") if classify_verifiability(task)[0] != "verifiable" else ("fail", "check:no_evidence")

    verdict, verified, reason = compute_verdict(
        task=task,
        final_state=final_state,
        required_missing=required_missing,
        start_failure=start_failure or (f"run_case_exit:{proc.returncode}" if not manifest and proc.returncode != 0 else None),
        check_status=check_status,
        check_reason=check_reason,
    )

    return {
        "task": task.id,
        "mikaPath": task.rel_path,
        "suite": task.suite,
        "category": task.category,
        "app": task.primary_app,
        "pool": task.partition,
        "verdict": verdict,
        "verified": verified,
        "engineWallMs": engine_wall_ms,
        "modelCalls": model_calls,
        "checkReason": reason,
        "finalState": final_state,
        "marker": resolved_marker,
        "evidenceDir": ev_dir,
    }


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run Mika's 72 mappable eval tasks through loop/f7/run-case.sh.")
    parser.add_argument("--bank-dir", default=DEFAULT_BANK_DIR, help="Path to Mika eval/tasks directory")
    parser.add_argument("--run-case", default=DEFAULT_RUN_CASE, help="Path to loop/f7/run-case.sh")
    parser.add_argument("--pool", default="tune", choices=("tune", "holdout", "all"), help="Pool to run (default: tune; holdout never runs by default)")
    parser.add_argument("--suite", default=None, help="Filter by top-level directory (write, web, read, skills, memory, impossible, irreversible)")
    parser.add_argument("--app", default=None, help="Filter by capability app (alarm, calendar, contacts, files, calculator, notes, weather, web)")
    parser.add_argument("--tasks", default=None, help="Comma-separated list of Mika task IDs")
    parser.add_argument("--smoke", action="store_true", help="Run the curated 10-task tune smoke subset")
    parser.add_argument("--verifiable-only", action="store_true", help="Skip check:unverifiable tasks")
    parser.add_argument("--limit", type=int, default=None, help="Maximum number of tasks to run")
    parser.add_argument("--mode", default="main", choices=("auto", "full-vd", "main"), help="Display mode passed to run-case.sh")
    parser.add_argument("--engine", default="mika", choices=("old", "mika"), help="Engine passed to run-case.sh")
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"), help="adb serial")
    parser.add_argument("--out-root", default=DEFAULT_EVIDENCE_ROOT, help="Evidence root (default loop/evidence/F7/bank)")
    parser.add_argument("--dry-run", action="store_true", help="List selected tasks, resets, and check status without touching a device")
    parser.add_argument("--generate-registry", nargs="?", const=DEFAULT_REGISTRY, default=None, help="Write bank-registry.json and exit")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    all_tasks = load_mappable_tasks(args.bank_dir)

    if args.generate_registry:
        reg = build_registry(all_tasks)
        with open(args.generate_registry, "w", encoding="utf-8") as handle:
            json.dump(reg, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
        print(
            f"wrote {args.generate_registry}: {reg['total']} mappable "
            f"(tune={reg['tune']}, holdout={reg['holdout']}, "
            f"verifiable={reg['verifiable']}, unverifiable={reg['unverifiable']})"
        )
        return 0

    task_ids = [x.strip() for x in args.tasks.split(",") if x.strip()] if args.tasks else None
    selected = filter_tasks(
        all_tasks,
        pool=args.pool,
        suite=args.suite,
        app=args.app,
        task_ids=task_ids,
        smoke=args.smoke,
        verifiable_only=args.verifiable_only,
        limit=args.limit,
    )
    if not selected:
        print("no matching tasks selected", file=sys.stderr)
        return 2

    if args.dry_run:
        print(f"selected {len(selected)} task(s) (pool={args.pool}, engine={args.engine}, mode={args.mode}):")
        for idx, t in enumerate(selected, 1):
            status, reason = classify_verifiability(t)
            tag = f"f7-dry-{idx:02d}"
            marker = substitute_run_marker(t.marker, tag) if t.marker else None
            resets = [" ".join(c) for c in reset_commands_for(t, marker)]
            print(f"  {idx:2d}. {t.id} [{t.partition}/{t.suite}] app={t.primary_app} check={status}{f' ({reason})' if reason else ''} resets={len(resets)}")
        return 0

    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    out_dir = os.path.join(args.out_root, stamp)
    adb = make_adb_runner(args.serial)
    rows: List[Dict[str, Any]] = []
    for idx, task in enumerate(selected, 1):
        run_tag = f"f7-{stamp}-{idx:02d}"
        row = run_single_task(
            task=task,
            run_tag=run_tag,
            out_dir=out_dir,
            mode=args.mode,
            engine=args.engine,
            serial=args.serial,
            run_case_script=args.run_case,
            adb=adb,
        )
        rows.append(row)

    meta = {"stamp": stamp, "pool": args.pool, "engine": args.engine, "mode": args.mode}
    md_path, jsonl_path = write_outputs(out_dir, rows, meta)
    print(format_markdown_report(rows, meta))
    print(f"markdown: {md_path}")
    print(f"jsonl:    {jsonl_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
