#!/usr/bin/env python3
"""The run-summary protocol: one document the runner, the app's export, the checker and the verdict share.

The app exports a sanitized `run` object (no raw conversation by default, no credentials); the runner adds the
`manifest` (source SHA, APK SHA, package/signature, device/ROM/API, UTC time and zone, mode/engine/case/attempt) and
the evidence files it collected. `merge` joins the two; `verdict` is the only place the words PASS/FAIL/BLOCKED/
UNVERIFIED are decided; `validate` refuses a document whose verdict cannot be justified by its own evidence.

Deliberate rules (from BACKEND-PLAN-1129 §5.2 and M0):

- PASS needs the target evidence: a Done state *and* a checker that answered 0. A Done run with no checker is
  UNVERIFIED, never PASS; a checker that answered non-zero is FAIL even on a Done state.
- A start failure is BLOCKED (the runner could not begin), a Failed/Stopped run is FAIL, a missing export is
  UNVERIFIED. Missing evidence fields are reported, not filled in.
- The app's usage says `callsWithoutUsage`; an unknown token count is never folded to zero. The validator refuses a
  usage object that claims calls but reports no missing count when the calls are zero-token.

Usage:
  run-summary.py merge <export.json> <manifest.json> --out <summary.json>
  run-summary.py verdict <summary.json> [--checker-exit N] [--checker-command C] [--out <summary.json>]
  run-summary.py validate <summary.json>
"""
import json
import sys
import os
import time

SCHEMA = "miodo.run-summary/1"
STATES = ("PASS", "FAIL", "BLOCKED", "UNVERIFIED")
FINAL_STATES = ("Done", "Failed", "Stopped", "Running", "unknown")


def load(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def merge(export_doc, manifest_doc):
    """The app's export plus the runner's manifest, with the evidence file pointers the runner collected."""
    app = {"package": None, "versionName": None, "versionCode": None, "device": None,
           "manufacturer": None, "api": None}
    app.update(export_doc.get("app") or {})
    run = dict(export_doc.get("run") or {})
    doc = {
        "schema": SCHEMA,
        "exportedAtUtc": export_doc.get("exportedAtUtc"),
        "app": app,
        "run": run,
        "manifest": dict(manifest_doc),
        "evidenceFiles": {},
        "checker": None,
        "verdict": {"state": "UNVERIFIED", "reason": "no verdict has been computed"},
    }
    # The runner's manifest is the record of *this attempt*; the export cannot invent a case or an attempt.
    if not doc["manifest"].get("engine") and run.get("engine"):
        doc["manifest"]["engine"] = run["engine"]
    # The runner's pull facts (debug traces, journal) override the app's own evidence flags: the manifest is the record
    # of what was actually collected for this attempt, and the export's `export` flag stays the app's truth.
    if isinstance(doc["manifest"].get("evidence"), dict):
        collected = dict(run.get("evidence") or {})
        for key in ("modelTrace", "observeTrace", "journal"):
            if key in doc["manifest"]["evidence"]:
                collected[key] = bool(doc["manifest"]["evidence"][key])
        run["evidence"] = collected
    return doc


def _require(cond, errors, path, message):
    if not cond:
        errors.append(f"{path}: {message}")


def validate(doc):
    """Returns the list of contract violations; an empty list is a valid document."""
    errors = []
    _require(isinstance(doc, dict), errors, "$", "a summary is an object")
    if not isinstance(doc, dict):
        return errors
    _require(doc.get("schema") == SCHEMA, errors, "schema", f"must be {SCHEMA!r}")
    manifest = doc.get("manifest") or {}
    _require(isinstance(manifest, dict), errors, "manifest", "an object")
    for key in ("commit", "apkSha256", "package", "versionName", "device", "api", "utc", "zone",
                "mode", "engine", "case", "attempt", "serial"):
        _require(key in manifest and manifest.get(key) not in (None, ""), errors, f"manifest.{key}",
                 "is required (the runner records it before the run)")
    run = doc.get("run") or {}
    _require(isinstance(run, dict), errors, "run", "an object")
    for key in ("runId", "engine", "finalState", "evidence"):
        _require(key in run and run.get(key) not in (None, ""), errors, f"run.{key}", "is required")
    _require(run.get("finalState") in FINAL_STATES, errors, "run.finalState",
             f"must be one of {FINAL_STATES}")
    evidence = run.get("evidence") or {}
    _require(isinstance(evidence, dict), errors, "run.evidence", "an object")
    _require(evidence.get("export") is True, errors, "run.evidence.export",
             "the app's export is the summary's source; false means the export was not collected")
    usage = run.get("usage")
    if usage is not None:
        _require(isinstance(usage, dict), errors, "run.usage", "an object")
        if isinstance(usage, dict):
            calls = usage.get("calls", 0)
            missing = usage.get("callsWithoutUsage", 0)
            tokens = usage.get("inputTokens", 0) + usage.get("outputTokens", 0)
            if calls and missing is None:
                errors.append("run.usage.callsWithoutUsage: required when calls > 0")
            if calls and tokens == 0 and not missing:
                errors.append("run.usage: calls > 0 but no tokens and no callsWithoutUsage; an unknown count "
                              "cannot be reported as zero")
    verdict = doc.get("verdict") or {}
    state = verdict.get("state")
    _require(state in STATES, errors, "verdict.state", f"must be one of {STATES}")
    checker = doc.get("checker")
    if state == "PASS":
        _require(run.get("finalState") == "Done", errors, "verdict.state",
                 "PASS requires run.finalState == Done")
        _require(checker is not None and checker.get("exit") == 0, errors, "verdict.state",
                 "PASS requires a checker that answered 0 (the target evidence, not the model's word)")
    if state == "FAIL" and checker is not None and checker.get("exit") == 0 and run.get("finalState") == "Done":
        errors.append("verdict.state: FAIL contradicts a Done state and a zero-exit checker")
    return errors


def verdict(doc, checker_exit=None, checker_command=None):
    """The only decision point. The checker's exit code is the target evidence; a Done state alone is not."""
    run = doc.get("run") or {}
    manifest = doc.get("manifest") or {}
    state = (run.get("finalState") or "unknown")
    start_failure = run.get("startFailure") or run.get("start_failure")
    evidence = run.get("evidence") or {}
    if start_failure:
        return {"state": "BLOCKED", "reason": f"start failed before a run: {start_failure}"}
    if evidence.get("export") is not True:
        return {"state": "UNVERIFIED", "reason": "the app's export was not collected; the run's facts are missing"}
    if state == "Done":
        if checker_exit is None:
            return {"state": "UNVERIFIED",
                    "reason": "the run says Done, but no case checker proved the target state"}
        if checker_exit == 0:
            # The checker is the target evidence; the traces are diagnostics. A release run has no app-private
            # traces by design, so their absence is reported, never used to turn a proved run into UNVERIFIED.
            missing = [k for k in ("modelTrace", "observeTrace", "journal") if evidence.get(k) is not True]
            reason = "run ended Done and the checker proved the target state"
            if missing:
                reason += "; diagnostics missing: " + ", ".join(missing)
            return {"state": "PASS", "reason": reason}
        return {"state": "FAIL", "reason": f"the checker answered {checker_exit}"}
    if state in ("Failed", "Stopped"):
        return {"state": "FAIL", "reason": f"run ended {state}: {run.get('endReason') or 'no reason recorded'}"}
    if state == "Running":
        return {"state": "UNVERIFIED", "reason": "the run was still Running when the runner stopped waiting"}
    return {"state": "UNVERIFIED", "reason": f"unrecognised final state {state!r}"}


def main(argv):
    if len(argv) < 2:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    command = argv[1]
    out = None
    rest = []
    checker_exit = None
    checker_command = None
    i = 2
    while i < len(argv):
        if argv[i] == "--out":
            i += 1
            out = argv[i]
        elif argv[i] == "--checker-exit":
            i += 1
            checker_exit = int(argv[i])
        elif argv[i] == "--checker-command":
            i += 1
            checker_command = argv[i]
        else:
            rest.append(argv[i])
        i += 1
    if command == "merge":
        if len(rest) != 2:
            print("merge needs <export.json> <manifest.json>", file=sys.stderr)
            return 2
        doc = merge(load(rest[0]), load(rest[1]))
        errors = validate(doc)
        if errors:
            print("\n".join(errors), file=sys.stderr)
            return 1
        _write(doc, out)
        return 0
    if command == "verdict":
        if len(rest) != 1:
            print("verdict needs <summary.json>", file=sys.stderr)
            return 2
        doc = load(rest[0])
        doc["checker"] = None if checker_exit is None and checker_command is None else {
            "command": checker_command,
            "exit": checker_exit,
            "outputPath": None,
        }
        doc["verdict"] = verdict(doc, checker_exit=checker_exit, checker_command=checker_command)
        errors = validate(doc)
        _write(doc, out)
        if errors:
            print("\n".join(errors), file=sys.stderr)
            return 1
        return 0
    if command == "validate":
        if len(rest) != 1:
            print("validate needs <summary.json>", file=sys.stderr)
            return 2
        errors = validate(load(rest[0]))
        if errors:
            print("\n".join(errors), file=sys.stderr)
            return 1
        return 0
    print(f"unknown command {command!r}", file=sys.stderr)
    return 2


def _write(doc, out):
    text = json.dumps(doc, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    if out:
        with open(out, "w", encoding="utf-8") as f:
            f.write(text)
    else:
        print(text, end="")


if __name__ == "__main__":
    sys.exit(main(sys.argv))
