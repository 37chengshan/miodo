#!/usr/bin/env python3
"""M1 E2E: two clean default runs + plan_running A/B on one emulator."""
import sys, time, xml.etree.ElementTree
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import json
import run_e2e as base

APP_PKG = "dev.pocketagent.appui.proto"
MAIN = f"{APP_PKG}/dev.pocketagent.appui.MainActivity"
SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5556"
if not SERIAL.startswith("emulator-"):
    raise SystemExit(f"refusing non-emulator serial: {SERIAL}")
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
        adb.run("logcat", "-c", check=True)
        adb.shell("settings", "put", "secure", "accessibility_enabled", "0", check=True)
        adb.shell("settings", "delete", "secure", "enabled_accessibility_services", check=True)
        gone_deadline = time.time() + 10
        while time.time() < gone_deadline:
            live = adb.shell("dumpsys", "accessibility").stdout
            if "Bound services:{}" in live.replace(" ", "") or f"{APP_PKG}/dev.pocketagent.m0c.M0cService" not in live:
                break
            time.sleep(0.3)
        time.sleep(0.6)
        adb.shell("settings", "put", "secure", "enabled_accessibility_services", component)
        adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
        deadline = time.time() + 8
        while time.time() < deadline:
            log = adb.run("logcat", "-d", "-s", "M0C:I").stdout
            lines = log.splitlines()
            last_connect = max((i for i, l in enumerate(lines) if f"svc-connected pkg={APP_PKG}" in l), default=-1)
            last_destroy = max((i for i, l in enumerate(lines) if "svc-destroy" in l), default=-1)
            if last_connect > last_destroy:
                return
            time.sleep(0.4)
    raise AssertionError("appui accessibility service did not connect")

def clear_app_evidence(adb):
    adb.shell("am", "force-stop", APP_PKG, check=True)
    for name in ("files/e2e.jsonl", "files/journal.jsonl", "files/probe.txt"):
        adb.shell("run-as", APP_PKG, "rm", "-f", name, check=True)
        exists = adb.shell("run-as", APP_PKG, "ls", name)
        if exists.returncode == 0:
            raise AssertionError(f"evidence {name} still present after cleanup")
        if "No such file" not in exists.stderr:
            raise AssertionError(f"cannot prove {name} is absent: {exists.stderr.strip()!r}")


EXPECTED_BODY = "给测试收件人发消息"
EXPECTED_TO = "测试收件人"


def target_draft(adb):
    """Fresh, parsed hierarchy of the target editor; fails instead of silently passing."""
    adb.shell("rm", "-f", "/sdcard/m1_draft.xml", check=True)
    dump = adb.shell("uiautomator", "dump", "/sdcard/m1_draft.xml")
    if dump.returncode != 0 or "dumped to" not in dump.stdout:
        raise AssertionError(f"uiautomator dump failed: {dump.stdout.strip()!r} {dump.stderr.strip()!r}")
    raw = adb.shell("cat", "/sdcard/m1_draft.xml")
    if raw.returncode != 0 or "<hierarchy" not in raw.stdout:
        raise AssertionError("uiautomator produced no parseable hierarchy")
    try:
        root = xml.etree.ElementTree.fromstring(raw.stdout)
    except xml.etree.ElementTree.ParseError as exc:
        raise AssertionError(f"cannot parse hierarchy: {exc}") from exc
    for node in root.iter("node"):
        if node.get("resource-id") == "dev.pocketagent.m0target:id/input":
            return node.get("text") or ""
    raise AssertionError("target editor dev.pocketagent.m0target:id/input not found in draft")


def sent_snapshot(adb):
    return adb.sent()


def assert_clean_target(adb, label, expect_sent):
    draft = target_draft(adb)
    require("1234" not in draft, f"{label}: PIN residue in target draft: {draft!r}")
    rows = sent_snapshot(adb)
    bodies = [row.get("body") for row in rows]
    tos = [row.get("to") for row in rows]
    require(len(rows) == expect_sent, f"{label}: sent {len(rows)} != {expect_sent}: {rows}")
    require(all(body == EXPECTED_BODY for body in bodies), f"{label}: unexpected sent bodies {bodies}")
    require(all(to == EXPECTED_TO for to in tos), f"{label}: unexpected recipients {tos}")
    require("1234" not in bodies, f"{label}: PIN was typed into the target: {bodies}")
    return rows


def require(condition, message):
    """assert that survives python -O."""
    if not condition:
        raise AssertionError(message)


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
    require(isinstance(xy, list) and len(xy) == 2, "capsule missing allowXY")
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
    """Focused window must be the BiometricPrompt window OWNED by com.android.systemui.

    Focus comes from `dumpsys window`; ownership comes from the matching Window # section
    of `dumpsys window windows`, because the former does not print the owner package.
    """
    focus_lines = [
        line.strip()
        for line in adb.shell("dumpsys", "window").stdout.splitlines()
        if "mCurrentFocus" in line
    ]
    focus = focus_lines[-1] if focus_lines else ""
    if "BiometricPrompt" not in focus or "Window{" not in focus:
        return ""
    token = focus.split("Window{", 1)[1].split("}", 1)[0].split()[0]
    sections = adb.shell("dumpsys", "window", "windows").stdout.splitlines()
    header = ""
    for index, line in enumerate(sections):
        if line.strip().startswith("Window #") and token in line:
            header = line.strip()
            for follower in sections[index:index + 12]:
                if "package=" in follower:
                    owner = follower.split("package=", 1)[1].split()[0]
                    return header if owner == "com.android.systemui" and "BiometricPrompt" in header else ""
            return ""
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
    if not credential_window(adb):
        raise AssertionError(f"refusing PIN: credential window not focused (focus={current_focus(adb)!r})")
    adb.shell("input", "text", "1234", check=True)
    time.sleep(0.4)
    if not credential_window(adb):
        raise AssertionError(f"credential window lost before Enter (focus={current_focus(adb)!r})")
    adb.shell("input", "keyevent", "66", check=True)
    time.sleep(PIN_SETTLE_SECONDS)


def tap_deny_app(adb, cap):
    xy = cap.get("denyXY")
    require(isinstance(xy, list) and len(xy) == 2, "capsule missing denyXY")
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
    require(app_event(adb, "bio-prompt", timeout=15), "biometric prompt missing")
    wait_auth_window(adb)
    time.sleep(BIO_SETTLE_SECONDS)
    enter_pin_guarded(adb)


def run_scoped_events(adb, task_id):
    return [e for e in app_events(adb) if e.get("taskId") in (None, task_id)]


def assert_auth_before_dispatch(adb, cap):
    approval_id = cap.get("approvalId")
    require(bool(approval_id), "capsule missing approvalId")
    events = app_events(adb)
    auth = [
        i for i, e in enumerate(events)
        if e.get("event") == "auth-result" and e.get("approvalId") == approval_id and e.get("result") == "SUCCESS"
    ]
    dispatch = [
        i for i, e in enumerate(events)
        if e.get("event") == "physical-event" and e.get("sensitive") is True
    ]
    require(bool(auth), f"no SUCCESS auth-result for {approval_id}")
    require(bool(dispatch), "no sensitive dispatch recorded")
    require(auth[-1] < dispatch[0], "dispatch happened before authentication succeeded")


def assert_no_sensitive_dispatch(adb):
    dispatch = [e for e in app_events(adb) if e.get("event") == "physical-event" and e.get("sensitive") is True]
    require(not dispatch, f"deny: sensitive dispatch happened: {dispatch}")


def one_default(adb, run: str):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-{run}-{time.time_ns()}")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    require(cap, f"{run}: capsule missing")
    waiting = wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS)
    require("WAITING=Approve" in waiting, f"{run}: probe never showed WAITING=Approve: {waiting}")
    tap_allow_app(adb, cap)
    approve(adb, cap)
    require(wait_app_flow(adb, FLOW_TIMEOUT), f"{run}: no flow-end")
    done = wait_probe(adb, "STATE=Done")
    require("STATE=Done" in done and "WAITING=none" in done, f"{run}: probe not Done: {done}")
    require(cap.get("recipient") == EXPECTED_TO, f"{run}: capsule recipient {cap.get('recipient')!r}")
    assert_auth_before_dispatch(adb, cap)
    rows = assert_clean_target(adb, run, expect_sent=1)
    require(len(rows) == 1, f"{run}: sent {len(rows)} != 1: {rows}")
    print(f"PASS default {run}: sent=1 probe=Done waiting=none")


def one_deny(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-deny-{time.time_ns()}")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    require(cap, "deny: capsule missing")
    require("WAITING=Approve" in wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS), "deny: not waiting")
    tap_deny_app(adb, cap)
    require(wait_app_flow(adb, FLOW_TIMEOUT), "deny: no flow-end")
    done = wait_probe(adb, "STATE=Stopped")
    require("STATE=Stopped" in done, f"deny: probe not Stopped: {done}")
    require(cap.get("recipient") == EXPECTED_TO, f"deny: capsule recipient {cap.get('recipient')!r}")
    assert_clean_target(adb, "deny", expect_sent=0)
    assert_no_sensitive_dispatch(adb)
    print("PASS deny: sent=0 probe=Stopped")


def plan_running(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    base.clear_target(adb, f"m1e2e-ab-{time.time_ns()}")
    adb.run("logcat", "-c")
    adb.shell("am", "start", "-n", MAIN, "--ez", "fixedPlanner", "true",
              "--ez", "skipWelcome", "true", "--ez", "autoSend", "true", "--ez", "bStart", "true")
    cap = app_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    require(cap, "A/B: A capsule missing")
    require("WAITING=Approve" in wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS), "A/B: A not waiting")
    # ProbeActivity sends B from inside the agent package (signature permission holder)
    # when it observes A waiting; wait for the rejection to land.
    time.sleep(2.0)
    events = app_events(adb)
    require(any(e.get("event") == "command-rejected" and e.get("reason") == "plan_running" for e in events), "A/B: no e2e command-rejected plan_running")
    rejected = wait_probe(adb, "LAST_REJECTED=B")
    require("LAST_REJECTED=B" in rejected, f"A/B: probe missing LAST_REJECTED=B: {rejected}")
    still = probe(adb)
    require("WAITING=Approve" in still, "A/B: B wrongly changed A's waiting state")
    tap_allow_app(adb, cap)
    approve(adb, cap)
    require(wait_app_flow(adb, FLOW_TIMEOUT), "A/B: A no flow-end")
    done = wait_probe(adb, "STATE=Done")
    require("STATE=Done" in done, f"A/B: A result bad: {done}")
    require(cap.get("recipient") == EXPECTED_TO, f"A/B: capsule recipient {cap.get('recipient')!r}")
    assert_auth_before_dispatch(adb, cap)
    assert_clean_target(adb, "A/B", expect_sent=1)
    print("PASS plan_running: rejected runId=B, A sent=1")


if __name__ == "__main__":
    adb = base.Adb(SERIAL)
    base.set_pin(adb)
    enable_app_engine(adb)
    one_default(adb, "run1")
    one_default(adb, "run2")
    one_deny(adb)
    plan_running(adb)
