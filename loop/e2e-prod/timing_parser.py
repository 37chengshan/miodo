#!/usr/bin/env python3
"""Dual-source (logcat + miodo.run-summary/1 diagnostic JSON) timing breakdown & unreported stall detector."""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

LOGCAT_TS_RE = re.compile(
    r"^(?:\[[A-Z]+\]\s+)?(?:(?P<year>\d{4})-)?(?P<month>\d{2})-(?P<day>\d{2})\s+"
    r"(?P<hour>\d{2}):(?P<minute>\d{2}):(?P<second>\d{2})\.(?P<ms>\d{3})\s+(?P<rest>.*)$"
)
LOGCAT_TAG_RE = re.compile(r"^[VDIWEFA]/([^\s(:]+)\s*(?:\(\s*\d+\))?:\s*(.*)$")

KV_MS_RE = re.compile(r"\b(llm_ms|action_ms|obs_ms|planner_ms|ttfb_ms|wall_ms)=(\d+)\b")

APP_TAG_RE = re.compile(
    r"^(?:M0C|EngineSession|M0TARGET|Miodo(?:Awake|SelfCheck|Launch|Link)?|Mika(?:Run|Chat|HostGuard)?|"
    r"OkHttp(?:ChatClient)?|WireClient|LlmPlanner|GateScreenPort|DisplayRun|M0cService)$",
    re.IGNORECASE,
)
KEEPALIVE_RE = re.compile(
    r"(?:^:\s*keep-alive\b|^\s*keep-alive\s*$|:\s*keep-alive\s*$|\bping\b\s*(?:ok|ack)?$|\bheartbeat\b)",
    re.IGNORECASE,
)
RECONNECT_EVENT_PAT = (
    r"(?:\breconnecting\b|\breconnected\b|"
    r"\breconnect(?:ing|ed)?\s*[:=]\s*(?:true|attempt\b|\d+)|"
    r"\breconnect\s+(?:attempt|succeeded|started|ok|failed)\b)"
)

PROGRESS_EVENT_RE = re.compile(
    r"(?:ACTION_SEND|send_tap|debug-send|\bmika-start\b|\bmika-turn\b|\bmika-step\b|"
    r"\bplan-ok\b|\bplan-failed\b|\bmika-launch\b|\bopen_app\b|\bMiodoLaunch\b|\bMiodoSelfCheck\b|"
    r"\bmika-ocr\b|\bmika-owner-(?:takeover|question|confirm|return)\b|\bowner-resumed\b|"
    r"\bmika-end\b|\brun-ended\b|\bengine-ended\b|\bmodel-failed\b|"
    r"\bturn-start\b|\bturn-end\b|\bstep-ok\b|\baction-ok\b|\baction-done\b|\bfirst-token\b|"
    r"\bstream-delta\b|\btool-call\b|\bobs-ok\b|\bsvc-connected\b|\btarget launch\b|"
    r"WaitReason\.ModelSlow|WaitingNetwork|\bsse-stall\b|\bstallTimeout\b|\bstalled\b|"
    + RECONNECT_EVENT_PAT
    + r"|\bevictAll\b)",
    re.IGNORECASE,
)

START_SEND_RE = re.compile(r"(?:ACTION_SEND|send_tap|debug-send)\b")
MIKA_START_RE = re.compile(r"\bmika-start\b")
PLAN_RE = re.compile(r"\b(?:plan-ok|plan-failed)\b")
LAUNCH_RE = re.compile(r"(?:\bmika-launch\b|\bopen_app\b|\bMiodoLaunch\b)")
STALL_WARNING_RE = re.compile(
    r"(?:WaitReason\.ModelSlow|WaitingNetwork|\bsse-stall\b|\bstallTimeout\b|\bstalled\b|\bmodel-failed\b|"
    + RECONNECT_EVENT_PAT
    + r")",
    re.IGNORECASE,
)
RECONNECT_RE = re.compile(
    r"(?:evictAll|\bsse-stall\b|" + RECONNECT_EVENT_PAT + r")",
    re.IGNORECASE,
)
OWNER_START_RE = re.compile(r"\bmika-owner-(?:takeover|question|confirm)\b")
OWNER_END_RE = re.compile(r"(?:\bmika-owner-return\b|\bowner-resumed\b)")
END_RE = re.compile(r"\b(?:mika-end|run-ended|engine-ended)\b")


def _parse_ts_parts(line: str) -> tuple[int | None, int, int, int, int, int, int, str] | None:
    m = LOGCAT_TS_RE.match(line.rstrip("\r\n"))
    if not m:
        return None
    year_opt = int(m.group("year")) if m.group("year") else None
    return (
        year_opt,
        int(m.group("month")),
        int(m.group("day")),
        int(m.group("hour")),
        int(m.group("minute")),
        int(m.group("second")),
        int(m.group("ms")),
        m.group("rest"),
    )


def _split_tag_and_body(rest: str) -> tuple[str, str]:
    tm = LOGCAT_TAG_RE.match(rest)
    if tm:
        return tm.group(1), tm.group(2)
    return "", rest


def _is_app_and_progress(rest: str) -> tuple[bool, bool]:
    tag, body = _split_tag_and_body(rest)
    if KEEPALIVE_RE.search(body.strip()):
        return False, False
    is_app_tag = bool(APP_TAG_RE.match(tag)) if tag else False
    has_progress_kw = bool(PROGRESS_EVENT_RE.search(rest))
    # Accept if tag is a known app/network tag with non-keepalive message,
    # or if no logcat tag prefix was present in a synthetic fixture with explicit progress keyword.
    is_app = is_app_tag or (tag == "" and has_progress_kw)
    is_progress = is_app and has_progress_kw
    return is_app, is_progress


def _overlap_ms(a_start: int, a_end: int, intervals: list[tuple[int, int]]) -> int:
    total = 0
    for b_start, b_end in intervals:
        s = max(a_start, b_start)
        e = min(a_end, b_end)
        if e > s:
            total += e - s
    return total


def analyze_timing(
    logcat_path: Path | None,
    diagnostic_path: Path | None,
    max_silent_ms: int = 25000,
    baseline_ms: int = 405000,
    target_ms: int | None = None,
) -> dict[str, Any]:
    app_events: list[tuple[int, str]] = []
    progress_events: list[tuple[int, str]] = []
    explicit_metrics: dict[str, int] = {}

    if logcat_path is not None and logcat_path.is_file():
        current_year = 2026
        prev_month: int | None = None
        prev_day: int | None = None
        prev_ts: int | None = None
        day_offset_ms = 0
        for raw in logcat_path.read_text(encoding="utf-8", errors="ignore").splitlines():
            parts = _parse_ts_parts(raw)
            if not parts:
                continue
            year_opt, month, day, hour, minute, second, ms, rest = parts
            if year_opt is not None:
                year = year_opt
                current_year = year_opt
            else:
                if prev_month == 12 and month == 1:
                    current_year += 1
                year = current_year
            dt = datetime(year, month, day, hour, minute, second, ms * 1000)
            ts_ms = int(dt.timestamp() * 1000) + day_offset_ms
            if prev_ts is not None and ts_ms + 3600_000 < prev_ts and prev_month == month and prev_day == day:
                day_offset_ms += 86400_000
                ts_ms += 86400_000
            prev_month = month
            prev_day = day
            prev_ts = ts_ms

            is_app, is_progress = _is_app_and_progress(rest)
            if is_app:
                app_events.append((ts_ms, rest))
                for km in KV_MS_RE.finditer(rest):
                    explicit_metrics[km.group(1)] = int(km.group(2))
            if is_progress:
                progress_events.append((ts_ms, rest))

    diag_doc: dict[str, Any] = {}
    if diagnostic_path is not None and diagnostic_path.is_file():
        diag_doc = json.loads(diagnostic_path.read_text(encoding="utf-8"))

    run_obj = diag_doc.get("run") or {}
    turns = run_obj.get("turns") or []
    actions = run_obj.get("actions") or []

    send_ts: int | None = None
    mika_start_ts: int | None = None
    first_plan_ts: int | None = None
    end_ts: int | None = None
    stall_warning_ts: list[int] = []
    stall_reconnect_count = 0
    owner_intervals: list[tuple[int, int]] = []
    open_owner_start: int | None = None
    steps: list[dict[str, Any]] = []

    for ts, msg in app_events:
        if send_ts is None and START_SEND_RE.search(msg):
            send_ts = ts
            steps.append({"atMs": ts, "kind": "send", "detail": msg[:160]})
        if mika_start_ts is None and MIKA_START_RE.search(msg):
            mika_start_ts = ts
            steps.append({"atMs": ts, "kind": "mika_start", "detail": msg[:160]})
        if PLAN_RE.search(msg):
            if first_plan_ts is None:
                first_plan_ts = ts
            steps.append({"atMs": ts, "kind": "plan", "detail": msg[:160]})
        if LAUNCH_RE.search(msg):
            steps.append({"atMs": ts, "kind": "launch", "detail": msg[:160]})
        if STALL_WARNING_RE.search(msg):
            stall_warning_ts.append(ts)
            steps.append({"atMs": ts, "kind": "stall_event", "detail": msg[:160]})
        if RECONNECT_RE.search(msg):
            stall_reconnect_count += 1
        if OWNER_START_RE.search(msg):
            if open_owner_start is None:
                open_owner_start = ts
            steps.append({"atMs": ts, "kind": "owner_wait_start", "detail": msg[:160]})
        if OWNER_END_RE.search(msg):
            if open_owner_start is not None:
                owner_intervals.append((open_owner_start, ts))
                open_owner_start = None
            steps.append({"atMs": ts, "kind": "owner_wait_end", "detail": msg[:160]})
        if END_RE.search(msg):
            end_ts = ts
            steps.append({"atMs": ts, "kind": "end", "detail": msg[:160]})

    fallback_events = progress_events or app_events
    task_start_ts = mika_start_ts or send_ts or (fallback_events[0][0] if fallback_events else None)
    task_end_ts = end_ts or (fallback_events[-1][0] if fallback_events else None)

    if open_owner_start is not None and task_end_ts is not None and task_end_ts >= open_owner_start:
        owner_intervals.append((open_owner_start, task_end_ts))

    owner_wait_ms = sum(max(0, e - s) for s, e in owner_intervals)

    # Calculate silent gaps across valid engine progress_events inside [task_start_ts, task_end_ts]
    # excluding owner wait intervals, and verify EVERY gap > max_silent_ms has a local stall warning.
    max_silent_gap_ms = 0
    max_gap_reported = True
    max_gap_window: list[int] | None = None
    unreported_gaps: list[dict[str, Any]] = []
    deadlock_gaps: list[dict[str, Any]] = []
    if task_start_ts is not None and task_end_ts is not None:
        window_events = [(ts, msg) for ts, msg in progress_events if task_start_ts <= ts <= task_end_ts]
        if not window_events or window_events[0][0] > task_start_ts:
            window_events.insert(0, (task_start_ts, "window_start"))
        if window_events[-1][0] < task_end_ts:
            window_events.append((task_end_ts, "window_end"))
        for idx in range(1, len(window_events)):
            t0 = window_events[idx - 1][0]
            t1 = window_events[idx][0]
            raw_gap = max(0, t1 - t0)
            ov = _overlap_ms(t0, t1, owner_intervals)
            eff_gap = max(0, raw_gap - ov)
            seg_reported = any((t0 - 1000) <= w <= (t1 + 2000) for w in stall_warning_ts)
            if eff_gap > max_silent_ms and not seg_reported:
                unreported_gaps.append({"startMs": t0, "endMs": t1, "effectiveGapMs": eff_gap})
            elif eff_gap > (2 * max_silent_ms):
                deadlock_gaps.append({"startMs": t0, "endMs": t1, "effectiveGapMs": eff_gap})
            if eff_gap > max_silent_gap_ms:
                max_silent_gap_ms = eff_gap
                max_gap_window = [t0, t1]
                max_gap_reported = seg_reported and eff_gap <= (2 * max_silent_ms)

    # Derive wall, firstToken, planner, llm, action durations (prefer structured diagnostic where present)
    log_wall_ms = (task_end_ts - task_start_ts) if (task_start_ts is not None and task_end_ts is not None and task_end_ts >= task_start_ts) else None
    diag_wall_ms = run_obj.get("wallMs")
    total_wall_ms = diag_wall_ms if isinstance(diag_wall_ms, (int, float)) else (explicit_metrics.get("wall_ms") or log_wall_ms or 0)
    total_wall_ms = int(total_wall_ms)
    effective_wall_ms = max(0, total_wall_ms - owner_wait_ms)

    diag_first_token = run_obj.get("firstTokenMs")
    if isinstance(diag_first_token, (int, float)):
        first_token_ms = int(diag_first_token)
    elif "ttfb_ms" in explicit_metrics:
        first_token_ms = explicit_metrics["ttfb_ms"]
    elif mika_start_ts is not None and first_plan_ts is not None and first_plan_ts >= mika_start_ts:
        first_token_ms = first_plan_ts - mika_start_ts
    else:
        first_token_ms = None

    if turns:
        planner_ms = int(sum(t.get("durationMs", 0) or 0 for t in turns if t.get("phase") == "planner"))
        llm_total_ms = int(sum(t.get("durationMs", 0) or 0 for t in turns))
    else:
        planner_ms = explicit_metrics.get("planner_ms", 0)
        llm_total_ms = explicit_metrics.get("llm_ms", 0)

    if actions:
        action_total_ms = int(sum(a.get("durationMs", 0) or 0 for a in actions))
    else:
        action_total_ms = explicit_metrics.get("action_ms", 0)

    warnings: list[str] = []
    failure_code: str | None = None
    status = "PASS"

    if not app_events and not progress_events and not diag_doc:
        status = "FAIL"
        failure_code = "NO_EVIDENCE"
        warnings.append("both application logcat events and diagnostic JSON were missing or empty")
    elif unreported_gaps:
        status = "FAIL"
        failure_code = "STALL_UNREPORTED"
        worst = max(unreported_gaps, key=lambda g: g["effectiveGapMs"])
        warnings.append(
            f"silent gap {worst['effectiveGapMs']}ms ({worst['startMs']}..{worst['endMs']}) "
            f"exceeded threshold {max_silent_ms}ms without stall/ModelSlow warning"
        )
    elif deadlock_gaps:
        status = "FAIL"
        failure_code = "DEADLOCK_AFTER_STALL"
        worst = max(deadlock_gaps, key=lambda g: g["effectiveGapMs"])
        warnings.append(
            f"deadlock after stall warning: gap {worst['effectiveGapMs']}ms ({worst['startMs']}..{worst['endMs']}) "
            f"exceeded 2x threshold ({2 * max_silent_ms}ms) with no subsequent progress or reconnect"
        )
    elif target_ms is not None and effective_wall_ms > target_ms:
        status = "FAIL"
        failure_code = "LATENCY_EXCEEDED"
        warnings.append(f"effectiveWallMs {effective_wall_ms}ms exceeded target {target_ms}ms")

    speedup = round(baseline_ms / total_wall_ms, 2) if total_wall_ms > 0 else None
    delta_vs_baseline = total_wall_ms - baseline_ms

    return {
        "schema": "miodo.e2e-prod.timing/1",
        "status": status,
        "failureCode": failure_code,
        "totalWallMs": total_wall_ms,
        "effectiveWallMs": effective_wall_ms,
        "firstTokenMs": first_token_ms,
        "plannerMs": planner_ms,
        "llmTotalMs": llm_total_ms,
        "actionTotalMs": action_total_ms,
        "obsTotalMs": explicit_metrics.get("obs_ms"),
        "ownerWaitMs": owner_wait_ms,
        "stallReconnectCount": stall_reconnect_count,
        "stallWarningCount": len(stall_warning_ts),
        "appEventCount": len(app_events),
        "progressEventCount": len(progress_events),
        "maxSilentGapMs": max_silent_gap_ms,
        "maxSilentGapReported": max_gap_reported and not unreported_gaps and not deadlock_gaps,
        "maxSilentGapWindow": max_gap_window,
        "unreportedSilentGaps": unreported_gaps,
        "deadlockAfterStallGaps": deadlock_gaps,
        "maxSilentThresholdMs": max_silent_ms,
        "baselineMs": baseline_ms,
        "deltaMsVsBaseline": delta_vs_baseline,
        "speedupVs405s": speedup,
        "finalState": run_obj.get("finalState"),
        "steps": steps,
        "warnings": warnings,
    }


def render_markdown(report: dict[str, Any]) -> str:
    lines = [
        "# Timing Breakdown Report",
        "",
        f"- **Status**: `{report['status']}`" + (f" (`{report['failureCode']}`)" if report["failureCode"] else ""),
        f"- **Total Wall Time**: `{report['totalWallMs']} ms` (effective excl. owner wait: `{report['effectiveWallMs']} ms`)",
        f"- **Baseline (405s)**: `{report['baselineMs']} ms` (delta: `{report['deltaMsVsBaseline']} ms`, speedup: `{report['speedupVs405s']}x`)",
        f"- **First Token**: `{report['firstTokenMs']} ms`",
        f"- **Planner**: `{report['plannerMs']} ms` | **LLM Total**: `{report['llmTotalMs']} ms` | **Action Total**: `{report['actionTotalMs']} ms`",
        f"- **Owner Wait**: `{report['ownerWaitMs']} ms` | **Stall Reconnects**: `{report['stallReconnectCount']}`",
        f"- **Max Silent Gap**: `{report['maxSilentGapMs']} ms` (threshold `{report['maxSilentThresholdMs']} ms`, reported=`{report['maxSilentGapReported']}`)",
        "",
    ]
    if report["warnings"]:
        lines.append("## Warnings")
        for w in report["warnings"]:
            lines.append(f"- {w}")
        lines.append("")
    if report["steps"]:
        lines.append("## Timeline Steps")
        lines.append("| Timestamp (ms) | Kind | Detail |")
        lines.append("|---|---|---|")
        for st in report["steps"][:50]:
            detail = st["detail"].replace("|", "\\|")
            lines.append(f"| {st['atMs']} | `{st['kind']}` | {detail} |")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Analyze logcat & diagnostic summary timing breakdown")
    parser.add_argument("--logcat", default=None, help="Path to logcat-raw.txt or logcat-filtered.txt")
    parser.add_argument("--diagnostic", default=None, help="Path to latest-diagnostic.json (miodo.run-summary/1)")
    parser.add_argument("--max-silent-ms", type=int, default=25000, help="Max unreported silent gap threshold in ms")
    parser.add_argument("--baseline-ms", type=int, default=405000, help="Baseline wall time in ms (405000)")
    parser.add_argument("--target-ms", type=int, default=None, help="Optional target max effective wall time in ms")
    parser.add_argument("--out-dir", default=None, help="Directory to write timing-breakdown.{json,md}")
    parser.add_argument("--json-out", default=None, help="Explicit JSON output path")
    parser.add_argument("--md-out", default=None, help="Explicit Markdown output path")
    args = parser.parse_args(argv)

    log_p = Path(args.logcat) if args.logcat else None
    diag_p = Path(args.diagnostic) if args.diagnostic else None

    report = analyze_timing(
        logcat_path=log_p,
        diagnostic_path=diag_p,
        max_silent_ms=args.max_silent_ms,
        baseline_ms=args.baseline_ms,
        target_ms=args.target_ms,
    )

    json_out = Path(args.json_out) if args.json_out else (Path(args.out_dir) / "timing-breakdown.json" if args.out_dir else None)
    md_out = Path(args.md_out) if args.md_out else (Path(args.out_dir) / "timing-breakdown.md" if args.out_dir else None)

    if json_out:
        json_out.parent.mkdir(parents=True, exist_ok=True)
        json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if md_out:
        md_out.parent.mkdir(parents=True, exist_ok=True)
        md_out.write_text(render_markdown(report), encoding="utf-8")

    print(
        f"timing_parser: {report['status']} wall={report['totalWallMs']}ms "
        f"effective={report['effectiveWallMs']}ms maxSilent={report['maxSilentGapMs']}ms"
    )
    return 0 if report["status"] == "PASS" else 2


if __name__ == "__main__":
    sys.exit(main())
