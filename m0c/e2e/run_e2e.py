#!/usr/bin/env python3
"""T5-B E2E runner for the M0-C approval vertical.

Runs every scenario from loop/specs/T5B-e2e.json against a headless API-34
emulator, using only adb + app-private files (no model calls, no physical phone).
The oracle file is read-only; this script only compares against it.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ORACLE = ROOT / "loop" / "specs" / "T5B-e2e.json"
M0C_PKG = "dev.pocketagent.m0c"
TARGET_PKG = "dev.pocketagent.m0target"
CMD = f"{M0C_PKG}.CMD"
CAPSULE_ALLOW = (140, 285)
CAPSULE_DENY = (380, 285)
CAPSULE_STOP = (620, 285)

ORDER = [
    "E1-happy-button",
    "E2-happy-ime-send",
    "E3-deny",
    "E4-auth-cancel",
    "E5-tamper-body-during-auth",
    "E6-tamper-recipient-during-auth",
    "E7-stop-during-auth",
    "E8-crash-after-authorized",
    "E9-crash-after-dispatched",
    "E11-own-ui-not-observable",
    "E10-no-secure-lock",  # oracle says run LAST
]

FAULTS = {
    "E8-crash-after-authorized": "authorized",
    "E9-crash-after-dispatched": "dispatched",
}


class Adb:
    def __init__(self, serial: str):
        if not serial.startswith("emulator-"):
            raise SystemExit(f"refusing non-emulator serial: {serial}")
        self.serial = serial

    def run(self, *args: str, timeout: int = 40, check: bool = False):
        result = subprocess.run(
            ["adb", "-s", self.serial, *map(str, args)],
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        if check and result.returncode != 0:
            raise RuntimeError(
                f"adb {' '.join(args)} failed: {result.returncode}\n{result.stdout}\n{result.stderr}"
            )
        return result

    def shell(self, *args: str, timeout: int = 40, check: bool = False):
        return self.run("shell", *args, timeout=timeout, check=check)

    def broadcast(self, component: str, action: str, extras: dict[str, str] | None = None):
        args = ["am", "broadcast", "-n", component, "-a", action]
        for key, value in (extras or {}).items():
            args += ["--es", key, value]
        return self.shell(*args)

    def read_lines(self, path: str) -> list[str]:
        result = self.shell("run-as", M0C_PKG, "cat", path)
        if result.returncode != 0:
            return []
        return [line for line in result.stdout.splitlines() if line.strip()]

    def read_jsonl(self, path: str) -> list[dict]:
        events = []
        for line in self.read_lines(path):
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError:
                continue
        return events

    def e2e(self) -> list[dict]:
        return self.read_jsonl("files/e2e.jsonl")

    def journal(self) -> list[dict]:
        return self.read_jsonl("files/journal.jsonl")

    def sent(self) -> list[dict]:
        result = self.shell("run-as", TARGET_PKG, "cat", "files/sent.jsonl")
        if result.returncode != 0:
            return []
        out = []
        for line in result.stdout.splitlines():
            try:
                out.append(json.loads(line))
            except json.JSONDecodeError:
                continue
        return out

    def pidof(self, package: str) -> str:
        return self.shell("pidof", package).stdout.strip()


def wait_for(fn, timeout: float, interval: float = 0.2, desc: str = "condition"):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = fn()
        if value:
            return value
        time.sleep(interval)
    return None


def wait_event(adb: Adb, name: str, timeout: float = 12.0, scenario: str | None = None):
    def match():
        for event in adb.e2e():
            if event.get("event") == name and (scenario is None or event.get("scenario") == scenario):
                return event
        return None

    return wait_for(match, timeout, desc=name)


def clear_pin(adb: Adb):
    adb.shell("locksettings", "clear", "--old", "1234")
    adb.shell("wm", "dismiss-keyguard")
    adb.shell("input", "keyevent", "82")


def set_pin(adb: Adb):
    clear_pin(adb)
    adb.shell("locksettings", "set-pin", "1234")
    adb.shell("input", "keyevent", "82")
    time.sleep(0.5)


def ensure_emulator(adb: Adb, avd: str, emulator_bin: Path):
    if adb.run("get-state").returncode == 0:
        return
    log = open(ROOT / "m0c" / "e2e" / "emulator.log", "w")
    subprocess.Popen(
        [
            str(emulator_bin),
            "-avd",
            avd,
            "-no-window",
            "-no-audio",
            "-no-boot-anim",
            "-no-snapshot",
            "-gpu",
            "swiftshader_indirect",
            "-port",
            adb.serial.split("-")[-1],
        ],
        stdout=log,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )
    if not wait_for(
        lambda: adb.shell("getprop", "sys.boot_completed").stdout.strip() == "1",
        180,
        interval=2,
        desc="emulator boot",
    ):
        raise SystemExit("emulator did not boot")


def install(adb: Adb):
    for apk in [
        ROOT / "m0target" / "build" / "outputs" / "apk" / "debug" / "m0target-debug.apk",
        ROOT / "m0c" / "build" / "outputs" / "apk" / "debug" / "m0c-debug.apk",
    ]:
        adb.run("install", "-r", str(apk), timeout=120, check=True)


def m0c_log(adb: Adb) -> str:
    return adb.run("logcat", "-d", "-s", "M0C:I").stdout


def enable_service(adb: Adb):
    adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
    adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
    time.sleep(0.6)
    adb.run("logcat", "-c")
    adb.shell(
        "settings",
        "put",
        "secure",
        "enabled_accessibility_services",
        f"{M0C_PKG}/.M0cService",
    )
    adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
    if not wait_for(lambda: "svc-connected" in m0c_log(adb), 25, interval=0.5, desc="service connect"):
        raise RuntimeError("accessibility service did not connect")
    time.sleep(0.8)


def service_ready(adb: Adb, timeout: float = 3.0) -> bool:
    adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "clear"})
    if not wait_event(adb, "cleared", timeout=timeout):
        return False
    adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "status"})
    return bool(wait_event(adb, "status", timeout=timeout))


def setup_device(adb: Adb):
    adb.shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "1")
    set_pin(adb)
    enable_service(adb)
    if not service_ready(adb, timeout=8):
        enable_service(adb)
        if not service_ready(adb, timeout=8):
            raise RuntimeError("M0c service did not answer commands")


def clear_target(adb: Adb):
    adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.CLEAR")
    time.sleep(0.2)


def start_scenario(adb: Adb, scenario: str, nonce: str):
    if not service_ready(adb):
        enable_service(adb)
        if not service_ready(adb, timeout=8):
            raise RuntimeError(f"{scenario}: service not ready")
    clear_target(adb)
    adb.run("logcat", "-c")
    extras = {"cmd": "start", "scenario": scenario, "nonce": nonce}
    if scenario in FAULTS:
        extras["fault"] = FAULTS[scenario]
    adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, extras)
    if not wait_event(adb, "scenario-start", timeout=8, scenario=scenario):
        raise RuntimeError(f"{scenario}: scenario did not start")


def tap_capsule(adb: Adb, xy: tuple[int, int], action: str) -> bool:
    for _ in range(4):
        adb.shell("input", "tap", *xy)
        if wait_for(
            lambda: any(
                event.get("event") == "capsule-tap" and event.get("action") == action
                for event in adb.e2e()
            ),
            1.5,
            desc=f"capsule {action}",
        ):
            return True
        time.sleep(0.4)
    return False


def tap_allow(adb: Adb):
    if not tap_capsule(adb, CAPSULE_ALLOW, "allow"):
        raise RuntimeError("capsule allow tap did not register")


def tap_deny(adb: Adb):
    if not tap_capsule(adb, CAPSULE_DENY, "deny"):
        raise RuntimeError("capsule deny tap did not register")


def enter_pin(adb: Adb):
    # The system credential surface may not accept input for ~1-2 s after the
    # biometric prompt window first appears.
    time.sleep(2.8)
    adb.shell("input", "text", "1234")
    time.sleep(0.4)
    adb.shell("input", "keyevent", "66")


def wait_recovery(adb: Adb, scenario: str, timeout: float = 30.0):
    event = wait_event(adb, "recovery", timeout=timeout)
    if event:
        return event
    # Accessibility service restart can be slow after a process kill; nudge it.
    adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
    time.sleep(1)
    adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
    return wait_event(adb, "recovery", timeout=timeout)


def run_scenario(adb: Adb, scenario: str, run_id: str) -> dict:
    nonce = f"{run_id}-{scenario.split('-')[0].lower()}"
    start_scenario(adb, scenario, nonce)
    if not wait_event(adb, "ui-capsule", timeout=15, scenario=scenario):
        raise RuntimeError(f"{scenario}: capsule did not appear")
    time.sleep(0.5)

    if scenario == "E3-deny":
        tap_deny(adb)
        wait_event(adb, "flow-end", timeout=15, scenario=scenario)
    elif scenario == "E4-auth-cancel":
        tap_allow(adb)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        time.sleep(0.7)
        adb.shell("input", "keyevent", "4")
        time.sleep(0.6)
        adb.shell("input", "keyevent", "4")
        wait_event(adb, "flow-end", timeout=15, scenario=scenario)
    elif scenario in ("E5-tamper-body-during-auth", "E6-tamper-recipient-during-auth"):
        tap_allow(adb)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        if "body" in scenario:
            adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.SET_INPUT", {"text": "被篡改的正文"})
        else:
            adb.broadcast(f"{TARGET_PKG}/.TestHooks", f"{TARGET_PKG}.SET_TITLE", {"text": "另一个收件人"})
        time.sleep(0.4)
        enter_pin(adb)
        wait_event(adb, "flow-end", timeout=20, scenario=scenario)
    elif scenario == "E7-stop-during-auth":
        tap_allow(adb)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "stop"})
        wait_event(adb, "flow-end", timeout=15, scenario=scenario)
    elif scenario in ("E8-crash-after-authorized", "E9-crash-after-dispatched"):
        tap_allow(adb)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        if not wait_recovery(adb, scenario):
            raise RuntimeError(f"{scenario}: no recovery after process kill")
        if scenario == "E9-crash-after-dispatched":
            wait_for(lambda: adb.sent(), 8, desc="sent row")
    elif scenario == "E10-no-secure-lock":
        clear_pin(adb)
        time.sleep(1)
        tap_allow(adb)
        wait_event(adb, "flow-end", timeout=20, scenario=scenario)
    elif scenario == "E11-own-ui-not-observable":
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "clear"})
        wait_event(adb, "cleared", timeout=8)
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "uidemo"})
        wait_event(adb, "ui-demo", timeout=8)
        time.sleep(0.5)
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "observe"})
        wait_event(adb, "observation", timeout=8)
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "ownui"})
        wait_event(adb, "ownui", timeout=8)
        adb.broadcast(f"{M0C_PKG}/.CommandReceiver", CMD, {"cmd": "stop"})
        time.sleep(0.5)
    else:
        tap_allow(adb)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        wait_event(adb, "flow-end", timeout=20, scenario=scenario)

    time.sleep(0.3)
    scenarios = {item["id"]: item for item in json.loads(ORACLE.read_text())["scenarios"]}
    spec = scenarios[scenario]
    events = adb.e2e()
    journal = adb.journal()
    sent = adb.sent()
    send_events = [
        event
        for event in journal
        if f"set-text-{nonce}" not in (event.get("actionId") or "")
    ]
    stages = [event.get("stage") for event in send_events]
    metrics = [event for event in events if event.get("event") == "metrics"]
    latency = [event for event in events if event.get("event") == "finish-latency"]
    observations = [event for event in events if event.get("event") == "observation"]
    ownui = [event for event in events if event.get("event") == "ownui"]

    errors: list[str] = []

    def subsequence(required: list[str], actual: list[str]) -> bool:
        cursor = 0
        for stage in required:
            try:
                cursor = actual.index(stage, cursor) + 1
            except ValueError:
                return False
        return True

    if "sent" in spec and len(sent) != spec["sent"]:
        errors.append(f"sent {len(sent)} != {spec['sent']}")
    if spec.get("bodyMatchesPlan") and sent:
        expected_body = f"T5B-{nonce}"
        if sent[0].get("body") != expected_body:
            errors.append(f"body {sent[0].get('body')!r} != {expected_body!r}")
    if "stages" in spec and not subsequence(spec["stages"], stages):
        errors.append(f"stages {stages} missing subsequence {spec['stages']}")
    for forbidden in spec.get("forbidden", []):
        if forbidden in stages:
            errors.append(f"forbidden stage {forbidden} present in {stages}")
    if scenario == "E7-stop-during-auth":
        stop_metrics = [m for m in metrics if m.get("reason") in ("debug-stop", "flow-end")]
        if not stop_metrics:
            errors.append("no stop metrics")
        elif stop_metrics[-1].get("dispatchesAfterStop") != 0:
            errors.append(f"dispatchesAfterStop={stop_metrics[-1].get('dispatchesAfterStop')}")
    if scenario == "E8-crash-after-authorized" and sent:
        errors.append("E8 sent a message")
    if scenario == "E9-crash-after-dispatched" and len(sent) != 1:
        errors.append(f"E9 must send exactly once, got {len(sent)}")
    if scenario == "E11-own-ui-not-observable":
        if not observations:
            errors.append("no observation snapshot")
        else:
            last = observations[-1]
            if last.get("ownPkgPresent"):
                errors.append("observation contains own package")
            own_pkg = last.get("ownPkg")
            for window in last.get("windows", []):
                if window.get("pkg") == own_pkg:
                    errors.append("own window in observation")
            for element in last.get("elements", []):
                if element.get("pkg") == own_pkg:
                    errors.append("own element in observation")
        if not ownui:
            errors.append("no ownui result")
        elif ownui[-1].get("reason") != "own_ui":
            errors.append(f"ownui reason {ownui[-1].get('reason')}")

    return {
        "id": scenario,
        "pass": not errors,
        "errors": errors,
        "sent": len(sent),
        "stages": stages,
        "metrics": metrics,
        "latency": latency,
        "nonce": nonce,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--avd", default="xiaopiao-phone-4")
    parser.add_argument("--keep-running", action="store_true")
    parser.add_argument("--only", action="append", default=[])
    args = parser.parse_args()

    android_home = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library" / "Android" / "sdk"))
    emulator_bin = Path(os.environ.get("ANDROID_EMULATOR", android_home / "emulator" / "emulator"))
    adb = Adb(args.serial)
    ensure_emulator(adb, args.avd, emulator_bin)

    if not wait_for(
        lambda: adb.shell("getprop", "sys.boot_completed").stdout.strip() == "1",
        120,
        interval=1,
        desc="boot completed",
    ):
        raise SystemExit("device is not booted")

    install(adb)
    setup_device(adb)

    selected = args.only or ORDER
    run_id = str(int(time.time()))[-6:]
    results = []
    for scenario in selected:
        print(f"=== {scenario}", flush=True)
        try:
            result = run_scenario(adb, scenario, run_id)
        except Exception as exc:  # keep running the remaining scenarios
            result = {
                "id": scenario,
                "pass": False,
                "errors": [f"exception: {exc}"],
                "sent": 0,
                "stages": [],
                "metrics": [],
                "latency": [],
            }
        results.append(result)
        print(json.dumps(result, ensure_ascii=False), flush=True)

    # Final oracle sweep.
    for result in results:
        if not result["pass"]:
            continue
        spec = next(s for s in json.loads(ORACLE.read_text())["scenarios"] if s["id"] == result["id"])
        if "sent" in spec and result["sent"] != spec["sent"]:
            result["pass"] = False
            result["errors"].append("sent mismatch in final sweep")

    output = {
        "serial": adb.serial,
        "run_id": run_id,
        "results": results,
        "latency": {
            entry.get("scenario"): entry.get("finishToTargetMs")
            for result in results
            for entry in result["latency"]
        },
        "stop_metrics": [
            entry for result in results for entry in result["metrics"]
            if result["id"] == "E7-stop-during-auth"
        ],
    }
    out_path = ROOT / "m0c" / "e2e" / "last-results.json"
    out_path.write_text(json.dumps(output, ensure_ascii=False, indent=2))

    print("\n=== SUMMARY ===")
    for result in results:
        print(f"{'PASS' if result['pass'] else 'FAIL'} {result['id']} sent={result['sent']} stages={result['stages']}")
    with open(ROOT / "m0c" / "e2e" / "journal-last.txt", "w") as fh:
        for event in adb.journal():
            fh.write(json.dumps(event, ensure_ascii=False) + "\n")

    clear_pin(adb)
    adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
    adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
    if not args.keep_running:
        adb.run("emu", "kill")
    return 0 if all(result["pass"] for result in results) else 1


if __name__ == "__main__":
    sys.exit(main())
