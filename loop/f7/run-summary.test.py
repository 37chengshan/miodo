#!/usr/bin/env python3
"""The run-summary protocol's own cases, without a phone.

The verdict is the word the release decision reads, so the expensive bug is a silent PASS: a Done run with no
checker, a Failed run marked PASS, a release run with no trace treated as if the trace were missing evidence for
the target. Each of those is a case here, plus the CLI round trip the runner uses.
"""
import importlib.util
import json
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("run_summary", os.path.join(HERE, "run-summary.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

failures = 0
passes = 0


def check(name, expected, actual):
    global failures, passes
    if expected == actual:
        passes += 1
        print("ok   " + name)
    else:
        failures += 1
        print(f"FAIL {name}: expected «{expected}», got «{actual}»")


def export(final_state="Done", export=True, traces=True, start_failure=None, usage=None):
    return {
        "schema": "miodo.run-summary/1",
        "exportedAtUtc": "2026-11-29T14:00:00Z",
        "app": {"package": "dev.pocketagent.appui.proto", "versionName": "0.0.1-t10", "versionCode": 10,
                "device": "V2405A", "manufacturer": "vivo", "api": 17},
        "run": {
            "runId": "m1-abc12345",
            "engine": "mika",
            "startedAtUtc": "2026-11-29T13:58:00Z",
            "endedAtUtc": "2026-11-29T14:00:00Z",
            "wallMs": 120000,
            "firstTokenMs": 2500,
            "finalState": final_state,
            "endReason": None if final_state == "Done" else "app_closed_by_system",
            "startFailure": start_failure,
            "turns": [{"turn": 1, "phase": "planner", "model": "deepseek-v4.1-flash-eco", "firstTokenMs": 2500,
                       "durationMs": 5000, "toolCalls": []}],
            "actions": [],
            "approvals": [],
            "usage": usage if usage is not None else {
                "inputTokens": 1200, "outputTokens": 300, "cachedInputTokens": 0,
                "reasoningTokens": 0, "calls": 3, "callsWithoutUsage": 0},
            "errors": [],
            "evidence": {"modelTrace": traces, "observeTrace": traces, "journal": traces, "export": export,
                         "screenFrames": 0},
        },
    }


def manifest():
    return {
        "commit": "734a885e", "apkSha256": "f1" * 32, "package": "dev.pocketagent.appui.proto",
        "versionName": "0.0.1-t10", "versionCode": 10, "signature": "deadbeef",
        "device": "V2405A", "api": 17, "rom": "V2405A-...", "utc": "2026-11-29T14:05:00Z",
        "zone": "Asia/Shanghai", "mode": "full-vd", "engine": "mika", "case": "msg01", "attempt": 1,
        "serial": "10AF3N0RRS003MT",
    }


def merged(**kw):
    doc = m.merge(export(**kw), manifest())
    return doc


# --- merge and validate ---------------------------------------------------------------------------------------
doc = merged()
check("merge keeps the manifest case and attempt", ("msg01", 1), (doc["manifest"]["case"], doc["manifest"]["attempt"]))
check("merge keeps the app facts", "V2405A", doc["app"]["device"])
errors = m.validate(doc)
check("a merged document with its default UNVERIFIED verdict validates", [], errors)

broken = dict(doc)
broken["manifest"] = {k: v for k, v in doc["manifest"].items() if k != "apkSha256"}
check("a missing APK SHA is a contract violation", True, any("apkSha256" in e for e in m.validate(broken)))

# --- verdict: the four words and the silent-PASS bugs ----------------------------------------------------------
check("Done + checker 0 is PASS", "PASS", m.verdict(merged(), checker_exit=0)["state"])
check("Done + no checker is UNVERIFIED", "UNVERIFIED", m.verdict(merged(), checker_exit=None)["state"])
check("Done + checker 1 is FAIL", "FAIL", m.verdict(merged(), checker_exit=1)["state"])
check("Failed is FAIL", "FAIL", m.verdict(merged(final_state="Failed"), checker_exit=0)["state"])
check("Stopped is FAIL", "FAIL", m.verdict(merged(final_state="Stopped"), checker_exit=None)["state"])
check("a start failure is BLOCKED", "BLOCKED",
      m.verdict(merged(start_failure="engine not responding"), checker_exit=0)["state"])
check("a missing export is UNVERIFIED", "UNVERIFIED",
      m.verdict(merged(export=False), checker_exit=0)["state"])
check("a running run is UNVERIFIED", "UNVERIFIED",
      m.verdict(merged(final_state="Running"), checker_exit=None)["state"])

release = m.verdict(merged(traces=False), checker_exit=0)
check("a release run without debug traces can still PASS", "PASS", release["state"])
check("its reason names the missing diagnostics", True, "diagnostics missing" in release["reason"])
release_doc = merged(traces=False)
release_doc["checker"] = {"command": "checker.py", "exit": 0, "outputPath": None}
release_doc["verdict"] = release
check("the release PASS document validates", [], m.validate(release_doc))

bad_pass = merged()
bad_pass["verdict"] = {"state": "PASS", "reason": "trust me"}
check("a PASS with no checker is refused", True, any("checker" in e for e in m.validate(bad_pass)))
bad_pass["checker"] = {"command": "x", "exit": 1, "outputPath": None}
check("a PASS with a failing checker is refused", True, any("checker" in e for e in m.validate(bad_pass)))
done_fail = merged()
done_fail["checker"] = {"command": "x", "exit": 0, "outputPath": None}
done_fail["verdict"] = {"state": "FAIL", "reason": "contradiction"}
check("FAIL is refused against Done + a zero-exit checker", True, any("contradicts" in e for e in m.validate(done_fail)))

# Usage: a call with no reported tokens and no missing count is an unknown reported as zero.
zero_usage = merged(usage={"inputTokens": 0, "outputTokens": 0, "cachedInputTokens": 0,
                           "reasoningTokens": 0, "calls": 3, "callsWithoutUsage": 0})
check("calls with no tokens and no missing count are refused", True,
      any("unknown count" in e for e in m.validate(zero_usage)))
unknown_usage = merged(usage={"inputTokens": 0, "outputTokens": 0, "cachedInputTokens": 0,
                              "reasoningTokens": 0, "calls": 3, "callsWithoutUsage": 3})
check("calls with a missing count validate", [], m.validate(unknown_usage))

# --- CLI round trip ---------------------------------------------------------------------------------------------
with tempfile.TemporaryDirectory() as tmp:
    export_path = os.path.join(tmp, "export.json")
    manifest_path = os.path.join(tmp, "manifest.json")
    summary_path = os.path.join(tmp, "summary.json")
    with open(export_path, "w", encoding="utf-8") as f:
        json.dump(export(traces=False), f)
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest(), f)
    run = subprocess.run([sys.executable, os.path.join(HERE, "run-summary.py"), "merge", export_path,
                          manifest_path, "--out", summary_path], capture_output=True, text=True)
    check("merge CLI exit 0", 0, run.returncode)
    run = subprocess.run([sys.executable, os.path.join(HERE, "run-summary.py"), "verdict", summary_path,
                          "--checker-exit", "0", "--checker-command", "loop/f7/msg01-check.py",
                          "--out", summary_path], capture_output=True, text=True)
    check("verdict CLI exit 0", 0, run.returncode)
    run = subprocess.run([sys.executable, os.path.join(HERE, "run-summary.py"), "validate", summary_path],
                         capture_output=True, text=True)
    check("validate CLI exit 0", 0, run.returncode)
    with open(summary_path, encoding="utf-8") as f:
        written = json.load(f)
    check("the CLI wrote the PASS and its checker", ("PASS", 0),
          (written["verdict"]["state"], written["checker"]["exit"]))

print()
print(f"{passes} passed, {failures} failed")
sys.exit(1 if failures else 0)
