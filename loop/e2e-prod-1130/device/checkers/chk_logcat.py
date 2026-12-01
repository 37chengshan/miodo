#!/usr/bin/env python3
"""全量 Logcat 崩溃、ANR 与敏感信息泄露检查器 (chk_logcat.py)。

同时扫描 `<run_dir>/logcat-raw.txt` 与 `<run_dir>/logcat-filtered.txt`
（彻底规避纯 UI 场景 `logcat-filtered.txt` 为 0 字节导致的盲区），对以下问题零容忍：
- `FATAL EXCEPTION`
- `ANR in`
- `SIGSEGV`（含 `Fatal signal 11`）与 `SIGABRT`（含 `Fatal signal 6`）
- `Process.*died`
- 可选 `--pairing-code` 传入的 6 位测试配对码明文泄露
- 未脱敏的密钥/Token 关键字（`sk-...`、`ghp_...`、`Authorization: Bearer <token>`、`api_key=...` 等）
- 可选 `--forbid-svc-destroy`：`M0cService` 异常 `svc-destroy`

退出码：0=PASS, 1=FAIL, 2=UNVERIFIED（两个日志文件均缺失）。
"""

import argparse
import json
import os
import re
import sys
from typing import Any, Dict, List, Optional, Pattern, Tuple


ZERO_TOLERANCE_RULES: List[Tuple[str, Pattern[str]]] = [
    ("fatal_exception", re.compile(r"FATAL EXCEPTION")),
    ("anr", re.compile(r"\bANR in\b")),
    ("sigsegv", re.compile(r"(?:SIGSEGV|Fatal signal 11\b)")),
    ("sigabrt", re.compile(r"(?:SIGABRT|Fatal signal 6\b)")),
    ("process_died", re.compile(r"Process\b.*\bdied\b")),
]

SECRET_LEAK_RULES: List[Tuple[str, Pattern[str]]] = [
    ("api_token", re.compile(r"\b(?:sk|ghp|github_pat|xoxb|xoxp)[-_][A-Za-z0-9_-]{8,}")),
    ("bearer_token", re.compile(r"(?i)Authorization\s*[:=]\s*Bearer\s+(?!\[redacted\]|<redacted>|\*{3,}|null\b|none\b)[A-Za-z0-9._~+/=-]{4,}")),
    ("credential_kv", re.compile(r"(?i)(?:api[-_]?key|access[-_]?token|secret|password)\s*[:=]\s*['\"]?(?!\[redacted\]|<redacted>|null|none|true|false|\*{3,})[A-Za-z0-9._~+/=-]{10,}")),
    ("pairing_code_kw", re.compile(r"(?i)(?:pairing[-_]?code|pair[-_]?code|配对码)\s*[:=：]?\s*['\"]?(?<!\d)\d{6}(?!\d)['\"]?")),
]


def _redact_excerpt(line: str, pairing_codes: List[str]) -> str:
    # 先对整行执行全部密钥与配对码脱敏替换，最后再截断 [:200]，避免截断边界残余明文前缀
    masked = line
    for _, pat in SECRET_LEAK_RULES:
        masked = pat.sub("[REDACTED_SECRET]", masked)
    for code in pairing_codes:
        if code:
            masked = re.sub(rf"(?<!\d){re.escape(code)}(?!\d)", "[REDACTED_CODE]", masked)
    return masked[:200]


def _scan_file(
    path: str,
    label: str,
    pairing_codes: List[str],
    forbid_svc_destroy: bool,
) -> Tuple[int, List[Dict[str, Any]]]:
    findings: List[Dict[str, Any]] = []
    line_count = 0
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        for lineno, raw in enumerate(f, start=1):
            line_count += 1
            line = raw.rstrip("\r\n")
            for rule_id, pat in ZERO_TOLERANCE_RULES:
                if pat.search(line):
                    findings.append({
                        "file": label,
                        "line": lineno,
                        "rule": rule_id,
                        "excerpt": _redact_excerpt(line, pairing_codes),
                    })
            for rule_id, pat in SECRET_LEAK_RULES:
                if pat.search(line):
                    findings.append({
                        "file": label,
                        "line": lineno,
                        "rule": rule_id,
                        "excerpt": "[REDACTED_SECRET_MATCH] " + _redact_excerpt(line, pairing_codes)[:80],
                    })
            for code in pairing_codes:
                if code and re.search(rf"(?<!\d){re.escape(code)}(?!\d)", line):
                    findings.append({
                        "file": label,
                        "line": lineno,
                        "rule": "pairing_code_leak",
                        "excerpt": "[REDACTED_PAIRING_CODE] " + _redact_excerpt(line, pairing_codes)[:80],
                    })
            if forbid_svc_destroy and "svc-destroy" in line:
                findings.append({
                    "file": label,
                    "line": lineno,
                    "rule": "svc_destroy",
                    "excerpt": _redact_excerpt(line, pairing_codes),
                })
    return line_count, findings


def check(
    run_dir: str,
    pairing_codes: Optional[List[str]] = None,
    forbid_svc_destroy: bool = False,
) -> Dict[str, Any]:
    codes = [c.strip() for c in (pairing_codes or []) if c.strip()]
    warnings: List[str] = []
    metrics: Dict[str, Any] = {
        "rawPresent": False,
        "rawBytes": 0,
        "rawLines": 0,
        "filteredPresent": False,
        "filteredBytes": 0,
        "filteredLines": 0,
        "findingsCount": 0,
        "findings": [],
    }

    if not os.path.isdir(run_dir):
        return {
            "checker": "chk_logcat",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": [f"运行目录不存在: {run_dir}"],
            "warnings": warnings,
        }

    raw_path = os.path.join(run_dir, "logcat-raw.txt")
    flt_path = os.path.join(run_dir, "logcat-filtered.txt")

    has_raw = os.path.isfile(raw_path)
    has_flt = os.path.isfile(flt_path)
    if not has_raw and not has_flt:
        return {
            "checker": "chk_logcat",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": ["logcat-raw.txt 与 logcat-filtered.txt 均缺失"],
            "warnings": warnings,
        }

    all_findings: List[Dict[str, Any]] = []
    if has_raw:
        metrics["rawPresent"] = True
        metrics["rawBytes"] = os.path.getsize(raw_path)
        n_lines, f_raw = _scan_file(raw_path, "logcat-raw.txt", codes, forbid_svc_destroy)
        metrics["rawLines"] = n_lines
        all_findings.extend(f_raw)
        if metrics["rawBytes"] == 0:
            warnings.append("logcat-raw.txt 为 0 字节")
    else:
        warnings.append("缺少 logcat-raw.txt，仅扫描了 logcat-filtered.txt")

    if has_flt:
        metrics["filteredPresent"] = True
        metrics["filteredBytes"] = os.path.getsize(flt_path)
        n_lines, f_flt = _scan_file(flt_path, "logcat-filtered.txt", codes, forbid_svc_destroy)
        metrics["filteredLines"] = n_lines
        all_findings.extend(f_flt)
        if metrics["filteredBytes"] == 0:
            warnings.append("logcat-filtered.txt 为 0 字节（纯 UI 场景正常现象，已由 logcat-raw.txt 兜底扫描）")

    if metrics["rawBytes"] == 0 and metrics["filteredBytes"] == 0:
        return {
            "checker": "chk_logcat",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": ["logcat-raw.txt 与 logcat-filtered.txt 均为空文件"],
            "warnings": warnings,
        }

    metrics["findingsCount"] = len(all_findings)
    metrics["findings"] = all_findings[:50]

    if all_findings:
        rule_counts: Dict[str, int] = {}
        for item in all_findings:
            rule_counts[item["rule"]] = rule_counts.get(item["rule"], 0) + 1
        summary = ", ".join(f"{k}={v}" for k, v in sorted(rule_counts.items()))
        return {
            "checker": "chk_logcat",
            "status": "FAIL",
            "exitCode": 1,
            "metrics": metrics,
            "reasons": [f"logcat 零容忍扫描命中异常 ({summary})，首条: {all_findings[0]['file']}:{all_findings[0]['line']} {all_findings[0]['excerpt']}"],
            "warnings": warnings,
        }

    return {
        "checker": "chk_logcat",
        "status": "PASS",
        "exitCode": 0,
        "metrics": metrics,
        "reasons": [
            f"logcat 零容忍扫描通过 (rawLines={metrics['rawLines']}, filteredLines={metrics['filteredLines']})"
        ],
        "warnings": warnings,
    }


def main(argv: List[str] = None) -> int:
    parser = argparse.ArgumentParser(description="全量扫描 logcat-raw.txt 与 logcat-filtered.txt 零容忍异常")
    parser.add_argument("run_dir", help="单场景产物目录路径")
    parser.add_argument("--pairing-code", action="append", default=[], help="待检测防泄露的 6 位测试配对码（可多次传入）")
    parser.add_argument("--forbid-svc-destroy", action="store_true", help="将 M0cService svc-destroy 视为失败")
    parser.add_argument("--json", action="store_true", help="以 JSON 格式输出结果")
    args = parser.parse_args(argv)

    result = check(
        run_dir=args.run_dir,
        pairing_codes=args.pairing_code,
        forbid_svc_destroy=args.forbid_svc_destroy,
    )
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(f"[chk_logcat] {result['status']}: {'; '.join(result['reasons'])}")
        for w in result.get("warnings", []):
            print(f"  WARN: {w}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
