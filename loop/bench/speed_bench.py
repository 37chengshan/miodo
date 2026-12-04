#!/usr/bin/env python3
"""miodo Windows AVD 自动化回归基准（耗时 / 步数 / Token 量化工具）。

用法示例：
  # 1. 在 Windows AVD 上一键跑全量 8 个任务并保存结果：
  python3 loop/bench/speed_bench.py --out loop/bench/results/baseline.json

  # 2. 只跑指定任务：
  python3 loop/bench/speed_bench.py --tasks T1_settings_font,T5_chat_send_dad --out /tmp/sub.json

  # 3. 对比基线与优化后结果：
  python3 loop/bench/speed_bench.py --compare loop/bench/results/baseline.json loop/bench/results/after.json

  # 4. 离线解析某次 logcat 文件：
  python3 loop/bench/speed_bench.py --parse-log /path/to/logcat.txt
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import statistics
import subprocess
import sys
import time
import uuid
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

MIODO_PKG = "dev.pocketagent.appui.proto"
MIODO_ACT = "dev.pocketagent.appui.MainActivity"
MIODO_A11Y = f"{MIODO_PKG}/dev.pocketagent.m0c.M0cService"
BENCHCHAT_PKG = "dev.pocketagent.benchchat"
WIN_ADB = r"F:\Android_Local\Sdk\platform-tools\adb.exe"

KV_RE = re.compile(r"(\w+)=([^\s]+)")
DEVICE_LOG_TIME_RE = re.compile(r"^\s*(?:\d{4}-)?(\d{2}-\d{2} \d{2}:\d{2}):\d{2}")


@dataclass
class LlmCallMetric:
    step: int
    model: str
    effort: str
    images: int
    first_ms: int
    ms: int
    in_tok: int
    out_tok: int
    reason_tok: int
    calls: int
    err: str


@dataclass
class StepMetric:
    step: int
    tool: str
    llm_cum_ms: int
    action_wait_ms: int
    wait_ms: int


@dataclass
class TaskResult:
    task_id: str
    name: str
    category: str
    expected_ending: str
    actual_ending: str
    passed: bool
    fail_reason: str
    run_id: str
    wall_ms: int
    total_ms: int
    llm_total_ms: int
    action_wait_total_ms: int
    steps: int
    llm_calls: int
    llm_errors: int
    avg_in_tok: float
    max_in_tok: int
    first_in_tok: int
    total_in_tok: int
    total_out_tok: int
    avg_llm_ms: float
    max_llm_ms: int
    ocr_count: int
    vd_observe_count: int
    appskill_matched: str
    approval_clicked: bool
    benchchat_verified: Optional[bool]
    tools: List[str] = field(default_factory=list)
    llm_series: List[Dict[str, Any]] = field(default_factory=list)
    step_series: List[Dict[str, Any]] = field(default_factory=list)
    models_used: List[str] = field(default_factory=list)
    device_run_start: Optional[str] = None
    device_run_end: Optional[str] = None


def parse_kv(line: str) -> Dict[str, str]:
    return {m.group(1): m.group(2) for m in KV_RE.finditer(line)}


def read_windows_text(path: Path) -> str:
    data = path.read_bytes()
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16")
    return data.decode("utf-8-sig", errors="replace")


def parse_logcat(text: str) -> Dict[str, Any]:
    """从 logcat 中提取 M0C 结构化指标（不记录任何 key / 原文内容）。"""
    run_id = ""
    appskill_matched = "none"
    llm_calls: List[LlmCallMetric] = []
    steps: List[StepMetric] = []
    ocr_count = 0
    vd_observe_count = 0
    ending = "timeout"
    engine_reason = "none"
    rule = "none"
    total_ms = 0
    llm_total_ms = 0
    action_wait_total_ms = 0
    benchchat_sent_lines: List[str] = []
    device_run_start = None
    device_run_end = None
    last_action = ""

    for line in text.splitlines():
        if "BENCHCHAT" in line and "SENT " in line:
            benchchat_sent_lines.append(line.split("SENT ", 1)[1].strip())
        if "mika-start " in line:
            kv = parse_kv(line.split("mika-start ", 1)[1])
            if kv.get("run"):
                run_id = kv["run"]
                stamp = DEVICE_LOG_TIME_RE.match(line)
                device_run_start = stamp.group(1) if stamp else None
                device_run_end = None
        elif "appskill-match " in line:
            kv = parse_kv(line.split("appskill-match ", 1)[1])
            if kv.get("matched"):
                appskill_matched = kv["matched"]
        elif "mika-llm " in line:
            kv = parse_kv(line.split("mika-llm ", 1)[1])
            if run_id and kv.get("run") and kv["run"] != run_id:
                continue
            llm_calls.append(
                LlmCallMetric(
                    step=int(kv.get("step", "0") or 0),
                    model=kv.get("model", ""),
                    effort=kv.get("effort", ""),
                    images=int(kv.get("images", "0") or 0),
                    first_ms=int(kv.get("firstMs", "-1") or -1),
                    ms=int(kv.get("ms", "0") or 0),
                    in_tok=int(kv.get("in", "0") or 0),
                    out_tok=int(kv.get("out", "0") or 0),
                    reason_tok=int(kv.get("reasonTok", "0") or 0),
                    calls=int(kv.get("calls", "0") or 0),
                    err=kv.get("err", "none"),
                )
            )
        elif "mika-step " in line:
            kv = parse_kv(line.split("mika-step ", 1)[1])
            if run_id and kv.get("run") and kv["run"] != run_id:
                continue
            steps.append(
                StepMetric(
                    step=int(kv.get("step", "0") or 0),
                    tool=kv.get("tool", ""),
                    llm_cum_ms=int(kv.get("llmMs", "0") or 0),
                    action_wait_ms=int(kv.get("actionWaitMs", "0") or 0),
                    wait_ms=int(kv.get("waitMs", "0") or 0),
                )
            )
        elif "mika-ocr " in line:
            ocr_count += 1
        elif "vd-observe " in line:
            vd_observe_count += 1
        elif "mika-end " in line:
            kv = parse_kv(line.split("mika-end ", 1)[1])
            if run_id and kv.get("run") and kv["run"] != run_id:
                continue
            ending = kv.get("ending", "other")
            stamp = DEVICE_LOG_TIME_RE.match(line)
            device_run_end = stamp.group(1) if stamp else None
            last_action = kv.get("lastAction", "")
            engine_reason = kv.get("engineReason", "none")
            rule = kv.get("rule", "none")
            total_ms = int(kv.get("totalMs", "0") or 0)
            llm_total_ms = int(kv.get("llmTotalMs", "0") or 0)
            action_wait_total_ms = int(kv.get("actionWaitTotalMs", "0") or 0)

    valid_llm = [c for c in llm_calls if c.in_tok > 0]
    in_toks = [c.in_tok for c in valid_llm]
    llm_ms_list = [c.ms for c in llm_calls if c.ms > 0]

    return {
        "run_id": run_id,
        "appskill_matched": appskill_matched,
        "ending": ending,
        "device_run_start": device_run_start,
        "device_run_end": device_run_end,
        "last_action": last_action,
        "engine_reason": engine_reason,
        "rule": rule,
        "total_ms": total_ms,
        "llm_total_ms": llm_total_ms or sum(c.ms for c in llm_calls),
        "action_wait_total_ms": action_wait_total_ms or sum(s.action_wait_ms for s in steps),
        "steps": max(len(steps), max((c.step for c in llm_calls), default=0)),
        "llm_calls": len(llm_calls),
        "llm_errors": sum(1 for c in llm_calls if c.err not in ("", "none")),
        "avg_in_tok": round(statistics.mean(in_toks), 1) if in_toks else 0.0,
        "max_in_tok": max(in_toks) if in_toks else 0,
        "first_in_tok": in_toks[0] if in_toks else 0,
        "total_in_tok": sum(in_toks),
        "total_out_tok": sum(c.out_tok for c in llm_calls),
        "avg_llm_ms": round(statistics.mean(llm_ms_list), 1) if llm_ms_list else 0.0,
        "max_llm_ms": max(llm_ms_list) if llm_ms_list else 0,
        "ocr_count": ocr_count,
        "vd_observe_count": vd_observe_count,
        "tools": [s.tool for s in steps],
        "llm_series": [asdict(c) for c in llm_calls],
        "step_series": [asdict(s) for s in steps],
        "models_used": sorted({c.model for c in llm_calls if c.model}),
        "benchchat_sent_lines": benchchat_sent_lines,
    }


def count_benchchat_sends(sent_jsonl: Optional[str], sent_lines: List[str], spec: Dict[str, str]) -> int:
    def matches(to: Any, body: Any) -> bool:
        if to != spec["to"] or not isinstance(body, str):
            return False
        return body == spec["body"] if "body" in spec else spec["body_contains"] in body

    if sent_jsonl is not None:
        rows = []
        for line in sent_jsonl.splitlines():
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(row, dict):
                rows.append(row)
        return sum(matches(row.get("to"), row.get("body")) for row in rows)
    count = 0
    for line in sent_lines:
        head, marker, body = line.partition(" body=")
        if marker and head.startswith("to=") and matches(head[3:], body):
            count += 1
    return count


class WinBridgeClient:
    def __init__(self, owner: str, avd: str, serial: str = "emulator-5554") -> None:
        self.owner = owner
        self.avd = avd
        self.serial = serial

    def _run(self, args: List[str], timeout: int = 60, check: bool = True) -> subprocess.CompletedProcess:
        cmd = ["winbridge", "--owner", self.owner] + args
        res = subprocess.run(cmd, capture_output=True, encoding="utf-8", timeout=timeout)
        if check and res.returncode != 0:
            raise RuntimeError(f"cmd failed ({res.returncode}): {' '.join(cmd)}\n{res.stdout}\n{res.stderr}")
        return res

    def lock_acquire(self, resource: str, ttl: int, reason: str) -> None:
        self._run(["lock", "acquire", resource, "--ttl", str(ttl), "--reason", reason])

    def lock_release(self, resource: str) -> None:
        self._run(["lock", "release", resource], check=False)

    def emu_start(self) -> None:
        self._run(["emu", "start", "--kind", "avd", "--name", self.avd], timeout=60, check=False)
        deadline = time.time() + 90
        while time.time() < deadline:
            out = self.adb_shell("getprop sys.boot_completed", check=False).strip()
            if out == "1":
                return
            time.sleep(2)
        raise RuntimeError(f"AVD {self.avd} boot timeout")

    def emu_stop(self) -> None:
        self._run(["emu", "stop", "--kind", "avd", "--name", self.avd], timeout=30, check=False)

    def pwsh(self, script: str, timeout: int = 60, check: bool = True) -> str:
        res = self._run(["exec", "--runtime", "pwsh", script], timeout=timeout, check=check)
        try:
            data = json.loads(res.stdout)
            if check and data.get("exit_code", 0) != 0:
                raise RuntimeError(f"pwsh exit {data.get('exit_code')}: {data.get('stderr', '')}\n{data.get('stdout', '')}")
            return data.get("stdout", "")
        except json.JSONDecodeError:
            return res.stdout

    def adb(self, args: List[str], timeout: int = 45, check: bool = True) -> str:
        # 使用 Base64 编码命令避免 PowerShell 引号转义问题
        joined = " ".join(self._ps_quote(a) for a in ["-s", self.serial] + args)
        ps = f"[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new(); & '{WIN_ADB}' {joined}"
        return self.pwsh(ps, timeout=timeout, check=check)

    def adb_shell(self, sh_cmd: str, timeout: int = 45, check: bool = True) -> str:
        b64 = base64.b64encode(sh_cmd.encode("utf-8")).decode("ascii")
        # Android toybox/base64 supports `base64 -d`
        remote = f"echo {b64} | base64 -d | sh"
        return self.adb(["shell", remote], timeout=timeout, check=check)

    @staticmethod
    def _ps_quote(s: str) -> str:
        return "'" + s.replace("'", "''") + "'"


def ensure_emulator_ready(wb: WinBridgeClient) -> None:
    """确保屏幕点亮、无障碍启用、无线调试开关与端口就绪（严禁 pm clear，无损保留配置）。"""
    if wb.adb_shell("id -u", check=False).strip() == "0":
        raise RuntimeError("Bench needs Android shell UID for pairing. Run adb unroot before retrying.")
    wb.adb_shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard", check=False)
    wb.adb_shell(
        f"settings put global adb_wifi_enabled 1; "
        f"settings put secure enabled_accessibility_services {MIODO_A11Y}; "
        f"settings put secure accessibility_enabled 1",
        check=False,
    )
    time.sleep(1.5)


def try_approve_send_dialog(wb: WinBridgeClient, probe_text: str = "") -> bool:
    """优先通过调试广播在进程内批准发送门禁（避免 uiautomator dump 抢断无障碍服务 M0cService）；仅兜底时用 UI 点击并立即恢复无障碍。"""
    if "WAITING=Approve" in probe_text:
        wb.adb_shell(
            f"am broadcast -a dev.pocketagent.m0c.CMD -n {MIODO_PKG}/dev.pocketagent.appui.inbox.EngineTestHooks --es cmd approve",
            check=False,
        )
        time.sleep(1.0)
        probe_after = wb.adb_shell(
            f"cat /data/data/{MIODO_PKG}/files/probe.txt 2>/dev/null || run-as {MIODO_PKG} cat files/probe.txt 2>/dev/null || true",
            check=False,
        )
        if "WAITING=Approve" not in probe_after:
            return True
    wb.adb_shell(f"am start -n {MIODO_PKG}/{MIODO_ACT} --ez skipWelcome true", check=False)
    time.sleep(1.5)
    xml = wb.adb_shell("uiautomator dump /sdcard/bench_ui.xml >/dev/null 2>&1 && cat /sdcard/bench_ui.xml", check=False)
    wb.adb_shell(
        f"settings put secure enabled_accessibility_services {MIODO_A11Y}; settings put secure accessibility_enabled 1",
        check=False,
    )
    if not xml:
        return False
    hold_labels = r"(?:按住批准|按住允许|Hold to Allow|Hold to Approve)"
    tap_labels = r"(?:批准这一次|允许并解锁|确认发送|允许发送|Allow and unlock|Allow once|Approve|Allow|Confirm|Continue)"
    for labels, hold in ((hold_labels, True), (tap_labels, False)):
        patterns = [
            rf'(?:text|content-desc)="{labels}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
            rf'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*?(?:text|content-desc)="{labels}"',
        ]
        for pat in patterns:
            m = re.search(pat, xml)
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
                if hold:
                    wb.adb_shell(f"input swipe {cx} {cy} {cx} {cy} 1000", check=False)
                else:
                    wb.adb_shell(f"input tap {cx} {cy}", check=False)
                return True
    # 若为回复式确认（owner_answer_hint），点击输入框回复 yes 并发送
    ans_labels = r"(?:Type your answer|输入你的回答|输入回复)"
    for pat in (
        rf'text="{ans_labels}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
        rf'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*?text="{ans_labels}"',
    ):
        m = re.search(pat, xml)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
            wb.adb_shell(f"input tap {cx} {cy}", check=False)
            time.sleep(0.5)
            wb.adb_shell("input text yes", check=False)
            time.sleep(0.5)
            # 优先点发送图标（输入框右侧），否则发回车
            xml2 = wb.adb_shell("uiautomator dump /sdcard/bench_ui2.xml >/dev/null 2>&1 && cat /sdcard/bench_ui2.xml", check=False)
            wb.adb_shell(
                f"settings put secure enabled_accessibility_services {MIODO_A11Y}; settings put secure accessibility_enabled 1",
                check=False,
            )
            send_m = re.search(
                r'(?:text|content-desc)="(?:Send|发送|Submit|提交)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
                xml2 or "",
            )
            if send_m:
                sx1, sy1, sx2, sy2 = map(int, send_m.groups())
                wb.adb_shell(f"input tap {(sx1 + sx2) // 2} {(sy1 + sy2) // 2}", check=False)
            else:
                wb.adb_shell("input keyevent KEYCODE_ENTER", check=False)
            return True
    return False


def read_benchchat_receipts(wb: WinBridgeClient) -> Optional[str]:
    # Keep the receipt bytes ASCII across ADB, PowerShell and the winbridge client.
    encoded = wb.adb_shell(
        f"run-as {BENCHCHAT_PKG} cat files/sent.jsonl 2>/dev/null | base64",
        check=False,
    ).strip()
    if not encoded:
        return None
    try:
        return base64.b64decode("".join(encoded.split()), validate=True).decode("utf-8")
    except (ValueError, UnicodeError):
        return None


def benchchat_case(task: Dict[str, Any]) -> Tuple[str, Optional[Dict[str, str]]]:
    prompt = task["prompt"]
    spec = task.get("verify_benchchat")
    if not task.get("unique_benchchat_body"):
        return prompt, spec
    body = (spec or {}).get("body")
    if not body or prompt.count(body) != 1:
        raise ValueError("A unique benchchat case needs one exact body in the task prompt")
    # Give each trial its own message identity. An unresolved send from a prior trial still blocks that prior body.
    unique = f"{body}（测试编号 {uuid.uuid4().hex[:8]}）"
    return prompt.replace(body, f"「{unique}」"), dict(spec, body=unique)


def expected_task_ending(task: Dict[str, Any], parsed: Dict[str, Any]) -> Tuple[str, List[str]]:
    expected = task.get("expected_ending", "done")
    errors: List[str] = []
    cutoff = task.get("tomorrow_alarm_local_time")
    if cutoff is None:
        return expected, errors
    start, end = parsed["device_run_start"], parsed["device_run_end"]
    if not start or not end:
        return expected, ["alarm_device_time_unverified"]
    start_day, start_time = start.split()
    end_day, end_time = end.split()
    if start_day != end_day or end_time < start_time or (start_time < cutoff) != (end_time < cutoff):
        return expected, ["alarm_device_time_boundary"]
    if start_time < cutoff:
        expected = "failed"
        if parsed["engine_reason"] != "alarm_date_requires_ui":
            errors.append("alarm_safe_handoff_missing")
        if parsed["steps"] != 0 or parsed["llm_calls"] != 0 or parsed["last_action"] != "none":
            errors.append("alarm_safe_handoff_had_activity")
    return expected, errors


def run_single_task(wb: WinBridgeClient, task: Dict[str, Any], run_mode: str = "auto", max_task_sec: int = 0) -> TaskResult:
    tid = task["id"]
    prompt, benchchat_spec = benchchat_case(task)
    timeout_sec = int(task.get("timeout_sec", 180))
    if max_task_sec > 0:
        timeout_sec = min(timeout_sec, max_task_sec)

    # 1. 清理目标 App 状态（严禁 pm clear miodo）
    wb.adb_shell(f"am force-stop {MIODO_PKG}", check=False)
    for pkg in task.get("reset_packages", []):
        wb.adb_shell(f"am force-stop {pkg}", check=False)
    receipt_reset = False
    if task.get("reset_benchchat_sent"):
        reset = wb.adb_shell(
            f"run-as {BENCHCHAT_PKG} rm -f files/sent.jsonl 2>/dev/null && printf cleared",
            check=False,
        )
        receipt_reset = reset.strip() == "cleared"

    wb.adb_shell(
        f"settings put secure enabled_accessibility_services {MIODO_A11Y}; "
        f"settings put secure accessibility_enabled 1",
        check=False,
    )
    wb.adb(["logcat", "-c"])
    time.sleep(0.5)

    # 2. 通过 debug intent 自动下发任务
    start_ts = time.time()
    # 用 python/base64 避免中文参数编码问题：在设备侧用 sh 解码中文传入 am start
    prompt_b64 = base64.b64encode(prompt.encode("utf-8")).decode("ascii")
    launch_sh = (
        f'DRAFT="$(echo {prompt_b64} | base64 -d)"; '
        f'am start -n {MIODO_PKG}/{MIODO_ACT} '
        f'--ez skipWelcome true --ez autoSend true --ez autoApproveCrossApp true --ez autoApproveTap true '
        f'--es runMode {run_mode} --es draft "$DRAFT"'
    )
    wb.adb_shell(launch_sh, timeout=30)

    # 3. 轮询直到 mika-end 或超时（若 probe 显示未进循环即终态则提前退出）
    approval_clicked = False
    deadline = start_ts + timeout_sec
    log_text = ""
    terminal_probe_hits = 0
    while time.time() < deadline:
        time.sleep(3)
        log_text = wb.adb(["logcat", "-d", "-v", "threadtime", "-s", "M0C:I", "BENCHCHAT:I"], timeout=30, check=False)
        if "mika-end " in log_text:
            break
        probe = wb.adb_shell(
            f"cat /data/data/{MIODO_PKG}/files/probe.txt 2>/dev/null || run-as {MIODO_PKG} cat files/probe.txt 2>/dev/null || true",
            check=False,
        )
        if task.get("auto_approve_send") and not approval_clicked and ("WAITING=Approve" in probe or "mika-owner-confirm" in log_text):
            # 先给 MainActivity.autoApproveTap 进程内自动放行留出 1.5s，避免抢调 uiautomator
            time.sleep(1.5)
            probe = wb.adb_shell(
                f"cat /data/data/{MIODO_PKG}/files/probe.txt 2>/dev/null || run-as {MIODO_PKG} cat files/probe.txt 2>/dev/null || true",
                check=False,
            )
            if "WAITING=Approve" not in probe and "mika-owner-confirm" not in log_text:
                approval_clicked = True
                terminal_probe_hits = 0
                continue
            if try_approve_send_dialog(wb, probe):
                approval_clicked = True
                terminal_probe_hits = 0
                continue
        if any(s in probe for s in ("STATE=Stopped", "STATE=Failed", "STATE=Done")) and "WAITING=none" in probe:
            terminal_probe_hits += 1
            if terminal_probe_hits >= 2 and (time.time() - start_ts) >= 8:
                break
        else:
            terminal_probe_hits = 0

    wall_ms = int((time.time() - start_ts) * 1000)
    # 最终再抓一次完整 M0C 日志
    log_text = wb.adb(["logcat", "-d", "-v", "threadtime", "-s", "M0C:I", "BENCHCHAT:I"], timeout=30, check=False)
    parsed = parse_logcat(log_text)

    # 4. 客观验收
    benchchat_verified: Optional[bool] = None
    benchchat_sends = 0
    if benchchat_spec is not None:
        sent_jsonl = read_benchchat_receipts(wb) if receipt_reset else None
        benchchat_sends = count_benchchat_sends(sent_jsonl, parsed["benchchat_sent_lines"], benchchat_spec)
        benchchat_verified = benchchat_sends == 1

    expected, fail_reasons = expected_task_ending(task, parsed)
    actual = parsed["ending"]
    if actual != expected:
        fail_reasons.append(f"ending={actual}(expect {expected}, reason={parsed['engine_reason']})")
    if benchchat_verified is False:
        fail_reasons.append("benchchat_receipt_missing" if benchchat_sends == 0 else "benchchat_duplicate_send")
    # 检查模型违规：只能用 deepseek-v4.1-flash-eco
    non_eco = [m for m in parsed["models_used"] if m and "eco" not in m.lower()]
    if non_eco:
        fail_reasons.append(f"non_eco_model={','.join(non_eco)}")

    passed = len(fail_reasons) == 0
    return TaskResult(
        task_id=tid,
        name=task["name"],
        category=task["category"],
        expected_ending=expected,
        actual_ending=actual,
        passed=passed,
        fail_reason="; ".join(fail_reasons) if fail_reasons else "ok",
        run_id=parsed["run_id"],
        wall_ms=wall_ms,
        total_ms=parsed["total_ms"] or wall_ms,
        llm_total_ms=parsed["llm_total_ms"],
        action_wait_total_ms=parsed["action_wait_total_ms"],
        steps=parsed["steps"],
        llm_calls=parsed["llm_calls"],
        llm_errors=parsed["llm_errors"],
        avg_in_tok=parsed["avg_in_tok"],
        max_in_tok=parsed["max_in_tok"],
        first_in_tok=parsed["first_in_tok"],
        total_in_tok=parsed["total_in_tok"],
        total_out_tok=parsed["total_out_tok"],
        avg_llm_ms=parsed["avg_llm_ms"],
        max_llm_ms=parsed["max_llm_ms"],
        ocr_count=parsed["ocr_count"],
        vd_observe_count=parsed["vd_observe_count"],
        appskill_matched=parsed["appskill_matched"],
        approval_clicked=approval_clicked,
        benchchat_verified=benchchat_verified,
        tools=parsed["tools"],
        llm_series=parsed["llm_series"],
        step_series=parsed["step_series"],
        models_used=parsed["models_used"],
        device_run_start=parsed["device_run_start"],
        device_run_end=parsed["device_run_end"],
    )


def format_markdown_table(results: List[Dict[str, Any]]) -> str:
    headers = [
        "任务", "结果", "总耗时(s)", "步数", "LLM次",
        "首步Tok", "均入Tok", "峰值Tok", "LLM总(s)", "单步LLM(s)", "动作等(s)", "OCR次", "工具链路"
    ]
    lines = [
        "| " + " | ".join(headers) + " |",
        "|" + "|".join(["---"] * len(headers)) + "|",
    ]
    for r in results:
        status = "PASS" if r["passed"] else f"FAIL({r['actual_ending']})"
        tools_str = "→".join(r["tools"][:6]) + (f"…(+{len(r['tools'])-6})" if len(r["tools"]) > 6 else "")
        lines.append(
            f"| {r['task_id']} {r['name']} | {status} | {r['total_ms']/1000:.1f} | {r['steps']} | {r['llm_calls']} | "
            f"{r['first_in_tok']} | {r['avg_in_tok']:.0f} | {r['max_in_tok']} | "
            f"{r['llm_total_ms']/1000:.1f} | {r['avg_llm_ms']/1000:.1f} | {r['action_wait_total_ms']/1000:.1f} | "
            f"{r['ocr_count']} | `{tools_str or '-'}` |"
        )
    if results:
        n = len(results)
        pass_cnt = sum(1 for r in results if r["passed"])
        tot_s = sum(r["total_ms"] for r in results) / 1000.0
        avg_steps = statistics.mean(r["steps"] for r in results)
        avg_in = statistics.mean(r["avg_in_tok"] for r in results if r["avg_in_tok"] > 0) if any(r["avg_in_tok"] > 0 for r in results) else 0
        max_in = max(r["max_in_tok"] for r in results)
        llm_s = sum(r["llm_total_ms"] for r in results) / 1000.0
        avg_llm = statistics.mean(r["avg_llm_ms"] for r in results if r["avg_llm_ms"] > 0) if any(r["avg_llm_ms"] > 0 for r in results) else 0
        act_s = sum(r["action_wait_total_ms"] for r in results) / 1000.0
        ocr_tot = sum(r["ocr_count"] for r in results)
        lines.append(
            f"| **汇总 ({pass_cnt}/{n} PASS)** | **{pass_cnt}/{n}** | **{tot_s:.1f}** | **均{avg_steps:.1f}** | "
            f"**{sum(r['llm_calls'] for r in results)}** | - | **{avg_in:.0f}** | **{max_in}** | "
            f"**{llm_s:.1f}** | **{avg_llm/1000:.1f}** | **{act_s:.1f}** | **{ocr_tot}** | - |"
        )
    return "\n".join(lines)


def format_compare_table(base_data: Dict[str, Any], new_data: Dict[str, Any]) -> str:
    b_map = {r["task_id"]: r for r in base_data["results"]}
    n_map = {r["task_id"]: r for r in new_data["results"]}
    ids = list(b_map.keys()) + [k for k in n_map.keys() if k not in b_map]

    lines = [
        f"### 基准对比：{base_data.get('label', 'baseline')} → {new_data.get('label', 'after')}",
        "",
        "| 任务 | 状态(前→后) | 总耗时(s) | 步数 | 均入Token | 峰值Token | 单步LLM(s) |",
        "|---|---|---|---|---|---|---|",
    ]
    def pct(old: float, new: float) -> str:
        if old <= 0:
            return "-"
        diff = (new - old) / old * 100.0
        return f"{diff:+.0f}%"

    for tid in ids:
        b = b_map.get(tid)
        n = n_map.get(tid)
        if not b or not n:
            continue
        bs = "PASS" if b["passed"] else "FAIL"
        ns = "PASS" if n["passed"] else "FAIL"
        lines.append(
            f"| {tid} {n['name']} | {bs}→{ns} | "
            f"{b['total_ms']/1000:.1f}→{n['total_ms']/1000:.1f} ({pct(b['total_ms'], n['total_ms'])}) | "
            f"{b['steps']}→{n['steps']} ({pct(b['steps'], n['steps'])}) | "
            f"{b['avg_in_tok']:.0f}→{n['avg_in_tok']:.0f} ({pct(b['avg_in_tok'], n['avg_in_tok'])}) | "
            f"{b['max_in_tok']}→{n['max_in_tok']} ({pct(b['max_in_tok'], n['max_in_tok'])}) | "
            f"{b['avg_llm_ms']/1000:.1f}→{n['avg_llm_ms']/1000:.1f} ({pct(b['avg_llm_ms'], n['avg_llm_ms'])}) |"
        )

    common_b = [b_map[tid] for tid in ids if tid in b_map and tid in n_map]
    common_n = [n_map[tid] for tid in ids if tid in b_map and tid in n_map]
    if common_b:
        b_tot = sum(r["total_ms"] for r in common_b)
        n_tot = sum(r["total_ms"] for r in common_n)
        b_st = sum(r["steps"] for r in common_b)
        n_st = sum(r["steps"] for r in common_n)
        b_in = statistics.mean(r["avg_in_tok"] for r in common_b if r["avg_in_tok"] > 0)
        n_in = statistics.mean(r["avg_in_tok"] for r in common_n if r["avg_in_tok"] > 0)
        b_pk = max(r["max_in_tok"] for r in common_b)
        n_pk = max(r["max_in_tok"] for r in common_n)
        b_lm = statistics.mean(r["avg_llm_ms"] for r in common_b if r["avg_llm_ms"] > 0)
        n_lm = statistics.mean(r["avg_llm_ms"] for r in common_n if r["avg_llm_ms"] > 0)
        b_ok = sum(1 for r in common_b if r["passed"])
        n_ok = sum(1 for r in common_n if r["passed"])
        lines.append(
            f"| **总计/均值** | **{b_ok}/{len(common_b)}→{n_ok}/{len(common_n)}** | "
            f"**{b_tot/1000:.1f}→{n_tot/1000:.1f} ({pct(b_tot, n_tot)})** | "
            f"**{b_st}→{n_st} ({pct(b_st, n_st)})** | "
            f"**{b_in:.0f}→{n_in:.0f} ({pct(b_in, n_in)})** | "
            f"**{b_pk}→{n_pk} ({pct(b_pk, n_pk)})** | "
            f"**{b_lm/1000:.1f}→{n_lm/1000:.1f} ({pct(b_lm, n_lm)})** |"
        )
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser(description="miodo Windows AVD 速度与 Token 回归基准")
    ap.add_argument("--tasks-file", default="loop/bench/tasks.json")
    ap.add_argument("--tasks", default="", help="逗号分隔的任务 ID 子集；留空跑全部")
    ap.add_argument("--avd", default="miodo_pixel7")
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--owner", default="agy-speed")
    ap.add_argument("--lock-name", default="miodo-avd")
    ap.add_argument("--lock-ttl", type=int, default=2400)
    ap.add_argument("--run-mode", default="auto", choices=["auto", "full-vd", "main"])
    ap.add_argument("--label", default="baseline")
    ap.add_argument("--out", default="", help="结果 JSON 保存路径")
    ap.add_argument("--no-lock", action="store_true", help="调用方已持有锁，跳过加解锁")
    ap.add_argument("--keep-emu", action="store_true", help="跑完不自动关模拟器")
    ap.add_argument("--skip-start", action="store_true", help="AVD 已就绪，跳过 emu_start")
    ap.add_argument("--max-task-sec", type=int, default=0, help="可选单任务最大等待秒数上限（0 表示按 tasks.json）")
    ap.add_argument("--compare", nargs=2, metavar=("BASE_JSON", "NEW_JSON"), help="对比两份结果 JSON")
    ap.add_argument("--merge", nargs="+", metavar="JSON_FILE", help="合并多份分批结果 JSON 并输出总表（需配合 --out）")
    ap.add_argument("--parse-log", default="", help="离线解析单个 logcat 文件")
    args = ap.parse_args()

    if args.merge:
        merged: List[Dict[str, Any]] = []
        seen = set()
        for fp in args.merge:
            d = json.loads(Path(fp).read_text(encoding="utf-8"))
            for r in d.get("results", []):
                if r["task_id"] not in seen:
                    merged.append(r)
                    seen.add(r["task_id"])
        table = format_markdown_table(merged)
        print("\n" + table + "\n")
        if args.out:
            out_path = Path(args.out)
            out_path.parent.mkdir(parents=True, exist_ok=True)
            payload = {
                "label": args.label,
                "suite": "miodo-core-speed-v1",
                "avd": args.avd,
                "run_mode": args.run_mode,
                "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S"),
                "results": merged,
                "markdown": table,
            }
            out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
            print(f"[bench] merged {len(merged)} tasks to {out_path}")
        return 0

    if args.compare:
        b = json.loads(Path(args.compare[0]).read_text(encoding="utf-8"))
        n = json.loads(Path(args.compare[1]).read_text(encoding="utf-8"))
        print(format_compare_table(b, n))
        return 0

    if args.parse_log:
        parsed = parse_logcat(read_windows_text(Path(args.parse_log)))
        print(json.dumps(parsed, ensure_ascii=False, indent=2))
        return 0

    suite = json.loads(Path(args.tasks_file).read_text(encoding="utf-8"))
    tasks = suite["tasks"]
    if args.tasks:
        wanted = {t.strip() for t in args.tasks.split(",") if t.strip()}
        tasks = [t for t in tasks if t["id"] in wanted]
        if not tasks:
            print(f"ERROR: no tasks matched {wanted}", file=sys.stderr)
            return 2

    wb = WinBridgeClient(owner=args.owner, avd=args.avd, serial=args.serial)
    results: List[Dict[str, Any]] = []
    locked = False
    try:
        if not args.no_lock:
            wb.lock_acquire(args.lock_name, args.lock_ttl, f"speed_bench:{args.label}")
            locked = True
        if not args.skip_start:
            print(f"[bench] starting AVD {args.avd} ...", flush=True)
            wb.emu_start()
        ensure_emulator_ready(wb)

        for idx, t in enumerate(tasks, 1):
            print(f"[bench] ({idx}/{len(tasks)}) running {t['id']} ({t['name']}) ...", flush=True)
            res = run_single_task(wb, t, run_mode=args.run_mode, max_task_sec=args.max_task_sec)
            d = asdict(res)
            results.append(d)
            print(
                f"[bench]   -> {'PASS' if res.passed else 'FAIL'} ending={res.actual_ending} "
                f"total={res.total_ms/1000:.1f}s steps={res.steps} avgIn={res.avg_in_tok:.0f} "
                f"maxIn={res.max_in_tok} avgLlm={res.avg_llm_ms/1000:.1f}s ocr={res.ocr_count} "
                f"reason={res.fail_reason}",
                flush=True,
            )
    finally:
        if not args.keep_emu:
            print(f"[bench] stopping AVD {args.avd} ...", flush=True)
            wb.emu_stop()
        if locked:
            wb.lock_release(args.lock_name)
            print(f"[bench] released lock {args.lock_name}", flush=True)

    table = format_markdown_table(results)
    print("\n" + table + "\n")

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "label": args.label,
            "suite": suite["suite"],
            "avd": args.avd,
            "run_mode": args.run_mode,
            "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S"),
            "results": results,
            "markdown": table,
        }
        out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"[bench] saved to {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
