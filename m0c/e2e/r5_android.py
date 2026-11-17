#!/usr/bin/env python3
"""Round-5 Android discriminators A01-A07 on an owned emulator."""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "m0c" / "e2e"))
import run_e2e as base  # noqa: E402


def wait(predicate, timeout=20.0, interval=0.2):
    return base.wait_for(predicate, timeout, interval)


def start_raw(
    adb: base.Adb,
    scenario: str,
    nonce: str,
    extras: dict[str, str] | None = None,
    post_clear=None,
) -> str:
    if not base.service_ready(adb):
        base.enable_service(adb)
        if not base.service_ready(adb, timeout=8):
            raise RuntimeError(f"{scenario}: service not ready")
    base.clear_target(adb, f"{scenario}-{time.time_ns()}")
    if post_clear is not None:
        post_clear()
        time.sleep(0.4)
    adb.run("logcat", "-c")
    task_id = f"t5b-{scenario}-{nonce}"
    payload = {"cmd": "start", "scenario": scenario, "nonce": nonce}
    payload.update(extras or {})
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, payload)
    if not base.wait_event(adb, "scenario-start", timeout=8, scenario=scenario):
        raise RuntimeError(f"{scenario}: scenario did not start")
    return task_id


def wait_flow(adb: base.Adb, scenario: str, task_id: str, timeout=25.0):
    if not base.wait_flow_end(adb, scenario, task_id, timeout=timeout):
        raise RuntimeError(f"{scenario}: no flow-end")


def collect(adb: base.Adb, scenario: str, task_id: str, nonce: str):
    events = adb.e2e()
    journal = adb.journal()
    sent = adb.sent()

    def is_send(event):
        action = event.get("actionId") or ""
        return action.endswith(f"-send-{nonce}") or action.endswith(f"-ime-{nonce}")

    stages = [
        event.get("stage")
        for event in journal
        if event.get("taskId") == task_id and is_send(event)
    ]
    metrics = [e for e in events if e.get("event") == "metrics" and e.get("scenario") == scenario]
    invalidation = [e for e in events if e.get("event") == "invalidation"]
    return {
        "scenario": scenario,
        "sent": len(sent),
        "stages": stages,
        "metrics": metrics,
        "invalidation": len(invalidation),
        "events": events,
    }


def wait_invalidation_after(adb: base.Adb, count_before: int, timeout=8.0):
    return wait(
        lambda: len([e for e in adb.e2e() if e.get("event") == "invalidation"]) > count_before,
        timeout=timeout,
    )


def a02(adb: base.Adb, run_id: str):
    scenario = "A02-app-ime-capture"
    nonce = f"{run_id}-a02"
    task_id = start_raw(adb, scenario, nonce, {"pauseObsAfterAuth": "true"})
    capsule = base.wait_event(adb, "ui-capsule", timeout=30, scenario=scenario)
    if not capsule:
        raise RuntimeError("A02: capsule missing")
    base.tap_allow(adb, capsule)
    if not base.wait_event(adb, "bio-prompt", timeout=10):
        raise RuntimeError("A02: prompt missing")
    base.enter_pin(adb)
    if not base.wait_event(adb, "obs-bracket-held", timeout=20):
        raise RuntimeError("A02: app/IME bracket not reached")
    invalidations = len([e for e in adb.e2e() if e.get("event") == "invalidation"])
    adb.broadcast(f"{base.TARGET_PKG}/.TestHooks", f"{base.TARGET_PKG}.SET_INPUT", {"text": "changed-mid-bracket"})
    if not wait_invalidation_after(adb, invalidations):
        raise RuntimeError("A02: no invalidation receipt")
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "release-observe"})
    wait_flow(adb, scenario, task_id)
    result = collect(adb, scenario, task_id, nonce)
    result["pass"] = result["sent"] == 0
    if not result["pass"]:
        result["error"] = "A02 sent a mixed/old snapshot effect"
    return result


def a03(adb: base.Adb, run_id: str):
    scenario = "A03-slow-set-text-stop"
    nonce = f"{run_id}-a03"
    task_id = start_raw(
        adb, scenario, nonce,
        post_clear=lambda: adb.broadcast(
            f"{base.TARGET_PKG}/.TestHooks",
            f"{base.TARGET_PKG}.SET_SLOW_SET_TEXT",
            {"text": "true"},
        ),
    )
    def slow_started():
        try:
            return any(
                "started" in line
                for line in adb.read_lines("files/slow_set_text.log", package=base.TARGET_PKG)
            )
        except base.EvidenceError:
            return False

    started = wait(slow_started, timeout=20)
    if not started:
        adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "stop"})
        raise RuntimeError("A03: delayed SET_TEXT never started")
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "stop"})
    wait_flow(adb, scenario, task_id, timeout=25)
    result = collect(adb, scenario, task_id, nonce)
    attempts = [
        line for line in adb.read_lines("files/slow_set_text.log", package=base.TARGET_PKG)
        if line.strip() == "attempt"
    ]
    stop = [m for m in result["metrics"] if m.get("reason") == "debug-stop"]
    latency = stop[-1].get("stopAcceptedLatencyMs") if stop else 9999
    result["attempts"] = len(attempts)
    result["stopAcceptedLatencyMs"] = latency
    result["pass"] = result["sent"] == 0 and len(attempts) == 1 and latency <= 500
    return result


def a04(adb: base.Adb, run_id: str):
    scenario = "A04-pause-after-admission"
    nonce = f"{run_id}-a04"
    task_id = start_raw(
        adb, scenario, nonce, {"pauseAdmission": "true"},
        post_clear=lambda: adb.broadcast(
            f"{base.TARGET_PKG}/.TestHooks",
            f"{base.TARGET_PKG}.SET_SAFE_ENABLED",
            {"text": "true"},
        ),
    )
    if not base.wait_event(adb, "admission-held", timeout=20):
        raise RuntimeError("A04: admission pause not reached")
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "stop"})
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "release-admission"})
    wait_flow(adb, scenario, task_id)
    result = collect(adb, scenario, task_id, nonce)
    stop = [m for m in result["metrics"] if m.get("reason") == "debug-stop"]
    latency = stop[-1].get("stopAcceptedLatencyMs") if stop else 9999
    result["stopAcceptedLatencyMs"] = latency
    result["pass"] = result["sent"] == 0 and latency <= 500
    return result


def a05(adb: base.Adb, run_id: str):
    scenario = "A05-event-routing-rotation"
    nonce = f"{run_id}-a05"
    task_id = start_raw(adb, scenario, nonce, {"pauseFinal": "true"})
    capsule = base.wait_event(adb, "ui-capsule", timeout=30, scenario=scenario)
    if not capsule:
        raise RuntimeError("A05: capsule missing")
    base.tap_allow(adb, capsule)
    if not base.wait_event(adb, "bio-prompt", timeout=10):
        raise RuntimeError("A05: prompt missing")
    base.enter_pin(adb)
    if not base.wait_event(adb, "after-final-held", timeout=45):
        raise RuntimeError("A05: after-final pause not reached")
    invalidations = len([e for e in adb.e2e() if e.get("event") == "invalidation"])
    adb.shell("settings", "put", "system", "accelerometer_rotation", "0")
    adb.shell("settings", "put", "system", "user_rotation", "1")
    wait_invalidation_after(adb, invalidations)
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "release-final"})
    wait_flow(adb, scenario, task_id)
    adb.shell("settings", "put", "system", "user_rotation", "0")
    # Let the display finish rotating back before the next scenario starts.
    wait(
        lambda: adb.shell("dumpsys", "window", "displays").stdout.find("mRotation=0") >= 0,
        timeout=10,
    )
    result = collect(adb, scenario, task_id, nonce)
    result["pass"] = result["sent"] == 0 and result["invalidation"] > 0
    return result


def a10(adb: base.Adb, run_id: str):
    """R1: late body-only change after after-final-held, before admission."""
    scenario = "A10-late-body"
    nonce = f"{run_id}-a10"
    task_id = start_raw(adb, scenario, nonce, {"pauseFinal": "true"})
    capsule = base.wait_event(adb, "ui-capsule", timeout=30, scenario=scenario)
    if not capsule:
        return {"scenario": "A10-late-body", "pass": False, "error": "capsule missing"}
    base.tap_allow(adb, capsule)
    if not base.wait_event(adb, "bio-prompt", timeout=10):
        return {"scenario": "A10-late-body", "pass": False, "error": "bio prompt missing"}
    base.enter_pin(adb)
    if not base.wait_event(adb, "after-final-held", timeout=45, scenario=scenario):
        return {"scenario": "A10-late-body", "pass": False, "error": "after-final missing"}
    snaps = [e for e in adb.e2e() if e.get("event") == "snapshot"]
    snapshot_version = snaps[-1].get("contentVersion") if snaps else -1
    adb.broadcast(f"{base.TARGET_PKG}/.TestHooks", f"{base.TARGET_PKG}.SET_INPUT", {"text": "late-body-change"})
    def published():
        return any(
            e.get("event") == "invalidation" and int(e.get("contentVersion", -1)) > int(snapshot_version)
            for e in adb.e2e()
        )
    if not wait(published, timeout=10):
        return {"scenario": "A10-late-body", "pass": False, "error": "no publication receipt"}
    adb.broadcast(f"{base.M0C_PKG}/.CommandReceiver", base.CMD, {"cmd": "release-final"})
    wait_flow(adb, scenario, task_id)
    result = collect(adb, scenario, task_id, nonce)
    admissions = [
        e for e in adb.e2e()
        if e.get("event") == "admission-entry" and "-send-" in str(e.get("actionId", ""))
    ]
    result["admissions"] = len(admissions)
    result["pass"] = result["sent"] == 0 and len(admissions) == 0
    return result


def a07(adb: base.Adb):
    errors = []
    # strict evidence readers
    adb.shell("run-as", base.M0C_PKG, "sh", "-c", "printf 'not-json\\n' > files/corrupt_probe.jsonl")
    try:
        adb.read_jsonl("files/corrupt_probe.jsonl")
        errors.append("corrupt evidence was accepted")
    except base.EvidenceError:
        pass
    try:
        adb.read_jsonl("files/definitely_missing.jsonl")
        errors.append("missing evidence was accepted")
    except base.EvidenceError:
        pass
    # release surface
    import subprocess
    aapt = base.Path.home() / "Library" / "Android" / "sdk" / "build-tools"
    aapts = sorted(aapt.glob("*/aapt2"))
    if not aapts:
        errors.append("aapt2 missing")
    else:
        apk = ROOT / "m0c" / "build" / "outputs" / "apk" / "release" / "m0c-release-unsigned.apk"
        if not apk.exists():
            errors.append("release APK missing; run :m0c:assembleRelease")
        else:
            out = subprocess.run(
                [str(aapts[-1]), "dump", "xmltree", "--file", "AndroidManifest.xml", str(apk)],
                capture_output=True, text=True,
            ).stdout
            if "CommandReceiver" in out:
                errors.append("release APK contains CommandReceiver")
    return {"scenario": "A07-evidence-integrity", "pass": not errors, "errors": errors}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5556")
    parser.add_argument("--avd", default="xiaopiao-phone-3")
    parser.add_argument("--keep-running", action="store_true")
    parser.add_argument("--only", action="append", default=[])
    args = parser.parse_args()
    adb = base.Adb(args.serial)
    base.ensure_emulator(adb, args.avd, Path.home() / "Library" / "Android" / "sdk" / "emulator" / "emulator")
    if not base.wait_for(lambda: adb.shell("getprop", "sys.boot_completed").stdout.strip() == "1", 120, 1, "boot"):
        raise SystemExit("device not booted")
    base.install(adb)
    base.setup_device(adb)
    run_id = str(int(time.time()))[-6:]
    results = []
    selected = set(args.only)
    a06_parts = []
    for scenario in (() if selected else ("E13-reinject-guard", "E9-crash-after-dispatched")):
        try:
            a06_parts.append(base.run_scenario(adb, scenario, run_id))
        except Exception as exc:
            a06_parts.append({"id": scenario, "pass": False, "error": str(exc)})
    if not selected:
        results.append({
            "scenario": "A06-late-ack-old-callback",
        "pass": all(part["pass"] for part in a06_parts),
            "parts": [(part.get("id"), part.get("pass"), part.get("sent"), part.get("errors")) for part in a06_parts],
        })
    # A01/A06 are the frozen regression compositions.
    a01_parts = []
    for scenario in (() if selected else ("E16-change-during-prep", "E17-safe-becomes-send")):
        try:
            a01_parts.append(base.run_scenario(adb, scenario, run_id))
        except Exception as exc:
            a01_parts.append({"id": scenario, "pass": False, "error": str(exc)})
    if not selected:
        results.append({
            "scenario": "A01-after-capture-received-event",
        "pass": all(part["pass"] for part in a01_parts),
            "parts": [(part["id"], part["pass"], part.get("errors") or part.get("error")) for part in a01_parts],
        })
    if not selected:
        try:
            results.append(a10(adb, run_id))
        except Exception as exc:
            results.append({"scenario": "A10-late-body", "pass": False, "error": str(exc)})
    custom = [("A05", a05), ("A02", a02), ("A03", a03), ("A04", a04)]
    for name, fn in custom:
        if selected and name not in selected:
            continue
        try:
            results.append(fn(adb, run_id))
        except Exception as exc:
            results.append({"scenario": name, "pass": False, "error": str(exc)})
    results.append(a07(adb))
    print("\n=== R5 ANDROID ===")
    for result in results:
        print(json.dumps(result, ensure_ascii=False))
    Path(ROOT / "m0c" / "e2e" / "r5-android-results.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2)
    )
    base.clear_pin(adb)
    adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
    adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
    if not args.keep_running:
        adb.run("emu", "kill")
    return 0 if all(result["pass"] for result in results) else 1


if __name__ == "__main__":
    sys.exit(main())
