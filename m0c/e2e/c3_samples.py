#!/usr/bin/env python3
"""C3 mutation-to-decision samples for the T5 A08 report.

This is a measurement harness, not a gate: it drives the debug-only A08-c3 safe
action with a deliberate UI mutation between the final observation and the
admission, records service-side timestamps, and summarises families.
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import run_e2e as base  # noqa: E402

CMD = base.CMD
M0C_PKG = base.M0C_PKG
TARGET_PKG = base.TARGET_PKG


def read_events(adb):
    try:
        return adb.e2e()
    except base.EvidenceError:
        return []


def wait_event_after(adb, name, after_ts, timeout=8.0):
    def match():
        for event in read_events(adb):
            if event.get("event") == name and float(event.get("ts", 0)) >= after_ts:
                return event
        return None

    return base.wait_for(match, timeout, desc=f"{name} after sample start")


def target_mutation(adb):
    try:
        lines = adb.read_lines("files/mutation.jsonl", package=TARGET_PKG)
    except base.EvidenceError:
        return None
    for line in reversed(lines):
        try:
            value = json.loads(line)
        except json.JSONDecodeError:
            continue
        if float(value.get("elapsedNanos", 0)) > 0:
            return value
    return None


def sample(adb, family, load, index):
    nonce = f"c3-{family}-{'load' if load else 'normal'}-{index}-{time.time_ns()}"
    task_id = f"t5b-A08-c3-{nonce}"
    token = f"clear-{nonce}"
    if not base.service_ready(adb, timeout=6):
        base.enable_service(adb)
        if not base.service_ready(adb, timeout=8):
            raise RuntimeError("service not ready")
    base.clear_target(adb, token)
    adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.SET_SAFE_ENABLED", {"text": "true"})
    adb.run("logcat", "-c")
    started = time.time() * 1000.0
    adb.broadcast(
        f"{M0C_PKG}/.CommandReceiver",
        CMD,
        {
            "cmd": "start",
            "scenario": "A08-c3",
            "nonce": nonce,
            "pauseFinal": "true",
        },
    )
    if base.wait_event(adb, "scenario-start", timeout=10, scenario="A08-c3") is None:
        raise RuntimeError("A08 did not start")
    held = wait_event_after(adb, "after-final-held", started, timeout=20)
    if held is None:
        raise RuntimeError("A08 final pause not reached")
    if load:
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "busy-main", "ms": "200"})
        time.sleep(0.03)
    if family == "text":
        adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.SET_INPUT", {"text": f"c3-{index}"})
        mutation_kind = "SET_INPUT"
    elif family == "geometry":
        adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.MOVE_SEND")
        mutation_kind = "MOVE_SEND"
    else:
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "mark-c3"})
        time.sleep(0.05)
        adb.shell("input", "keyevent", "4")
        mutation_kind = "IME_HIDE"
    # Let the event reach the service before releasing the gate.
    time.sleep(0.15)
    adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "release-final"})
    try:
        end = base.wait_flow_end(adb, "A08-c3", task_id, timeout=15)
    except base.EvidenceError:
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "stop"})
        end = None
    events = [e for e in read_events(adb) if float(e.get("ts", 0)) >= started]
    mutation = target_mutation(adb)
    mark = next((e for e in events if e.get("event") == "c3-mark"), None)
    mutation_nanos = None
    if mutation is not None:
        mutation_nanos = int(mutation["elapsedNanos"])
    elif mark is not None:
        mutation_nanos = int(mark["nanos"])
    invalidations = [
        e for e in events
        if e.get("event") == "invalidation" and mutation_nanos is not None
        and int(e.get("receivedNanos", 0)) >= mutation_nanos
    ]
    snapshots = [
        e for e in events
        if e.get("event") == "snapshot" and mutation_nanos is not None
        and int(e.get("nanos", 0)) >= mutation_nanos
    ]
    admissions = [
        e for e in events
        if e.get("event") == "admission-entry" and mutation_nanos is not None
        and int(e.get("nanos", 0)) >= mutation_nanos
    ]
    api = [
        e for e in events
        if e.get("event") == "api-entry" and mutation_nanos is not None
        and int(e.get("nanos", 0)) >= mutation_nanos
    ]
    return {
        "family": family,
        "load": load,
        "index": index,
        "taskId": task_id,
        "mutation": mutation_kind,
        "mutationNanos": mutation_nanos,
        "receivedNanos": int(invalidations[0]["receivedNanos"]) if invalidations else None,
        "publishedNanos": int(invalidations[0]["publishedNanos"]) if invalidations else None,
        "snapshotNanos": int(snapshots[0]["nanos"]) if snapshots else None,
        "admissionNanos": int(admissions[0]["nanos"]) if admissions else None,
        "apiNanos": int(api[0]["nanos"]) if api else None,
        "apiAckNanos": int(api[0]["ackNanos"]) if api else None,
        "flowEnd": end is not None,
        "stages": [e.get("stage") for e in events if e.get("event") == "journal"],
    }


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round((len(ordered) - 1) * p))))
    return ordered[index]


def summarise(samples, key):
    values = [s[key] for s in samples if s.get(key) is not None and s.get("mutationNanos") is not None]
    if key != "mutationNanos":
        # durations are expressed relative to the mutation timestamp
        values = []
        for s in samples:
            if s.get(key) is None or s.get("mutationNanos") is None:
                continue
            values.append((s[key] - s["mutationNanos"]) / 1_000_000.0)
    if not values:
        return {"n": 0}
    return {
        "n": len(values),
        "p50_ms": round(statistics.median(values), 3),
        "p95_ms": round(pct(values, 0.95), 3),
        "max_ms": round(max(values), 3),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--avd", default="xiaopiao-phone-3")
    parser.add_argument("--samples", type=int, default=30)
    parser.add_argument("--only", action="append", default=[])
    args = parser.parse_args()
    adb = base.Adb(args.serial)
    base.ensure_emulator(adb, args.avd, Path.home() / "Library/Android/sdk/emulator/emulator")
    base.install(adb)
    base.setup_device(adb)
    families = [f for f in ("text", "geometry", "ime") if not args.only or f in args.only]
    all_samples = []
    for family in families:
        for load in (False, True):
            for index in range(args.samples):
                try:
                    sample_result = sample(adb, family, load, index)
                except Exception as exc:  # measurement failure, keep going
                    sample_result = {
                        "family": family, "load": load, "index": index,
                        "error": str(exc), "mutationNanos": None,
                    }
                all_samples.append(sample_result)
                print(json.dumps(sample_result, ensure_ascii=False), flush=True)
    report = {}
    for family in families:
        for load in (False, True):
            selected = [s for s in all_samples if s["family"] == family and s["load"] == load and "error" not in s]
            report[f"{family}-{'load' if load else 'normal'}"] = {
                "samples": len(selected),
                "errors": sum(1 for s in all_samples if s["family"] == family and s["load"] == load and "error" in s),
                "mutation_to_callback": summarise(selected, "receivedNanos"),
                "callback_to_publication": {
                    "n": sum(1 for s in selected if s.get("publishedNanos") is not None),
                },
                "mutation_to_publication": summarise(selected, "publishedNanos"),
                "mutation_to_snapshot": summarise(selected, "snapshotNanos"),
                "mutation_to_admission": summarise(selected, "admissionNanos"),
                "mutation_to_api": summarise(selected, "apiNanos"),
                "mutation_to_api_ack": summarise(selected, "apiAckNanos"),
                "flow_end": sum(1 for s in selected if s.get("flowEnd")),
            }
    out = HERE / "c3-results.json"
    out.write_text(json.dumps({"samples": all_samples, "summary": report}, ensure_ascii=False, indent=2))
    print("SUMMARY", json.dumps(report, ensure_ascii=False, indent=2))
    print("WROTE", out)


if __name__ == "__main__":
    main()
