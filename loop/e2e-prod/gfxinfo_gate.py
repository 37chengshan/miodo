#!/usr/bin/env python3
"""120Hz rendering & jank gate parser for Android `dumpsys gfxinfo` output.

Exit codes (aligned with loop/f7/run-summary.py):
  0 = PASS
  2 = FAIL (jank / p95 / p99 exceeds threshold)
  4 = UNVERIFIED (missing file, unparseable, or totalFrames < min_frames)
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any


def _parse_gfxinfo_block(text: str) -> dict[str, Any]:
    metrics: dict[str, Any] = {
        "totalFrames": None,
        "jankyFrames": None,
        "jankPct": None,
        "p50Ms": None,
        "p90Ms": None,
        "p95Ms": None,
        "p99Ms": None,
        "gpuP50Ms": None,
        "gpuP90Ms": None,
        "gpuP95Ms": None,
        "gpuP99Ms": None,
        "missedVsync": None,
        "highInputLatency": None,
        "slowUiThread": None,
        "slowBitmapUploads": None,
        "slowIssueDrawCommands": None,
        "frameDeadlineMissed": None,
        "histogram": {},
        "gt8msCount": 0,
        "gt8msPct": None,
        "gt16msCount": 0,
        "gt16msPct": None,
    }

    m = re.search(r"Total frames rendered:\s*(\d+)", text)
    if m:
        metrics["totalFrames"] = int(m.group(1))

    m = re.search(r"Janky frames:\s*(\d+)\s*\(\s*([0-9.]+)\s*%\)", text)
    if m:
        metrics["jankyFrames"] = int(m.group(1))
        metrics["jankPct"] = float(m.group(2))

    for pct, key in [("50th", "p50Ms"), ("90th", "p90Ms"), ("95th", "p95Ms"), ("99th", "p99Ms")]:
        pm = re.search(rf"(?<!gpu ){pct} percentile:\s*([0-9.]+)\s*ms", text)
        if pm:
            metrics[key] = float(pm.group(1))

    for pct, key in [("50th", "gpuP50Ms"), ("90th", "gpuP90Ms"), ("95th", "gpuP95Ms"), ("99th", "gpuP99Ms")]:
        pm = re.search(rf"{pct} gpu percentile:\s*([0-9.]+)\s*ms", text)
        if pm:
            metrics[key] = float(pm.group(1))

    counter_patterns = [
        ("missedVsync", r"Number Missed Vsync:\s*(\d+)"),
        ("highInputLatency", r"Number High input latency:\s*(\d+)"),
        ("slowUiThread", r"Number Slow UI thread:\s*(\d+)"),
        ("slowBitmapUploads", r"Number Slow bitmap uploads:\s*(\d+)"),
        ("slowIssueDrawCommands", r"Number Slow issue draw commands:\s*(\d+)"),
        ("frameDeadlineMissed", r"Number Frame deadline missed:\s*(\d+)"),
    ]
    for key, pat in counter_patterns:
        cm = re.search(pat, text)
        if cm:
            metrics[key] = int(cm.group(1))

    hm = re.search(r"(?m)^HISTOGRAM:\s*(.+)$", text)
    if hm:
        hist_total = 0
        gt8 = 0
        gt16 = 0
        buckets: dict[int, int] = {}
        for bm in re.finditer(r"(\d+)ms=(\d+)", hm.group(1)):
            ms_val = int(bm.group(1))
            cnt = int(bm.group(2))
            if cnt > 0:
                buckets[ms_val] = cnt
            hist_total += cnt
            if ms_val > 8:
                gt8 += cnt
            if ms_val > 16:
                gt16 += cnt
        metrics["histogram"] = {f"{k}ms": v for k, v in sorted(buckets.items())}
        metrics["gt8msCount"] = gt8
        metrics["gt16msCount"] = gt16
        if hist_total > 0:
            metrics["gt8msPct"] = round(gt8 * 100.0 / hist_total, 2)
            metrics["gt16msPct"] = round(gt16 * 100.0 / hist_total, 2)

    return metrics


def parse_gfxinfo(text: str) -> dict[str, Any]:
    """Parse dumpsys gfxinfo output, selecting the main window block with maximum Total frames rendered."""
    raw_blocks = re.split(r"(?=^\*\* Graphics info for pid |\bTotal frames rendered:)", text, flags=re.MULTILINE)
    blocks = [b for b in raw_blocks if "Total frames rendered:" in b]
    if not blocks:
        return _parse_gfxinfo_block(text)
    parsed = [_parse_gfxinfo_block(b) for b in blocks]
    best = max(parsed, key=lambda m: (m.get("totalFrames") or -1))
    best["windowBlockCount"] = len(parsed)
    return best


def evaluate_gfxinfo(
    gfx_path: Path,
    min_frames: int = 100,
    max_jank_pct: float = 0.5,
    max_p95_ms: float = 12.0,
    max_p99_ms: float = 16.0,
) -> dict[str, Any]:
    thresholds = {
        "minFrames": min_frames,
        "maxJankPct": max_jank_pct,
        "maxP95Ms": max_p95_ms,
        "maxP99Ms": max_p99_ms,
    }
    if not gfx_path.is_file():
        return {
            "schema": "miodo.e2e-prod.gfxinfo/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "metrics": {},
            "thresholds": thresholds,
            "violations": [f"gfxinfo file not found: {gfx_path}"],
        }

    text = gfx_path.read_text(encoding="utf-8", errors="ignore")
    metrics = parse_gfxinfo(text)
    total = metrics.get("totalFrames")
    if total is None:
        return {
            "schema": "miodo.e2e-prod.gfxinfo/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "metrics": metrics,
            "thresholds": thresholds,
            "violations": ["Total frames rendered not found in gfxinfo output"],
        }

    if total < min_frames:
        return {
            "schema": "miodo.e2e-prod.gfxinfo/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "metrics": metrics,
            "thresholds": thresholds,
            "violations": [f"totalFrames {total} < minFrames {min_frames}"],
        }

    violations: list[str] = []
    jank_pct = metrics.get("jankPct")
    if jank_pct is None:
        violations.append("Janky frames percentage missing")
    elif jank_pct > max_jank_pct:
        violations.append(f"jankPct {jank_pct}% > maxJankPct {max_jank_pct}%")

    p95 = metrics.get("p95Ms")
    if p95 is None:
        violations.append("95th percentile missing")
    elif p95 > max_p95_ms:
        violations.append(f"p95Ms {p95}ms > maxP95Ms {max_p95_ms}ms")

    p99 = metrics.get("p99Ms")
    if p99 is not None and p99 > max_p99_ms:
        violations.append(f"p99Ms {p99}ms > maxP99Ms {max_p99_ms}ms")

    verdict = "PASS" if not violations else "FAIL"
    exit_code = 0 if verdict == "PASS" else 2
    return {
        "schema": "miodo.e2e-prod.gfxinfo/1",
        "verdict": verdict,
        "exitCode": exit_code,
        "metrics": metrics,
        "thresholds": thresholds,
        "violations": violations,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="120Hz gfxinfo threshold gate")
    parser.add_argument("--gfxinfo", required=True, help="Path to dumpsys gfxinfo output file")
    parser.add_argument("--min-frames", type=int, default=100, help="Minimum frames required (else UNVERIFIED)")
    parser.add_argument("--max-jank-pct", type=float, default=0.5, help="Max allowed janky frame percentage")
    parser.add_argument("--max-p95-ms", type=float, default=12.0, help="Max allowed 95th percentile frame time (ms)")
    parser.add_argument("--max-p99-ms", type=float, default=16.0, help="Max allowed 99th percentile frame time (ms)")
    parser.add_argument("--out", default=None, help="Optional JSON verdict output path")
    args = parser.parse_args(argv)

    result = evaluate_gfxinfo(
        gfx_path=Path(args.gfxinfo),
        min_frames=args.min_frames,
        max_jank_pct=args.max_jank_pct,
        max_p95_ms=args.max_p95_ms,
        max_p99_ms=args.max_p99_ms,
    )

    if args.out:
        out_p = Path(args.out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    m = result["metrics"]
    print(
        f"gfxinfo_gate: {result['verdict']} frames={m.get('totalFrames')} "
        f"jank={m.get('jankPct')}% p95={m.get('p95Ms')}ms p99={m.get('p99Ms')}ms"
    )
    for v in result["violations"]:
        print(f"  - {v}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
