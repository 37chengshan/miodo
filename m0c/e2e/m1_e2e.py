#!/usr/bin/env python3
"""M1 E2E: two clean default runs + plan_running A/B on one emulator."""
import sys, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_e2e as base

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5556"
CAPSULE_TIMEOUT = 60
BIO_SETTLE_SECONDS = 2.0
PIN_SETTLE_SECONDS = 2.0
FLOW_TIMEOUT = 60
PROBE_WAIT_SECONDS = 6.0
# From the capsule to the approval request the engine still focuses, types and waits for the screen to settle.
APPROVAL_WAIT_SECONDS = 30.0


def probe(adb):
    out = adb.shell("run-as", "dev.pocketagent.agentdemo", "cat", "files/probe.txt")
    return out.stdout if out.returncode == 0 else ""


def wait_probe(adb, needle, timeout=PROBE_WAIT_SECONDS):
    deadline = time.time() + timeout
    while time.time() < deadline:
        text = probe(adb)
        if needle in text:
            return text
        time.sleep(0.2)
    return probe(adb)


def approve(adb, cap):
    assert base.wait_event(adb, "bio-prompt", timeout=15), "biometric prompt missing"
    time.sleep(BIO_SETTLE_SECONDS)
    base.enter_pin(adb)
    time.sleep(PIN_SETTLE_SECONDS)


def one_default(adb, run: str):
    adb.shell("am", "force-stop", "dev.pocketagent.agentdemo")
    base.service_ready(adb, timeout=8)
    base.clear_target(adb, f"m1e2e-{run}-{time.time_ns()}")
    adb.shell("am", "start", "-n", "dev.pocketagent.agentdemo/.ProbeActivity")
    cap = base.wait_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    assert cap, f"{run}: capsule missing"
    waiting = wait_probe(adb, "WAITING=Approve", timeout=APPROVAL_WAIT_SECONDS)
    assert "WAITING=Approve" in waiting, f"{run}: probe never showed WAITING=Approve: {waiting}"
    base.tap_allow(adb, cap)
    approve(adb, cap)
    assert base.wait_flow_end(adb, "M1-send", None, timeout=FLOW_TIMEOUT), f"{run}: no flow-end"
    done = wait_probe(adb, "STATE=Done")
    assert "STATE=Done" in done and "WAITING=none" in done, f"{run}: probe not Done: {done}"
    sent = adb.sent()
    assert len(sent) == 1, f"{run}: sent {len(sent)} != 1: {sent}"
    print(f"PASS default {run}: sent=1 probe=Done waiting=none")


def plan_running(adb):
    adb.shell("am", "force-stop", "dev.pocketagent.agentdemo")
    base.service_ready(adb, timeout=8)
    base.clear_target(adb, f"m1e2e-ab-{time.time_ns()}")
    adb.run("logcat", "-c")
    adb.shell("am", "start", "-n", "dev.pocketagent.agentdemo/.ProbeActivity", "--es", "bStart", "true")
    cap = base.wait_event(adb, "ui-capsule", timeout=CAPSULE_TIMEOUT)
    assert cap, "A/B: A capsule missing"
    assert "WAITING=Approve" in wait_probe(adb, "WAITING=Approve"), "A/B: A not waiting"
    # ProbeActivity sends B from inside the agent package (signature permission holder)
    # when it observes A waiting; wait for the rejection to land.
    time.sleep(2.0)
    events = adb.e2e()
    assert any(e.get("event") == "command-rejected" and e.get("reason") == "plan_running" for e in events), "A/B: no e2e command-rejected plan_running"
    log = adb.run("logcat", "-d", "-s", "M0C:I").stdout
    assert "agent-rejected runId=B reason=plan_running" in log, "A/B: no agent-rejected runId=B"
    still = probe(adb)
    assert "WAITING=Approve" in still, "A/B: B wrongly changed A's waiting state"
    base.tap_allow(adb, cap)
    approve(adb, cap)
    assert base.wait_flow_end(adb, "M1-send", None, timeout=FLOW_TIMEOUT), "A/B: A no flow-end"
    done = wait_probe(adb, "STATE=Done")
    assert "STATE=Done" in done and len(adb.sent()) == 1, f"A/B: A result bad: {done} sent={adb.sent()}"
    print("PASS plan_running: rejected runId=B, A sent=1")


if __name__ == "__main__":
    adb = base.Adb(SERIAL)
    base.set_pin(adb)
    base.enable_service(adb)
    one_default(adb, "run1")
    one_default(adb, "run2")
    plan_running(adb)
