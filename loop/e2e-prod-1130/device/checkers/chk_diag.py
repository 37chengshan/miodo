#!/usr/bin/env python3
"""任务耗时拆解与诊断完结性检查器 (chk_diag.py)。

解析 `<run_dir>/latest-diagnostic.json`（匹配 `DiagnosticExport.kt` `miodo.run-summary/1` 导出格式）
以及 `<run_dir>/logcat-raw.txt`（及 `logcat-filtered.txt`）中的 `mika-start` ~ `mika-end` 分阶段耗时拆解：
- 总耗时 `< 405s`（`--max-total-sec` 可调）
- 统计 LLM 耗时 (`turns[].durationMs`)、动作等待耗时 (`actions[].durationMs`) 与首字延迟 (`firstTokenMs`)
- 验证任务状态完结性（`finalState == "Done"` 与 `mika-end` 匹配）

退出码：0=PASS, 1=FAIL, 2=UNVERIFIED（缺少必要诊断导出或日志）。
"""

import argparse
import datetime
import json
import os
import re
import sys
from typing import Any, Dict, List, Optional


WATCH_PREFIX_RE = re.compile(r"^\[[A-Z]+\]\s+")
LOGCAT_TS_RE = re.compile(r"^(?:\[[A-Z]+\]\s+)?(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+")


def _parse_logcat_ts_ms(line: str) -> Optional[float]:
    m = LOGCAT_TS_RE.match(line)
    if not m:
        return None
    # 使用固定闰年 2024 仅做同日/跨日差值计算
    try:
        dt = datetime.datetime.strptime("2024-" + m.group(1), "%Y-%m-%d %H:%M:%S.%f")
        return dt.timestamp() * 1000.0
    except ValueError:
        return None


def _analyze_logcat(lines: List[str]) -> Dict[str, Any]:
    start_ts: Optional[float] = None
    start_line: Optional[str] = None
    fallback_start_ts: Optional[float] = None
    end_ts: Optional[float] = None
    end_line: Optional[str] = None
    end_ending: Optional[str] = None
    end_rule: Optional[str] = None
    mika_steps: int = 0
    action_wait_ms_from_log: int = 0
    llm_ms_from_log: int = 0
    stall_warnings: int = 0

    for raw in lines:
        line = raw.strip()
        if not line:
            continue
        ts = _parse_logcat_ts_ms(line)

        if "mika-start" in line and start_ts is None:
            start_ts = ts
            start_line = line
        if fallback_start_ts is None and ("debug-send " in line or "plan-ok " in line):
            fallback_start_ts = ts

        if "mika-step" in line:
            mika_steps += 1
        m_plan = re.search(r"plan-ok\s+ms=(\d+)", line)
        if m_plan:
            llm_ms_from_log += int(m_plan.group(1))
        m_llm = re.search(r"\bllmMs=(\d+)", line)
        if m_llm:
            llm_ms_from_log += int(m_llm.group(1))
        m_wait = re.search(r"\b(?:waited|waitMs|actionMs)=(\d+)(?:ms)?", line)
        if m_wait:
            action_wait_ms_from_log += int(m_wait.group(1))
        if "ModelSlow" in line or "stall" in line.lower():
            stall_warnings += 1

        if re.search(r"(mika-end |engine-ended |run-ended |model-failed |plan-failed )", line):
            if "mika-end " in line or end_line is None:
                end_ts = ts
                end_line = line
                me = re.search(r"\bending=([^\s]+)", line)
                if me:
                    end_ending = me.group(1)
                mr = re.search(r"\brule=([^\s]+)", line)
                if mr:
                    end_rule = mr.group(1)

    effective_start = start_ts if start_ts is not None else fallback_start_ts
    log_duration_sec: Optional[float] = None
    if effective_start is not None and end_ts is not None:
        diff_ms = end_ts - effective_start
        if diff_ms < 0:
            # 仅在合理跨午夜回拨（补 24h 后 <= 12h）时加 86_400_000.0 ms，不再盲加 366 天
            if abs(diff_ms) < 86_400_000.0 and (diff_ms + 86_400_000.0) <= 43_200_000.0:
                diff_ms += 86_400_000.0
                log_duration_sec = round(diff_ms / 1000.0, 3)
            else:
                log_duration_sec = None
        else:
            log_duration_sec = round(diff_ms / 1000.0, 3)

    return {
        "hasMikaStart": start_line is not None,
        "hasMikaEnd": end_line is not None,
        "endLine": end_line,
        "endEnding": end_ending,
        "endRule": end_rule,
        "logDurationSec": log_duration_sec,
        "mikaSteps": mika_steps,
        "logLlmMs": llm_ms_from_log,
        "logActionWaitMs": action_wait_ms_from_log,
        "stallWarnings": stall_warnings,
    }


def check(
    run_dir: str,
    max_total_sec: float = 405.0,
    require_done: bool = True,
    require_diag: bool = True,
    allow_recovered_errors: bool = False,
) -> Dict[str, Any]:
    reasons: List[str] = []
    warnings: List[str] = []
    metrics: Dict[str, Any] = {
        "diagPresent": False,
        "finalState": None,
        "runId": None,
        "engine": None,
        "wallMs": None,
        "totalSec": None,
        "firstTokenMs": None,
        "turnsCount": 0,
        "llmTotalMs": 0,
        "actionsCount": 0,
        "actionTotalMs": 0,
        "otherMs": None,
        "errorsCount": 0,
        "logcat": {},
        "maxTotalSec": max_total_sec,
    }

    if not os.path.isdir(run_dir):
        return {
            "checker": "chk_diag",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": [f"运行目录不存在: {run_dir}"],
            "warnings": warnings,
        }

    # 同时读取 logcat-raw.txt 与 logcat-filtered.txt（跨文件剥离 [LABEL] 前缀去重，单文件内不去重）
    raw_lines: List[str] = []
    raw_norm_set = set()
    p_raw = os.path.join(run_dir, "logcat-raw.txt")
    if os.path.isfile(p_raw) and os.path.getsize(p_raw) > 0:
        with open(p_raw, "r", encoding="utf-8", errors="ignore") as f:
            for raw_line in f:
                s = raw_line.strip()
                if s:
                    raw_lines.append(s)
                    raw_norm_set.add(WATCH_PREFIX_RE.sub("", s))

    flt_only_lines: List[str] = []
    p_flt = os.path.join(run_dir, "logcat-filtered.txt")
    if os.path.isfile(p_flt) and os.path.getsize(p_flt) > 0:
        with open(p_flt, "r", encoding="utf-8", errors="ignore") as f:
            for flt_line in f:
                s = flt_line.strip()
                if not s:
                    continue
                norm = WATCH_PREFIX_RE.sub("", s)
                if norm not in raw_norm_set:
                    flt_only_lines.append(norm)

    log_lines: List[str] = raw_lines + flt_only_lines
    if log_lines:
        metrics["logcat"] = _analyze_logcat(log_lines)
    else:
        warnings.append("未找到非空 logcat-raw.txt / logcat-filtered.txt")

    # 查找诊断 JSON：latest-diagnostic.json 或 export.json 或 summary-*.json
    diag_path = None
    for candidate in ("latest-diagnostic.json", "export.json"):
        cp = os.path.join(run_dir, candidate)
        if os.path.isfile(cp) and os.path.getsize(cp) > 0:
            diag_path = cp
            break
    if diag_path is None:
        for fn in sorted(os.listdir(run_dir)):
            if fn.startswith("summary-") and fn.endswith(".json"):
                diag_path = os.path.join(run_dir, fn)
                break

    if diag_path is None:
        if require_diag:
            return {
                "checker": "chk_diag",
                "status": "UNVERIFIED",
                "exitCode": 2,
                "metrics": metrics,
                "reasons": ["缺少 latest-diagnostic.json（或 summary-*.json），无法核验任务完结性与分阶段耗时"],
                "warnings": warnings,
            }
    else:
        try:
            with open(diag_path, "r", encoding="utf-8") as f:
                doc = json.load(f)
        except Exception as exc:
            return {
                "checker": "chk_diag",
                "status": "UNVERIFIED",
                "exitCode": 2,
                "metrics": metrics,
                "reasons": [f"无法解析诊断文件 {os.path.basename(diag_path)}: {exc}"],
                "warnings": warnings,
            }

        metrics["diagPresent"] = True
        run = doc.get("run") if isinstance(doc.get("run"), dict) else doc
        metrics["runId"] = run.get("runId")
        metrics["engine"] = run.get("engine")
        metrics["finalState"] = run.get("finalState")
        metrics["firstTokenMs"] = run.get("firstTokenMs")
        wall_ms = run.get("wallMs")
        if isinstance(wall_ms, (int, float)):
            metrics["wallMs"] = int(wall_ms)
            metrics["totalSec"] = round(float(wall_ms) / 1000.0, 3)

        turns = run.get("turns") or []
        actions = run.get("actions") or []
        errors = run.get("errors") or []
        metrics["turnsCount"] = len(turns)
        metrics["actionsCount"] = len(actions)
        metrics["errorsCount"] = len(errors)

        llm_ms = sum(int(t.get("durationMs") or 0) for t in turns if isinstance(t, dict))
        act_ms = sum(int(a.get("durationMs") or 0) for a in actions if isinstance(a, dict))
        metrics["llmTotalMs"] = llm_ms
        metrics["actionTotalMs"] = act_ms
        if metrics["wallMs"] is not None:
            metrics["otherMs"] = max(0, metrics["wallMs"] - llm_ms - act_ms)

        if run.get("startFailure"):
            reasons.append(f"任务启动失败 startFailure={run.get('startFailure')}")

    # 完结性检查
    final_state = metrics["finalState"]
    log_info = metrics.get("logcat") or {}
    log_ending = (log_info.get("endEnding") or "").lower()

    if final_state is not None:
        if require_done and final_state != "Done":
            reasons.append(f"诊断状态未完成: finalState={final_state} (期望 Done)")
        elif not require_done and final_state not in ("Done", "Stopped"):
            reasons.append(f"诊断状态异常: finalState={final_state} (期望 Done 或受控 Stopped)")
    elif not log_info.get("hasMikaEnd"):
        return {
            "checker": "chk_diag",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": ["既无诊断 finalState 也无 logcat mika-end 结束行"],
            "warnings": warnings,
        }

    if metrics["errorsCount"] > 0:
        if allow_recovered_errors:
            warnings.append(f"诊断记录包含已恢复错误 (errorsCount={metrics['errorsCount']})，已通过 --allow-recovered-errors 放行")
        else:
            reasons.append(f"诊断记录包含错误 (finalState={final_state}, errorsCount={metrics['errorsCount']})")

    if log_ending in ("failed",):
        reasons.append(f"logcat 记录任务失败: ending={log_ending}, rule={log_info.get('endRule')}")
    if log_info.get("endLine") and any(k in log_info["endLine"] for k in ("model-failed", "plan-failed")):
        reasons.append(f"logcat 命中模型/规划失败: {log_info['endLine'][:160]}")

    # 耗时阈值检查 (< 405s)
    eff_sec = metrics["totalSec"] if metrics["totalSec"] is not None else log_info.get("logDurationSec")
    if eff_sec is None:
        warnings.append("未能计算有效总耗时（wallMs 与 logcat mika-start~end 均缺失）")
    elif eff_sec >= max_total_sec:
        reasons.append(f"任务总耗时 {eff_sec}s >= {max_total_sec}s 阈值（未消除超时卡死）")

    if log_lines and not log_info.get("hasMikaStart"):
        warnings.append("logcat 未包含显式 mika-start 标记")
    if require_done and log_lines and not log_info.get("hasMikaEnd"):
        reasons.append("logcat 非空但缺失 mika-end 标记（任务未在窗口内完结，或 latest-diagnostic.json 属旧轮残留）")
    elif log_info.get("hasMikaStart") and not log_info.get("hasMikaEnd"):
        warnings.append("logcat 存在 mika-start 但缺失 mika-end 标记（allow-stopped 模式告警）")

    if reasons:
        return {
            "checker": "chk_diag",
            "status": "FAIL",
            "exitCode": 1,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    summary_msg = (
        f"任务完结({final_state or log_ending or 'ok'}): "
        f"total={eff_sec}s (<{max_total_sec}s), "
        f"llm={metrics['llmTotalMs']}ms, action={metrics['actionTotalMs']}ms, "
        f"turns={metrics['turnsCount']}, actions={metrics['actionsCount']}"
    )
    return {
        "checker": "chk_diag",
        "status": "PASS",
        "exitCode": 0,
        "metrics": metrics,
        "reasons": [summary_msg],
        "warnings": warnings,
    }


def main(argv: List[str] = None) -> int:
    parser = argparse.ArgumentParser(description="检查 latest-diagnostic.json 与 logcat 任务耗时拆解")
    parser.add_argument("run_dir", help="单场景产物目录路径")
    parser.add_argument("--max-total-sec", type=float, default=405.0, help="任务总耗时上限秒（默认 405.0）")
    parser.add_argument("--allow-stopped", action="store_true", help="允许 finalState == Stopped（如 S4 受控停止）")
    parser.add_argument("--allow-missing-diag", action="store_true", help="无诊断 JSON 时允许回退至 logcat 校验")
    parser.add_argument("--allow-recovered-errors", action="store_true", help="允许 finalState == Done 且 errorsCount > 0 的已恢复错误")
    parser.add_argument("--json", action="store_true", help="以 JSON 格式输出结果")
    args = parser.parse_args(argv)

    result = check(
        run_dir=args.run_dir,
        max_total_sec=args.max_total_sec,
        require_done=not args.allow_stopped,
        require_diag=not args.allow_missing_diag,
        allow_recovered_errors=args.allow_recovered_errors,
    )
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(f"[chk_diag] {result['status']}: {'; '.join(result['reasons'])}")
        for w in result.get("warnings", []):
            print(f"  WARN: {w}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
