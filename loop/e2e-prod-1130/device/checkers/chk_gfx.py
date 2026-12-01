#!/usr/bin/env python3
"""120Hz 帧率与掉帧门禁检查器 (chk_gfx.py)。

解析 `<run_dir>/gfxinfo.txt`（优先）或 `<run_dir>/report.json` 中的 `gfx` 指标：
- `Total frames rendered >= 100`（可通过 `--min-frames` 调整）
- `Janky frames < 0.5%`（可通过 `--max-jank-pct` 调整，严格小于）
- `95th percentile (p95) <= 12ms`（可通过 `--max-p95-ms` 调整）

退出码：0=PASS, 1=FAIL, 2=UNVERIFIED（缺少 gfxinfo.txt 与 report.json 指标）。
"""

import argparse
import json
import os
import re
import sys
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_PKG = "dev.pocketagent.appui.proto"
GFX_BLOCK_HEADER_RE = re.compile(
    r"^\*\*\s*Graphics info for pid\s+\d+\s+\[([^\]]+)\]\s*\*\*.*$",
    re.M,
)


def _select_package_block(text: str, package: str) -> Tuple[Optional[str], bool]:
    """按进程区块头切分 gfxinfo.txt，优先选取目标包的最后一个有效帧区块。"""
    headers = list(GFX_BLOCK_HEADER_RE.finditer(text))
    if not headers:
        return text, True

    matched_blocks: List[str] = []
    for idx, hdr in enumerate(headers):
        start = hdr.start()
        end = headers[idx + 1].start() if idx + 1 < len(headers) else len(text)
        if hdr.group(1).strip() == package:
            matched_blocks.append(text[start:end])

    if not matched_blocks:
        return None, False

    non_zero_blocks: List[str] = []
    for blk in matched_blocks:
        parsed_blk = _parse_gfxinfo_text(blk)
        if parsed_blk["totalFrames"] is not None and parsed_blk["totalFrames"] > 0:
            non_zero_blocks.append(blk)

    if non_zero_blocks:
        return non_zero_blocks[-1], True
    return matched_blocks[-1], True


def _parse_ms(val: Any) -> Optional[float]:
    if val is None:
        return None
    if isinstance(val, (int, float)):
        return float(val)
    m = re.search(r"(\d+(?:\.\d+)?)\s*ms", str(val), re.I)
    if m:
        return float(m.group(1))
    m2 = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*", str(val))
    return float(m2.group(1)) if m2 else None


def _parse_gfxinfo_text(text: str, package: Optional[str] = None) -> Dict[str, Any]:
    out: Dict[str, Any] = {
        "totalFrames": None,
        "jankyCount": None,
        "jankyPct": None,
        "p90Ms": None,
        "p95Ms": None,
        "p99Ms": None,
    }
    if package is not None:
        selected, found = _select_package_block(text, package)
        if not found or selected is None:
            return out
        text = selected
    m_total = re.search(r"^\s*Total frames rendered:\s*(\d+)", text, re.M)
    if m_total:
        out["totalFrames"] = int(m_total.group(1))

    # 严格匹配非 legacy 的 Janky frames 行
    m_jank = re.search(r"^\s*Janky frames:\s*(\d+)\s*\(([\d.]+)%\)", text, re.M)
    if m_jank:
        out["jankyCount"] = int(m_jank.group(1))
        out["jankyPct"] = float(m_jank.group(2))

    for pct, key in [("90th", "p90Ms"), ("95th", "p95Ms"), ("99th", "p99Ms")]:
        pm = re.search(rf"^\s*{pct} percentile:\s*(\d+(?:\.\d+)?)\s*ms", text, re.M)
        if pm:
            out[key] = float(pm.group(1))
    return out


def _parse_report_gfx(report_path: str) -> Dict[str, Any]:
    out: Dict[str, Any] = {
        "totalFrames": None,
        "jankyCount": None,
        "jankyPct": None,
        "p90Ms": None,
        "p95Ms": None,
        "p99Ms": None,
    }
    with open(report_path, "r", encoding="utf-8", errors="ignore") as f:
        doc = json.load(f)
    gfx = doc.get("gfx") or {}
    if isinstance(gfx.get("totalFrames"), int):
        out["totalFrames"] = gfx["totalFrames"]
    jf = gfx.get("jankyFrames")
    if isinstance(jf, str):
        m = re.search(r"(\d+)\s*\(([\d.]+)%\)", jf)
        if m:
            out["jankyCount"] = int(m.group(1))
            out["jankyPct"] = float(m.group(2))
    out["p90Ms"] = _parse_ms(gfx.get("p90"))
    out["p95Ms"] = _parse_ms(gfx.get("p95"))
    out["p99Ms"] = _parse_ms(gfx.get("p99"))
    return out


def check(
    run_dir: str,
    min_frames: int = 100,
    max_jank_pct: float = 0.5,
    max_p95_ms: float = 12.0,
    package: str = DEFAULT_PKG,
) -> Dict[str, Any]:
    reasons: List[str] = []
    warnings: List[str] = []
    metrics: Dict[str, Any] = {
        "source": None,
        "package": package,
        "totalFrames": None,
        "jankyCount": None,
        "jankyPct": None,
        "p90Ms": None,
        "p95Ms": None,
        "p99Ms": None,
        "thresholds": {
            "minTotalFrames": min_frames,
            "maxJankPct": max_jank_pct,
            "maxP95Ms": max_p95_ms,
        },
    }

    if not os.path.isdir(run_dir):
        return {
            "checker": "chk_gfx",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": [f"运行目录不存在: {run_dir}"],
            "warnings": warnings,
        }

    gfx_path = os.path.join(run_dir, "gfxinfo.txt")
    report_path = os.path.join(run_dir, "report.json")

    parsed = None
    if os.path.isfile(gfx_path) and os.path.getsize(gfx_path) > 0:
        with open(gfx_path, "r", encoding="utf-8", errors="ignore") as f:
            gfx_text = f.read()
        selected_block, found_target = _select_package_block(gfx_text, package)
        if not found_target or selected_block is None:
            return {
                "checker": "chk_gfx",
                "status": "UNVERIFIED",
                "exitCode": 2,
                "metrics": metrics,
                "reasons": [f"gfxinfo.txt 包含进程区块但未找到目标包名 [{package}]"],
                "warnings": warnings,
            }
        parsed = _parse_gfxinfo_text(selected_block)
        if parsed["totalFrames"] is not None:
            metrics["source"] = "gfxinfo.txt"

    if (parsed is None or parsed["totalFrames"] is None) and os.path.isfile(report_path):
        try:
            rep_parsed = _parse_report_gfx(report_path)
            if rep_parsed["totalFrames"] is not None:
                parsed = rep_parsed
                metrics["source"] = "report.json"
        except Exception as exc:
            warnings.append(f"解析 report.json gfx 字段失败: {exc}")

    if parsed is None or parsed["totalFrames"] is None:
        return {
            "checker": "chk_gfx",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": ["未找到有效的 gfxinfo.txt 或 report.json.gfx 帧率数据"],
            "warnings": warnings,
        }

    for k in ("totalFrames", "jankyCount", "jankyPct", "p90Ms", "p95Ms", "p99Ms"):
        metrics[k] = parsed[k]

    if metrics["jankyPct"] is None or metrics["p95Ms"] is None:
        return {
            "checker": "chk_gfx",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": ["帧率指标不完整（缺少 Janky frames 百分比或 95th percentile）"],
            "warnings": warnings,
        }

    if metrics["totalFrames"] < min_frames:
        reasons.append(f"Total frames rendered={metrics['totalFrames']} < {min_frames}")
    if metrics["jankyPct"] >= max_jank_pct:
        reasons.append(f"Janky frames={metrics['jankyPct']:.2f}% >= {max_jank_pct:.2f}%")
    if metrics["p95Ms"] > max_p95_ms:
        reasons.append(f"p95={metrics['p95Ms']}ms > {max_p95_ms}ms")

    if reasons:
        return {
            "checker": "chk_gfx",
            "status": "FAIL",
            "exitCode": 1,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    return {
        "checker": "chk_gfx",
        "status": "PASS",
        "exitCode": 0,
        "metrics": metrics,
        "reasons": [
            f"120Hz 流畅度达标: frames={metrics['totalFrames']}, "
            f"janky={metrics['jankyPct']:.2f}% (<{max_jank_pct}%), p95={metrics['p95Ms']}ms (<={max_p95_ms}ms)"
        ],
        "warnings": warnings,
    }


def main(argv: List[str] = None) -> int:
    parser = argparse.ArgumentParser(description="检查 gfxinfo.txt / report.json 120Hz 掉帧阈值")
    parser.add_argument("run_dir", help="单场景产物目录路径")
    parser.add_argument("--package", default=DEFAULT_PKG, help=f"目标应用包名（默认 {DEFAULT_PKG}）")
    parser.add_argument("--min-frames", type=int, default=100, help="最低渲染帧数（默认 100）")
    parser.add_argument("--max-jank-pct", type=float, default=0.5, help="最大掉帧率百分比上限，严格小于（默认 0.5）")
    parser.add_argument("--max-p95-ms", type=float, default=12.0, help="p95 帧耗时上限 ms（默认 12.0）")
    parser.add_argument("--json", action="store_true", help="以 JSON 格式输出结果")
    args = parser.parse_args(argv)

    result = check(
        run_dir=args.run_dir,
        min_frames=args.min_frames,
        max_jank_pct=args.max_jank_pct,
        max_p95_ms=args.max_p95_ms,
        package=args.package,
    )
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(f"[chk_gfx] {result['status']}: {'; '.join(result['reasons'])}")
        for w in result.get("warnings", []):
            print(f"  WARN: {w}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
