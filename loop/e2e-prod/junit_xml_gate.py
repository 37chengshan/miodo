#!/usr/bin/env python3
"""JUnit XML aggregator and required-test-pattern gate across all Gradle modules."""
from __future__ import annotations

import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any


def _extract_module(xml_path: Path, repo: Path) -> str:
    try:
        rel = xml_path.relative_to(repo).parts
        if rel:
            return rel[0]
    except ValueError:
        pass
    return "unknown"


def parse_junit_results(
    repo: Path,
    require_patterns: list[str] | None = None,
) -> dict[str, Any]:
    xml_files = sorted(repo.glob("*/build/test-results/**/TEST-*.xml"))
    modules: dict[str, dict[str, Any]] = {}
    all_test_ids: list[str] = []
    parse_errors: list[str] = []

    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "time": 0.0, "xmlFiles": len(xml_files)}

    for xp in xml_files:
        mod = _extract_module(xp, repo)
        m_entry = modules.setdefault(
            mod,
            {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "time": 0.0, "suites": 0, "failedCases": []},
        )
        try:
            tree = ET.parse(xp)
            root = tree.getroot()
        except ET.ParseError as exc:
            parse_errors.append(f"{xp}: {exc}")
            continue

        suites = [root] if root.tag == "testsuite" else list(root.findall("testsuite"))
        for suite in suites:
            sname = suite.attrib.get("name", "")
            if sname:
                all_test_ids.append(sname)
            tests = int(suite.attrib.get("tests", 0))
            failures = int(suite.attrib.get("failures", 0))
            errors = int(suite.attrib.get("errors", 0))
            skipped = int(suite.attrib.get("skipped", 0))
            elapsed = float(suite.attrib.get("time", 0.0) or 0.0)

            m_entry["suites"] += 1
            m_entry["tests"] += tests
            m_entry["failures"] += failures
            m_entry["errors"] += errors
            m_entry["skipped"] += skipped
            m_entry["time"] = round(m_entry["time"] + elapsed, 4)

            totals["tests"] += tests
            totals["failures"] += failures
            totals["errors"] += errors
            totals["skipped"] += skipped
            totals["time"] = round(totals["time"] + elapsed, 4)

            for tc in suite.findall("testcase"):
                cname = tc.attrib.get("classname", "")
                tname = tc.attrib.get("name", "")
                full_id = f"{cname}.{tname}" if cname else tname
                if full_id:
                    all_test_ids.append(full_id)
                if tc.find("failure") is not None or tc.find("error") is not None:
                    m_entry["failedCases"].append(full_id)

    missing_patterns: list[str] = []
    for pat in require_patterns or []:
        p_clean = pat.strip()
        if not p_clean:
            continue
        if not any(p_clean in tid for tid in all_test_ids):
            missing_patterns.append(p_clean)

    violations: list[str] = []
    if not xml_files:
        violations.append("no JUnit XML files found under */build/test-results/**/TEST-*.xml")
    if totals["tests"] <= 0:
        violations.append("total test count is 0")
    if totals["failures"] > 0:
        violations.append(f"total failures = {totals['failures']}")
    if totals["errors"] > 0:
        violations.append(f"total errors = {totals['errors']}")
    if parse_errors:
        violations.append(f"XML parse errors: {parse_errors}")
    if missing_patterns:
        violations.append(f"missing required test patterns: {missing_patterns}")

    return {
        "schema": "miodo.e2e-prod.gradle-gate/1",
        "repo": str(repo),
        "pass": len(violations) == 0,
        "totals": totals,
        "modules": modules,
        "missingPatterns": missing_patterns,
        "parseErrors": parse_errors,
        "violations": violations,
    }


def main(argv: list[str] | None = None) -> int:
    default_repo = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Aggregate JUnit XML test results across Miodo modules")
    parser.add_argument("--repo", default=str(default_repo), help="Repository root path")
    parser.add_argument("--require-patterns", default="", help="Comma-separated required test class/case substrings")
    parser.add_argument("--json-out", default=None, help="Output JSON summary path")
    args = parser.parse_args(argv)

    patterns = [p.strip() for p in args.require_patterns.split(",") if p.strip()]
    report = parse_junit_results(Path(args.repo).resolve(), require_patterns=patterns)

    if args.json_out:
        out_p = Path(args.json_out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    t = report["totals"]
    print(
        f"junit_xml_gate: xml={t['xmlFiles']} tests={t['tests']} "
        f"failures={t['failures']} errors={t['errors']} skipped={t['skipped']} time={t['time']}s"
    )
    if not report["pass"]:
        for v in report["violations"]:
            print(f"  FAIL: {v}")
        return 2 if t["xmlFiles"] > 0 else 4
    return 0


if __name__ == "__main__":
    sys.exit(main())
