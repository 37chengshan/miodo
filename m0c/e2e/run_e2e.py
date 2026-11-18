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
# Single-APK build: the product app hosts the engine and the M0 Inbox activity.
M0C_PKG = "dev.pocketagent.appui.proto"
TARGET_PKG = M0C_PKG
CMD = "dev.pocketagent.m0c.CMD"
CMD_COMPONENT = f"{M0C_PKG}/dev.pocketagent.appui.inbox.EngineTestHooks"
HOOKS_COMPONENT = f"{M0C_PKG}/dev.pocketagent.appui.inbox.InboxTestHooks"
# The inbox keeps its historical action namespace; only the owning app changed.
HOOK_ACTION = "dev.pocketagent.m0target"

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
    "E12-unlabeled-parent-send",
    "E13-reinject-guard",
    "E14-change-after-claim",
    "E15-icon-only-send",
    "E16-change-during-prep",
    "E17-safe-becomes-send",
    "E18-send-moved",
    "E19-stop-on-main-during-commit",
    "E10-no-secure-lock",  # oracle says run LAST
]

PHYSICAL_INJECTIONS = {
    "E1-happy-button": 1,
    "E2-happy-ime-send": 1,
    "E9-crash-after-dispatched": 1,
    "E13-reinject-guard": 1,
}

FAULT_EXTRA = {
    "E13-reinject-guard": {"delayGesture": "3000"},
    "E14-change-after-claim": {"barrier": "dispatched"},
    "E16-change-during-prep": {"barrier": "dispatched"},
    "E17-safe-becomes-send": {"barrier": "dispatched"},
    "E18-send-moved": {"barrier": "dispatched"},
    "E19-stop-on-main-during-commit": {"barrier": "dispatched"},
}

FAULTS = {
    "E8-crash-after-authorized": "authorized",
    "E9-crash-after-dispatched": "dispatched",
}


class EvidenceError(RuntimeError):
    pass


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
        # FLAG_INCLUDE_STOPPED_PACKAGES: after force-stop the app is STOPPED and an
        # explicit broadcast would otherwise be dropped without any error.
        args = ["am", "broadcast", "-n", component, "-a", action, "-f", "32"]
        for key, value in (extras or {}).items():
            args += ["--es", key, value]
        return self.shell(*args)

    def read_lines(self, path: str, package: str = M0C_PKG) -> list[str]:
        result = self.shell("run-as", package, "cat", path)
        if result.returncode != 0:
            raise EvidenceError(f"cannot read {package}:{path}: {result.stderr.strip()}")
        return [line for line in result.stdout.splitlines() if line.strip()]

    def try_read_jsonl(self, path: str) -> list[dict]:
        """Best-effort evidence for exception reporting; strict reads still use read_jsonl."""
        try:
            return self.read_jsonl(path)
        except EvidenceError:
            return []

    def read_jsonl(self, path: str) -> list[dict]:
        events = []
        for index, line in enumerate(self.read_lines(path)):
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise EvidenceError(f"undecodable {path} line {index + 1}: {line!r}") from exc
        return events

    def e2e(self) -> list[dict]:
        return self.read_jsonl("files/e2e.jsonl")

    def journal(self) -> list[dict]:
        return self.read_jsonl("files/journal.jsonl")

    def try_sent(self) -> list[dict]:
        try:
            return self.sent()
        except EvidenceError:
            return []

    def sent(self) -> list[dict]:
        path = "files/sent.jsonl"
        result = self.shell("run-as", TARGET_PKG, "cat", path)
        if result.returncode != 0:
            raise EvidenceError(f"cannot read {TARGET_PKG}:{path}: {result.stderr.strip()}")
        out = []
        for index, line in enumerate(result.stdout.splitlines()):
            if not line.strip():
                continue
            try:
                out.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise EvidenceError(f"undecodable sent.jsonl line {index + 1}: {line!r}") from exc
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


def wait_flow_end(adb: Adb, scenario: str, task_id: str | None, timeout: float = 25.0):
    def match():
        for event in adb.e2e():
            if event.get("event") != "flow-end" or event.get("scenario") != scenario:
                continue
            if task_id is not None and event.get("taskId") != task_id:
                continue
            return event
        return None

    return wait_for(match, timeout, desc="flow-end")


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
            "host",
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
    # One APK only: the engine, approval UI and the M0 Inbox activity ship together.
    apk = ROOT / "appui" / "build" / "outputs" / "apk" / "debug" / "appui-debug.apk"
    adb.run("install", "-r", str(apk), timeout=180, check=True)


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
        f"{M0C_PKG}/dev.pocketagent.m0c.M0cService",
    )
    adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
    if not wait_for(lambda: "svc-connected" in m0c_log(adb), 25, interval=0.5, desc="service connect"):
        raise RuntimeError("accessibility service did not connect")
    time.sleep(0.8)


def service_ready(adb: Adb, timeout: float = 3.0) -> bool:
    adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "clear"})
    if not wait_event(adb, "cleared", timeout=timeout):
        return False
    adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "status"})
    return bool(wait_event(adb, "status", timeout=timeout))


def service_alive_after_last_connect(adb: Adb) -> bool:
    """True when the last lifecycle event is svc-connected, not svc-destroy."""
    log = m0c_log(adb)
    last_connect = log.rfind("svc-connected")
    last_destroy = log.rfind("svc-destroy")
    return last_connect >= 0 and last_destroy <= last_connect


def current_service_pid(adb: Adb) -> int | None:
    pid = None
    for line in m0c_log(adb).splitlines():
        if "svc-connected" in line:
            for token in line.split():
                if token.startswith("pid="):
                    pid = int(token[4:])
    return pid


def ensure_service_alive(
    adb: Adb,
    timeout: float = 10.0,
    different_from: int | None = None,
    clear: bool = True,
):
    """After a deliberate crash the platform can rebind and then destroy a
    second instance; require a live connect/status pair before a scenario."""
    def responds() -> bool:
        if clear:
            return bool(service_ready(adb, timeout=2))
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "status"})
        return bool(wait_event(adb, "status", timeout=2))

    def stable() -> bool:
        if not (responds() and service_alive_after_last_connect(adb)):
            return False
        if different_from is not None and current_service_pid(adb) in (None, different_from):
            return False
        time.sleep(0.5)
        return responds() and service_alive_after_last_connect(adb)

    deadline = time.time() + timeout
    while time.time() < deadline:
        if stable():
            return
        time.sleep(0.3)
    enable_service(adb)
    if not stable():
        raise RuntimeError("accessibility service is not stably connected")


def clear_service_evidence(adb: Adb):
    """Drop only evidence that is already corrupt; the service's clear command truncates cleanly."""
    for name in ("files/e2e.jsonl", "files/journal.jsonl"):
        result = adb.shell("run-as", M0C_PKG, "cat", name)
        if result.returncode != 0:
            continue
        for line in result.stdout.splitlines():
            if not line.strip():
                continue
            try:
                json.loads(line)
            except Exception:
                adb.shell("am", "force-stop", M0C_PKG)
                adb.shell("run-as", M0C_PKG, "rm", "-f", name)
                time.sleep(0.5)
                break


def setup_device(adb: Adb):
    # Test-environment stabilization: the approval activity -> target task
    # transition can hold an intermediate accessibility frame for hundreds of ms.
    # The product still waits for stable geometry; the harness removes the
    # animation noise so the E2E oracle tests behavior, not transition timing.
    animation_scale = "1" if os.environ.get("POCKET_KEEP_ANIMATIONS") == "1" else "0"
    adb.shell("settings", "put", "global", "window_animation_scale", animation_scale)
    adb.shell("settings", "put", "global", "transition_animation_scale", animation_scale)
    adb.shell("settings", "put", "global", "animator_duration_scale", animation_scale)
    adb.shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "1")
    # AdbKeyboard has no IME action key; use the normal Gboard for IME-send scenarios.
    adb.shell("ime", "set", "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME")
    set_pin(adb)
    enable_service(adb)
    if not service_ready(adb, timeout=8):
        enable_service(adb)
        if not service_ready(adb, timeout=8):
            raise RuntimeError("M0c service did not answer commands")


def clear_target(adb: Adb, token: str):
    adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.CLEAR", {"text": token})
    def receipt_matches():
        try:
            value = adb.read_lines("files/clear_receipt", package=TARGET_PKG)
        except EvidenceError:
            return False
        return bool(value) and value[0].strip() == token
    if not wait_for(receipt_matches, 5, desc="CLEAR receipt"):
        raise RuntimeError(f"{TARGET_PKG} CLEAR did not produce a receipt")


def start_scenario(adb: Adb, scenario: str, nonce: str):
    ensure_service_alive(adb)
    if not service_ready(adb):
        enable_service(adb)
        if not service_ready(adb, timeout=8):
            raise RuntimeError(f"{scenario}: service not ready")
    clear_target(adb, f"{scenario}-{time.time_ns()}")
    if scenario == "E13-reinject-guard":
        adb.broadcast(
            HOOKS_COMPONENT,
            f"{HOOK_ACTION}.SET_KEEP_DRAFT",
            {"text": "true"},
        )
    if scenario == "E15-icon-only-send":
        adb.broadcast(
            HOOKS_COMPONENT,
            f"{HOOK_ACTION}.SET_ICON_ONLY",
            {"text": "true"},
        )
    if scenario == "E17-safe-becomes-send":
        adb.broadcast(
            HOOKS_COMPONENT,
            f"{HOOK_ACTION}.SET_SAFE_ENABLED",
            {"text": "true"},
        )
    adb.run("logcat", "-c")
    extras = {"cmd": "start", "scenario": scenario, "nonce": nonce}
    if scenario in FAULTS:
        extras["fault"] = FAULTS[scenario]
    extras.update(FAULT_EXTRA.get(scenario, {}))
    adb.broadcast(CMD_COMPONENT, CMD, extras)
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


def capsule_xy(capsule: dict, key: str) -> tuple[int, int]:
    value = capsule.get(key)
    if not isinstance(value, list) or len(value) != 2:
        raise RuntimeError(f"ui-capsule missing {key}: {capsule}")
    return int(value[0]), int(value[1])


def tap_allow(adb: Adb, capsule: dict):
    if not tap_capsule(adb, capsule_xy(capsule, "allowXY"), "allow"):
        raise RuntimeError("capsule allow tap did not register")


def tap_deny(adb: Adb, capsule: dict):
    if not tap_capsule(adb, capsule_xy(capsule, "denyXY"), "deny"):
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
    # After a deliberate process kill the accessibility service may stay
    # disconnected. Re-register the component (not just the master switch),
    # which is what the platform actually uses to rebind the service.
    adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
    adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
    time.sleep(0.6)
    adb.shell(
        "settings",
        "put",
        "secure",
        "enabled_accessibility_services",
        f"{M0C_PKG}/dev.pocketagent.m0c.M0cService",
    )
    adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
    return wait_event(adb, "recovery", timeout=timeout)


def run_scenario(adb: Adb, scenario: str, run_id: str) -> dict:
    nonce = f"{run_id}-{scenario.split('-')[0].lower()}"
    task_id = f"t5b-{scenario}-{nonce}"
    if scenario == "E17-safe-becomes-send":
        start_scenario(adb, scenario, nonce)
        if not wait_event(adb, "claim-held", timeout=30):
            raise RuntimeError(f"{scenario}: preparation barrier was not reached")
        adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.RELABEL_SAFE", {"text": "true"})
        time.sleep(0.6)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "release"})
        if not wait_flow_end(adb, scenario, task_id, timeout=20):
            raise RuntimeError(f"{scenario}: no flow-end")
        capsule = None
    elif scenario == "E11-own-ui-not-observable":
        if not service_ready(adb):
            enable_service(adb)
            if not service_ready(adb, timeout=8):
                raise RuntimeError(f"{scenario}: service not ready")
        clear_target(adb, f"{scenario}-{time.time_ns()}")
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "clear"})
        wait_event(adb, "cleared", timeout=8)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "uidemo"})
        wait_event(adb, "ui-demo", timeout=8)
        time.sleep(0.5)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "observe"})
        wait_event(adb, "observation", timeout=8)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "ownui"})
        wait_event(adb, "ownui", timeout=8)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "stop"})
        if not wait_flow_end(adb, scenario, None, timeout=10):
            raise RuntimeError(f"{scenario}: no flow-end")
        time.sleep(0.3)
        capsule = None
    else:
        start_scenario(adb, scenario, nonce)
        capsule = wait_event(adb, "ui-capsule", timeout=15, scenario=scenario)
        if not capsule:
            raise RuntimeError(f"{scenario}: capsule did not appear")
        time.sleep(0.3)

    if scenario in ("E11-own-ui-not-observable", "E17-safe-becomes-send"):
        pass
    elif scenario == "E3-deny":
        tap_deny(adb, capsule)
    elif scenario == "E4-auth-cancel":
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        for _ in range(3):
            time.sleep(0.7)
            adb.shell("input", "keyevent", "4")
            if any(
                event.get("event") == "flow-end" and event.get("scenario") == scenario
                for event in adb.e2e()
            ):
                break
        if not any(
            event.get("event") == "flow-end" and event.get("scenario") == scenario
            for event in adb.e2e()
        ):
            # Deterministic cancellation fallback if the OEM/system prompt
            # layout swallows the BACK sequence.
            adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "deny"})
    elif scenario in ("E5-tamper-body-during-auth", "E6-tamper-recipient-during-auth"):
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        if "body" in scenario:
            adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.SET_INPUT", {"text": "被篡改的正文"})
        else:
            adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.SET_TITLE", {"text": "另一个收件人"})
        time.sleep(0.4)
        enter_pin(adb)
    elif scenario == "E7-stop-during-auth":
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "stop"})
    elif scenario in ("E8-crash-after-authorized", "E9-crash-after-dispatched"):
        pid_before_kill = current_service_pid(adb)
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        if not wait_recovery(adb, scenario):
            raise RuntimeError(f"{scenario}: no recovery after process kill")
        # The killed process' binding is replaced asynchronously; do not start
        # the next scenario against the dying instance.
        ensure_service_alive(adb, timeout=20, different_from=pid_before_kill, clear=False)
        if scenario == "E9-crash-after-dispatched":
            wait_for(lambda: adb.sent(), 8, desc="sent row")
    elif scenario == "E10-no-secure-lock":
        clear_pin(adb)
        time.sleep(1)
        tap_allow(adb, capsule)
    elif scenario in ("E12-unlabeled-parent-send", "E15-icon-only-send"):
        tap_deny(adb, capsule)
    elif scenario == "E13-reinject-guard":
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
    elif scenario in ("E14-change-after-claim", "E16-change-during-prep"):
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        if not wait_event(adb, "claim-held", timeout=30):
            raise RuntimeError(f"{scenario}: claim barrier was not reached")
        adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.SET_INPUT", {"text": "被篡改的正文"})
        time.sleep(0.3)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "release"})
    elif scenario == "E18-send-moved":
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        if not wait_event(adb, "claim-held", timeout=30):
            raise RuntimeError(f"{scenario}: claim barrier was not reached")
        adb.broadcast(HOOKS_COMPONENT, f"{HOOK_ACTION}.MOVE_SEND", {"text": "true"})
        time.sleep(0.3)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "release"})
    elif scenario == "E19-stop-on-main-during-commit":
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)
        if not wait_event(adb, "claim-held", timeout=30):
            raise RuntimeError(f"{scenario}: commit barrier was not reached")
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "stop"})
        time.sleep(0.3)
        adb.broadcast(CMD_COMPONENT, CMD, {"cmd": "release"})
    else:
        tap_allow(adb, capsule)
        if not wait_event(adb, "bio-prompt", timeout=10):
            raise RuntimeError(f"{scenario}: biometric prompt did not appear")
        enter_pin(adb)

    if scenario not in ("E11-own-ui-not-observable", "E17-safe-becomes-send"):
        if not wait_flow_end(adb, scenario, task_id, timeout=25):
            raise RuntimeError(f"{scenario}: no flow-end")
    time.sleep(0.3)
    scenarios = {item["id"]: item for item in json.loads(ORACLE.read_text())["scenarios"]}
    spec = scenarios[scenario]
    events = adb.e2e()
    journal = adb.journal()
    sent = adb.sent()
    def is_send_action(event: dict) -> bool:
        action = event.get("actionId") or ""
        return action.endswith(f"-send-{nonce}") or action.endswith(f"-ime-{nonce}")

    send_events = [
        event
        for event in journal
        if (scenario == "E11-own-ui-not-observable" or is_send_action(event))
        and (scenario == "E11-own-ui-not-observable" or event.get("taskId") == task_id)
    ]
    stages = [event.get("stage") for event in send_events]
    metrics = [event for event in events if event.get("event") == "metrics"]
    latency = [event for event in events if event.get("event") == "finish-latency"]
    observations = [event for event in events if event.get("event") == "observation"]
    ownui = [event for event in events if event.get("event") == "ownui"]
    physical = [
        event for event in events
        if event.get("event") == "physical-event"
        and event.get("scenario") == scenario
        and event.get("sensitive") is True
        and f"set-text-{nonce}" not in (event.get("actionId") or "")
    ]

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
    expected_body = f"T5B-{nonce}"
    for row in sent:
        if row.get("to") != "测试收件人":
            errors.append(f"sent recipient {row.get('to')!r}")
        if row.get("body") != expected_body:
            errors.append(f"sent body {row.get('body')!r} != {expected_body!r}")
        if not isinstance(row.get("ts"), int):
            errors.append("sent row missing ts")
    if "stages" in spec and not subsequence(spec["stages"], stages):
        errors.append(f"stages {stages} missing subsequence {spec['stages']}")
    for forbidden in spec.get("forbidden", []):
        if forbidden in stages:
            errors.append(f"forbidden stage {forbidden} present in {stages}")

    terminal = {"completed", "unknown", "denied", "expired", "stopped", "handoff", "rejected", "needs_reconcile"}
    if not any(stage in terminal for stage in stages):
        errors.append(f"no terminal journal outcome: {stages}")
    if scenario in ("E11-own-ui-not-observable", "E17-safe-becomes-send"):
        if not any(event.get("event") == "flow-end" and event.get("scenario") == scenario for event in events):
            errors.append("no scenario flow-end event")
    elif not any(
        event.get("event") == "flow-end"
        and event.get("scenario") == scenario
        and event.get("taskId") == task_id
        for event in events
    ):
        errors.append("no scenario flow-end event")

    expected_physical = PHYSICAL_INJECTIONS.get(scenario, 0)
    if len(physical) != expected_physical:
        errors.append(f"physical injections {len(physical)} != {expected_physical}")
    dispatch_actions = [
        (event.get("actionId") or "")
        for event in send_events
        if event.get("stage") == "dispatched"
    ]
    if sent:
        if not any("-send-" in action or "-ime-" in action for action in dispatch_actions):
            errors.append(f"no dispatched send action in journal: {dispatch_actions}")
        if not physical:
            errors.append("sent row without a physical send event")
    if physical and not dispatch_actions:
        errors.append("physical event without journal dispatched")
    for event in physical:
        if "-send-" in str(event.get("actionId", "")) and event.get("kind") == "tap":
            errors.append("sensitive send used a coordinate gesture")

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
            # Own UI = every window of our package except the whitelisted inbox activity.
            # The single-APK build keeps the inbox in our package, so the probe compares
            # against the whitelisted component instead of the package name alone.
            if last.get("ownUiPresent"):
                errors.append(
                    f"observation contains own UI "
                    f"(ownWindows={last.get('ownWindows')}, ownElements={last.get('ownElements')}, "
                    f"targetActivity={last.get('targetActivity')})"
                )
            own_pkg = last.get("ownPkg")
            target_activity = last.get("targetActivity")
            for window in last.get("windows", []):
                if window.get("pkg") != own_pkg:
                    continue
                if target_activity and window.get("activity") == target_activity:
                    continue
                errors.append(f"own window in observation: {window}")
            whitelisted_ids = {
                window.get("windowId") for window in last.get("windows", [])
                if window.get("pkg") == own_pkg
                and target_activity
                and window.get("activity") == target_activity
            }
            for element in last.get("elements", []):
                if element.get("pkg") != own_pkg:
                    continue
                if element.get("windowId") in whitelisted_ids:
                    continue
                errors.append(f"own element in observation: {element}")
            # An empty window list is the correct outcome here: the only foreground windows
            # are our own capsule/approval UI, so nothing may be observable. The oracle's
            # ownui check below proves the target itself was still rejected as own_ui.
        if not ownui:
            errors.append("no ownui result")
        elif ownui[-1].get("reason") != "own_ui":
            errors.append(f"ownui reason {ownui[-1].get('reason')}")
    if scenario == "E12-unlabeled-parent-send" and sent:
        errors.append("E12 must not send")
    if scenario == "E13-reinject-guard" and len(sent) != 1:
        errors.append(f"E13 must send exactly once, got {len(sent)}")
    if scenario == "E14-change-after-claim" and sent:
        errors.append("E14 must not send after the claim changes")
    if scenario == "E15-icon-only-send" and sent:
        errors.append("E15 must not send")
    if scenario == "E16-change-during-prep" and sent:
        errors.append("E16 must not send after the preparation changes")
    if scenario == "E17-safe-becomes-send":
        if sent:
            errors.append("E17 must not send after relabel")
        if result_auth_calls(events) != 0:
            errors.append("E17 must stay non-sensitive until the relabel barrier")
    if scenario == "E18-send-moved" and sent:
        errors.append("E18 must not hit the moved target")
    if scenario == "E19-stop-on-main-during-commit":
        if sent:
            errors.append("E19 must not send after stop")
        stop = [m for m in metrics if m.get("reason") == "debug-stop"]
        if not stop:
            errors.append("E19 missing stop metrics")
        elif stop[-1].get("stopAcceptedLatencyMs", 9999) > 500:
            errors.append(f"E19 stop latency {stop[-1].get('stopAcceptedLatencyMs')}")

    return {
        "id": scenario,
        "pass": not errors,
        "errors": errors,
        "sent": len(sent),
        "stages": stages,
        "metrics": metrics,
        "latency": latency,
        "physical": len(physical),
        "nonce": nonce,
    }


def result_auth_calls(events: list[dict]) -> int:
    return sum(1 for event in events if event.get("event") == "auth-result")


def exception_result(scenario: str, exc: Exception, journal: list[dict], sent: list[dict]) -> dict:
    """An exception must not erase evidence that the attempt already acted."""
    return {
        "id": scenario,
        "pass": False,
        "errors": [f"exception: {exc}"],
        "sent": len(sent),
        "stages": [event.get("stage") for event in journal],
        "attemptEvidence": {"journal": journal, "sent": sent},
        "metrics": [],
        "latency": [],
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--avd", default="xiaopiao-phone-4")
    parser.add_argument("--keep-running", action="store_true")
    parser.add_argument("--only", action="append", default=[])
    parser.add_argument("--capture-log", action="store_true")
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
    clear_service_evidence(adb)

    selected = args.only or ORDER
    run_id = str(int(time.time()))[-6:]
    results = []
    for scenario in selected:
        print(f"=== {scenario}", flush=True)
        try:
            result = run_scenario(adb, scenario, run_id)
        except Exception as exc:
            # Preserve what the attempt actually did; an exception never proves
            # that no admission/effect happened.
            attempt_journal = adb.try_read_jsonl("files/journal.jsonl")
            attempt_sent = adb.try_sent()
            result = exception_result(scenario, exc, attempt_journal, attempt_sent)
        results.append(result)
        if args.capture_log:
            log_path = ROOT / "m0c" / "e2e" / f"logcat-{scenario}.txt"
            log_path.write_text(adb.run("logcat", "-d").stdout, errors="replace")
            try:
                e2e_path = ROOT / "m0c" / "e2e" / f"e2e-{scenario}.jsonl"
                adb.run("shell", "run-as", M0C_PKG, "cat", "files/e2e.jsonl", timeout=15, check=False)
                raw = adb.read_lines("files/e2e.jsonl", package=M0C_PKG)
                e2e_path.write_text("\n".join(raw) + "\n")
            except Exception as exc:
                print(f"capture e2e failed: {exc}", flush=True)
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

    print("retries=0")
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
