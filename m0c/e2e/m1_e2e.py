#!/usr/bin/env python3
"""M1 E2E: two clean default runs + plan_running A/B on one emulator."""
import sys, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import json
import run_e2e as base

APP_PKG = "dev.pocketagent.appui.proto"
MAIN = f"{APP_PKG}/dev.pocketagent.appui.MainActivity"
SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5556"
CAPSULE_TIMEOUT = 60
BIO_SETTLE_SECONDS = 2.0
PIN_SETTLE_SECONDS = 2.0
FLOW_TIMEOUT = 60
PROBE_WAIT_SECONDS = 6.0
# From the capsule to the approval request the engine still focuses, types and waits for the screen to settle.
APPROVAL_WAIT_SECONDS = 30.0




def app_events(adb):
    try:
        return [json.loads(line) for line in adb.read_lines("files/e2e.jsonl", package=APP_PKG) if line.strip()]
    except base.EvidenceError:
        return []


def app_event(adb, name, timeout=20.0, scenario=None):
    deadline = time.time() + timeout
    while time.time() < deadline:
        for event in app_events(adb):
            if event.get("event") == name and (scenario is None or event.get("scenario") == scenario):
                return event
        time.sleep(0.2)
    return None


def wait_app_flow(adb, timeout=60.0):
    return app_event(adb, "flow-end", timeout=timeout, scenario="M1-send")


def enable_app_engine(adb):
    component = f"{APP_PKG}/dev.pocketagent.m0c.M0cService"
    for _ in range(4):
        adb.run("logcat", "-c")
        adb.shell("settings", "put", "secure", "accessibility_enabled", "0")
        adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
        time.sleep(0.6)
        adb.shell("settings", "put", "secure", "enabled_accessibility_services", component)
        adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
        deadline = time.time() + 8
        while time.time() < deadline:
            log = adb.run("logcat", "-d", "-s", "M0C:I").stdout
            if f"svc-connected pkg={APP_PKG}" in log:
                return
            time.sleep(0.4)
    raise AssertionError("appui accessibility service did not connect")

def clear_app_evidence(adb):
    adb.shell("am", "force-stop", APP_PKG)
    for name in ("files/e2e.jsonl", "files/journal.jsonl", "files/probe.txt"):
        adb.shell("run-as", APP_PKG, "rm", "-f", name)
        exists = adb.shell("run-as", APP_PKG, "ls", name)
        assert exists.returncode != 0, f"evidence {name} still present after cleanup"


EXPECTED_BODY = "给测试收件人发消息"


def assert_clean_target(adb, label):
    bodies = [row.get("body") for row in adb.sent()]
    assert all(body == EXPECTED_BODY for body in bodies), f"{label}: unexpected sent bodies {bodies}"
    assert "1234" not in bodies, f"{label}: PIN was typed into the target: {bodies}"
    draft = adb.shell("uiautomator", "dump", "/dev/tty").stdout
    assert "1234" not in draft, f"{label}: PIN residue in target draft"


def probe(adb):
    out = adb.shell("run-as", APP_PKG, "cat", "files/probe.txt")
    return out.stdout if out.returncode == 0 else ""


def wait_probe(adb, needle, timeout=PROBE_WAIT_SECONDS):
    deadline = time.time() + timeout
    while time.time() < deadline:
        text = probe(adb)
        if needle in text:
            return text
        time.sleep(0.2)
    return probe(adb)


def tap_allow_app(adb, cap):
    xy = cap.get("allowXY")
    assert isinstance(xy, list) and len(xy) == 2, "capsule missing allowXY"
    for _ in range(4):
        adb.shell("input", "tap", int(xy[0]), int(xy[1]))
        deadline = time.time() + 1.5
        while time.time() < deadline:
            if any(e.get("event") == "capsule-tap" and e.get("action") == "allow" for e in app_events(adb)):
                return
            time.sleep(0.2)
        time.sleep(0.4)
    raise AssertionError("capsule allow tap did not register")


def current_focus(adb):
    focus = ""
    for line in adb.shell("dumpsys", "window").stdout.splitlines():
        if "mCurrentFocus" in line:
            focus = line.strip()
    return focus


def credential_window(adb):
    for line in adb.shell("dumpsys", "window").stdout.splitlines():
        if "mCurrentFocus" in line and "BiometricPrompt" in line:
            return line.strip()
    return ""


def wait_auth_window(adb, timeout=30.0):
    """Only the system credential (BiometricPrompt) window may receive PIN keys."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        focus = credential_window(adb)
        if focus:
            return focus
        time.sleep(0.25)
    raise AssertionError(f"credential window never took focus; last mCurrentFocus={current_focus(adb)!r}")


def enter_pin_guarded(adb):
    assert credential_window(adb), f"refusing PIN: credential window lost (focus={current_focus(adb)!r})"
    adb.shell("input", "text", "1234")
    time.sleep(0.4)
    assert credential_window(adb), "credential window lost before submitting PIN"
    adb.shell("input", "keyevent", "66")
    time.sleep(PIN_SETTLE_SECONDS)


def tap_deny_app(adb, cap):
    xy = cap.get("denyXY")
    assert isinstance(xy, list) and len(xy) == 2, "capsule missing denyXY"
    for _ in range(4):
        adb.shell("input", "tap", int(xy[0]), int(xy[1]))
        deadline = time.time() + 1.5
        while time.time() < deadline:
            if any(e.get("event") == "capsule-tap" and e.get("action") == "deny" for e in app_events(adb)):
                return
            time.sleep(0.2)
        time.sleep(0.4)
    raise AssertionError("capsule deny tap did not register")


def approve(adb, cap):
    assert app_event(adb, "bio-prompt", timeout=15), "biometric prompt missing"
    wait_auth_window(adb)
    time.sleep(BIO_SETTLE_SECONDS)
    enter_pin_guarded(adb)


def one_default(adb, run: str):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-{run}-{time.time_ns()}")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    assert cap, f"{run}: capsule missing"
    waiting = wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS)
    assert "WAITING=Approve" in waiting, f"{run}: probe never showed WAITING=Approve: {waiting}"
    tap_allow_app(adb, cap)
    approve(adb, cap)
    assert wait_app_flow(adb, FLOW_TIMEOUT), f"{run}: no flow-end"
    done = wait_probe(adb, "STATE=Done")
    assert "STATE=Done" in done and "WAITING=none" in done, f"{run}: probe not Done: {done}"
    assert_clean_target(adb, run)
    sent = adb.sent()
    assert len(sent) == 1, f"{run}: sent {len(sent)} != 1: {sent}"
    print(f"PASS default {run}: sent=1 probe=Done waiting=none")


def one_deny(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-deny-{time.time_ns()}")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    assert cap, "deny: capsule missing"
    assert "WAITING=Approve" in wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS), "deny: not waiting"
    tap_deny_app(adb, cap)
    assert wait_app_flow(adb, FLOW_TIMEOUT), "deny: no flow-end"
    done = wait_probe(adb, "STATE=Stopped")
    assert "STATE=Stopped" in done, f"deny: probe not Stopped: {done}"
    assert_clean_target(adb, "deny")
    assert len(adb.sent()) == 0, f"deny: sent {len(adb.sent())}"
    print("PASS deny: sent=0 probe=Stopped")


def plan_running(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-ab-{time.time_ns()}")
    adb.run("logcat", "-c")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true", "--ez", "bStart", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    assert cap, "A/B: A capsule missing"
    assert "WAITING=Approve" in wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS), "A/B: A not waiting"
    # ProbeActivity sends B from inside the agent package (signature permission holder)
    # when it observes A waiting; wait for the rejection to land.
    time.sleep(2.0)
    events = app_events(adb)
    assert any(e.get("event") == "command-rejected" and e.get("reason") == "plan_running" for e in events), "A/B: no e2e command-rejected plan_running"
    rejected = wait_probe(adb, "LAST_REJECTED=B")
    assert "LAST_REJECTED=B" in rejected, f"A/B: probe missing LAST_REJECTED=B: {rejected}"
    still = probe(adb)
    assert "WAITING=Approve" in still, "A/B: B wrongly changed A's waiting state"
    tap_allow_app(adb, cap)
    approve(adb, cap)
    assert wait_app_flow(adb, FLOW_TIMEOUT), "A/B: A no flow-end"
    done = wait_probe(adb, "STATE=Done")
    assert "STATE=Done" in done and len(adb.sent()) == 1, f"A/B: A result bad: {done} sent={adb.sent()}"
    assert_clean_target(adb, "A/B")
    print("PASS plan_running: rejected runId=B, A sent=1")


if __name__ == "__main__":
    adb = base.Adb(SERIAL)
    base.set_pin(adb)
    enable_app_engine(adb)
    one_default(adb, "run1")
    one_default(adb, "run2")
    one_deny(adb)
    plan_running(adb)
