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
    """Tolerant poll used only for progress; final assertions use app_events_strict()."""
    try:
        return app_events_strict(adb)
    except base.EvidenceError:
        return []


def app_events_strict(adb):
    return [json.loads(line) for line in adb.read_lines("files/e2e.jsonl", package=APP_PKG) if line.strip()]


def app_journal(adb):
    return [json.loads(line) for line in adb.read_lines("files/journal.jsonl", package=APP_PKG) if line.strip()]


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
        component = f"{APP_PKG}/dev.pocketagent.m0c.M0cService"
        gone_deadline = time.time() + 10
        while time.time() < gone_deadline:
            dump = adb.shell("dumpsys", "accessibility", check=True)
            if dump.returncode != 0:
                raise AssertionError(f"accessibility dump failed: {dump.stderr.strip()}")
            bound = ""
            for line in dump.stdout.splitlines():
                if "Bound services:" in line:
                    bound = line
            if component not in bound:
                break
            time.sleep(0.3)
        else:
            raise AssertionError(f"old accessibility binding for {component} never went away")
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
INBOX_ACTIVITY = f"{APP_PKG}/dev.pocketagent.appui.inbox.InboxActivity"
INBOX_PKG = APP_PKG


def clear_inbox(adb, token):
    # force-stop puts the app in STOPPED state; an explicit broadcast needs this flag.
    adb.shell(
        "am", "broadcast", "-n", f"{APP_PKG}/dev.pocketagent.appui.inbox.InboxTestHooks",
        "-a", "dev.pocketagent.m0target.CLEAR", "-f", "32",
        "--es", "text", token, check=True,
    )
    deadline = time.time() + 5
    while time.time() < deadline:
        receipt = adb.shell("run-as", APP_PKG, "cat", "files/clear_receipt")
        if receipt.returncode == 0 and receipt.stdout.strip() == token:
            return
        time.sleep(0.2)
    raise AssertionError("inbox CLEAR receipt missing")


def inbox_sent(adb):
    """The bundled inbox writes sent.jsonl in our own package."""
    lines = adb.read_lines("files/sent.jsonl", package=INBOX_PKG)
    return [json.loads(line) for line in lines if line.strip()]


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
        if node.get("resource-id") in (
            "dev.pocketagent.m0target:id/input",
            f"{APP_PKG}:id/input",
        ):
            return node.get("text") or ""
    raise AssertionError("target editor dev.pocketagent.m0target:id/input not found in draft")


def sent_snapshot(adb):
    return inbox_sent(adb)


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


def window_snapshot(adb):
    """ONE checked WindowManager snapshot: (focus token, owners, window names)."""
    # `dumpsys window` carries BOTH mCurrentFocus and the WINDOW MANAGER WINDOWS sections,
    # so focus and ownership are read from one consistent snapshot.
    result = adb.shell("dumpsys", "window", check=True)
    if result.returncode != 0:
        raise AssertionError(f"window dump failed: {result.stderr.strip()}")
    lines = result.stdout.splitlines()
    focus = ""
    for line in lines:
        if "mCurrentFocus" in line:
            focus = line.strip()
    if "Window{" not in focus:
        return "", {}, {}
    token = focus.split("Window{", 1)[1].split("}", 1)[0].split()[0]
    owners = {}
    names = {}
    current = ""
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("Window #") and "Window{" in stripped:
            inner = stripped.split("Window{", 1)[1].split("}", 1)[0].split()
            current = inner[0]
            names[current] = inner[-1]
        elif current and stripped.startswith("mOwnerUid=") and "package=" in stripped:
            owners[current] = stripped.split("package=", 1)[1].split()[0]
            current = ""
    return token, owners, names


def credential_window(adb):
    """Focus and owner come from the same snapshot, so a window swap cannot slip between them."""
    token, owners, names = window_snapshot(adb)
    if not token:
        return ""
    if owners.get(token) != "com.android.systemui":
        return ""
    if names.get(token) != "BiometricPrompt":
        return ""
    return token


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


def approved_action_id(adb, approval_id):
    for event in app_journal(adb):
        if event.get("stage") == "approval_requested" and event.get("detail", {}).get("approvalId") == approval_id:
            return event.get("actionId"), event.get("taskId")
    return None, None


def assert_auth_before_dispatch(adb, cap):
    approval_id = cap.get("approvalId")
    require(bool(approval_id), "capsule missing approvalId")
    action_id, task_id = approved_action_id(adb, approval_id)
    require(bool(action_id), f"journal has no approval_requested for {approval_id}")
    events = app_events_strict(adb)
    auth = [
        i for i, e in enumerate(events)
        if e.get("event") == "auth-result" and e.get("approvalId") == approval_id and e.get("result") == "SUCCESS"
    ]
    require(bool(auth), f"no SUCCESS auth-result for {approval_id}")
    admissions = [
        i for i, e in enumerate(events)
        if e.get("event") == "admission-entry" and e.get("actionId") == action_id
    ]
    dispatches = [
        e for e in events
        if e.get("event") == "physical-event" and e.get("actionId") == action_id
    ]
    require(len(admissions) == 1, f"expected one admission for {action_id}, got {len(admissions)}")
    require(len(dispatches) == 1, f"expected one dispatch for {action_id}, got {len(dispatches)}")
    require("send" in action_id, f"approved action is not the send: {action_id}")
    require(auth[-1] < admissions[0], "admission happened before authentication succeeded")


def assert_denied_never_dispatched(adb, approval_id):
    action_id, _ = approved_action_id(adb, approval_id)
    require(bool(action_id), f"journal has no approval_requested for {approval_id}")
    events = app_events_strict(adb)
    require(any(e.get("event") == "flow-end" for e in events), "deny: no terminal flow-end in final snapshot")
    for e in events:
        if e.get("actionId") == action_id and e.get("event") == "physical-event":
            raise AssertionError(f"deny: physical event for denied send {action_id}: {e}")
        if e.get("event") == "admission-entry" and e.get("actionId") == action_id:
            raise AssertionError(f"deny: admission for denied send {action_id}")
    stages = [e.get("stage") for e in app_journal(adb) if e.get("actionId") == action_id]
    if "authorized" in stages or "dispatched" in stages:
        raise AssertionError(f"deny: journal advanced the denied send: {stages}")


def one_default(adb, run: str):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    clear_inbox(adb, f"m1e2e-{run}-{time.time_ns()}")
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
    rows = assert_clean_target(adb, run, expect_sent=1)
    assert_auth_before_dispatch(adb, cap)
    require(len(rows) == 1, f"{run}: sent {len(rows)} != 1: {rows}")
    print(f"PASS default {run}: sent=1 probe=Done waiting=none")


def one_deny(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    clear_inbox(adb, f"m1e2e-deny-{time.time_ns()}")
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
    assert_denied_never_dispatched(adb, cap.get("approvalId"))
    print("PASS deny: sent=0 probe=Stopped")


def plan_running(adb):
    clear_app_evidence(adb)
    enable_app_engine(adb)
    clear_inbox(adb, f"m1e2e-ab-{time.time_ns()}")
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
    assert_clean_target(adb, "A/B", expect_sent=1)
    assert_auth_before_dispatch(adb, cap)
    print("PASS plan_running: rejected runId=B, A sent=1")


if __name__ == "__main__":
    adb = base.Adb(SERIAL)
    base.set_pin(adb)
    enable_app_engine(adb)
    one_default(adb, "run1")
    one_default(adb, "run2")
    one_deny(adb)
    plan_running(adb)
