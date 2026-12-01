#!/usr/bin/env python3
"""Tests for cases/tier1_4_catalog.json completeness, schema compliance, and vivo_cases.json safety."""
from __future__ import annotations

import json
import re
import sys
import unittest
from collections import Counter
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(E2E_DIR))

import vivo_e2e_suite  # noqa: E402

ID_PATTERN = re.compile(r"^(T1-F(0?[1-9]|1[0-7])-[0-9]{2}|T2-F(0?[1-9]|1[0-7])-[0-9]{2}|T3-[0-9]{2}|T4-[0-9]{2})$")
VALID_MILESTONES = {"M1", "M2", "M3", "M4", "M5", "M6", "ALL"}
VALID_MODES = {"jvm-unit", "robolectric-ui", "static-lint", "device-vivo-record"}
REQUIRED_CASE_FIELDS = {"id", "tier", "feature", "milestone", "title", "mode", "preconditions", "steps", "oracle", "tags"}


class CatalogAndSchemasTest(unittest.TestCase):
    def test_tier1_4_catalog_counts_and_schema(self) -> None:
        catalog_path = E2E_DIR / "cases" / "tier1_4_catalog.json"
        self.assertTrue(catalog_path.is_file(), f"Missing {catalog_path}")
        doc = json.loads(catalog_path.read_text(encoding="utf-8"))

        self.assertEqual(doc.get("schema"), "miodo.e2e-prod.catalog/1")
        cases = doc.get("cases") or []
        self.assertGreaterEqual(len(cases), 196)

        by_tier = Counter(c["tier"] for c in cases)
        self.assertGreaterEqual(by_tier[1], 85)
        self.assertGreaterEqual(by_tier[2], 85)
        self.assertGreaterEqual(by_tier[3], 17)
        self.assertGreaterEqual(by_tier[4], 9)

        seen_ids: set[str] = set()
        t1_features: Counter[str] = Counter()
        t2_features: Counter[str] = Counter()

        for c in cases:
            self.assertTrue(REQUIRED_CASE_FIELDS.issubset(c.keys()), f"Missing fields in {c.get('id')}")
            cid = c["id"]
            self.assertNotIn(cid, seen_ids, f"Duplicate case id {cid}")
            seen_ids.add(cid)
            self.assertRegex(cid, ID_PATTERN)
            self.assertIn(c["tier"], {1, 2, 3, 4})
            self.assertIn(c["milestone"], VALID_MILESTONES)
            self.assertIn(c["mode"], VALID_MODES)
            self.assertIsInstance(c["preconditions"], list)
            self.assertGreater(len(c["steps"]), 0)
            self.assertIsInstance(c["oracle"], dict)
            self.assertTrue(c["oracle"].get("source"))
            self.assertTrue(c["oracle"].get("assertion"))
            self.assertIsInstance(c["tags"], list)

            if c["tier"] == 1:
                t1_features[c["feature"]] += 1
            elif c["tier"] == 2:
                t2_features[c["feature"]] += 1

        for i in range(1, 18):
            fkey = f"F{i}"
            self.assertGreaterEqual(t1_features[fkey], 5, f"Tier 1 {fkey} has < 5 cases")
            self.assertGreaterEqual(t2_features[fkey], 5, f"Tier 2 {fkey} has < 5 cases")

        r4_gates = doc.get("r4SecurityGates") or []
        gate_ids = {g["id"] for g in r4_gates}
        for i in range(1, 11):
            self.assertIn(f"R4-SEC-{i:02d}", gate_ids)

    def test_vivo_cases_safety_and_completeness(self) -> None:
        vivo_path = E2E_DIR / "vivo_cases.json"
        self.assertTrue(vivo_path.is_file())
        doc = json.loads(vivo_path.read_text(encoding="utf-8"))

        violations = vivo_e2e_suite.validate_cases_safety(doc)
        self.assertEqual(violations, [], f"Safety violations in vivo_cases.json: {violations}")

        ids = {c["id"] for c in doc.get("cases") or []}
        self.assertIn("T3-05", ids)
        for i in range(1, 11):
            self.assertIn(f"T4-{i:02d}", ids)


if __name__ == "__main__":
    unittest.main()
