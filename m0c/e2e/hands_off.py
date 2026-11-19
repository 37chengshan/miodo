#!/usr/bin/env python3
"""HANDS-OFF device legs.

Leg 1 — the switch on: one real M0 Inbox task must go through with no capsule, no approval activity and no
        unlock, send exactly once, and leave an `approval_auto` journal line.

Leg 2 — the switch on, and the screen changes after the (automatic) approval: the run must end with **zero**
        sends. This is the half that proves hands-off skips the person and not the checks; it is also the leg
        that only runs at all because the auto path calls `noteAuthReturned()`.

Both legs revert the switch afterwards, so a failed run cannot leave the device approving on its own.
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "m0c" / "e2e"))
import run_e2e as base  # noqa: E402


def set_hands_off(adb: base.Adb, on: bool):
    adb.broadcast(base.CMD_COMPONENT, base.CMD, {"cmd": "hands-off", "on": "true" if on else "false"})
    time.sleep(0.3)


def start(adb: base.Adb, scenario: str, nonce: str, extras: dict[str, str] | None = None) -> str:
    if not base.service_ready(adb):
        base.enable_service(adb)
        if not base.service_ready(adb, timeout=8):
            raise RuntimeError(f"{scenario}: service not ready")
    base.clear_target(adb, f"{scenario}-{time.time_ns()}")
    adb.run("logcat", "-c")
    task_id = f"ho-{scenario}-{nonce}"
    payload = {"cmd": "start", "scenario": scenario, "nonce": nonce}
    payload.update(extras or {})
    adb.broadcast(base.CMD_COMPONENT, base.CMD, payload)
    if not base.wait_event(adb, "scenario-start", timeout=8, scenario=scenario):
        raise RuntimeError(f"{scenario}: scenario did not start")
    return task_id


def sends_finished(adb: base.Adb, nonce: str) -> bool:
    """True once every send action of this run is accounted for (completed or refused)."""
    events = adb.journal()
    mine = [e for e in events if (e.get("actionId") or "").endswith(f"-send-{nonce}")]
    return any(e.get("stage") in ("completed", "denied", "expired", "rejected", "handoff") for e in mine)


def sends(adb: base.Adb, nonce: str) -> list[dict]:
    """The send actions of *this* run: the nonce makes each run's action ids unique."""
    out = []
    for event in adb.journal():
        action = event.get("actionId") or ""
        if action.endswith(f"-send-{nonce}") or action.endswith(f"-ime-{nonce}"):
            out.append(event)
    return out


def count_sends(adb: base.Adb, nonce: str) -> int:
    """One landed send = one `reported` line for this run's send action."""
    return len([e for e in sends(adb, nonce) if e.get("stage") == "reported"])


def auto_approvals(adb: base.Adb, nonce: str) -> list[dict]:
    """This run's `approval_auto` lines. The harness owns the taskId, so the nonce is what identifies a run."""
    return [
        e for e in adb.journal()
        if e.get("stage") == "approval_auto" and nonce in (e.get("taskId") or "")
    ]


def leg_one(adb: base.Adb, run_id: str) -> dict:
    """Hands-off on: one real task, one send, no capsule, no prompt, one approval_auto line."""
    scenario = "E1-happy-button"
    nonce = f"{run_id}-ho1"
    result = {"leg": "1-task-sends-once", "scenario": scenario}
    set_hands_off(adb, True)
    try:
        task_id = start(adb, scenario, nonce)
        # A capsule would appear within seconds if the person were being waited on; there must not be one.
        capsule = base.wait_event(adb, "ui-capsule", timeout=6, scenario=scenario)
        result["capsule"] = bool(capsule)
        if capsule:
            raise RuntimeError("a capsule appeared: hands-off did not take effect")

        # Finish the action first, then read: the journal is append-only and an approval line is written
        # before the send, so reading early would race it.
        ended = base.wait_for(lambda: sends_finished(adb, nonce), timeout=60)
        if not ended:
            raise RuntimeError("the send never finished")
        result["send_finished"] = True

        auto = auto_approvals(adb, nonce)
        result["approval_auto"] = len(auto)
        if not auto:
            raise RuntimeError("no approval_auto journal line")
        detail = auto[0].get("detail") or {}
        result["approval_auto_detail"] = {
            key: detail.get(key) for key in ("approvalId", "recipient", "body", "targetPkg")
        }

        result["sent"] = count_sends(adb, nonce)
        result["capsule"] = bool(base.wait_event(adb, "ui-capsule", timeout=0.5, scenario=scenario))
        result["bio_prompt"] = bool(base.wait_event(adb, "bio-prompt", timeout=0.5))
        # What this app can prove about itself: nobody was asked (no capsule, no unlock), exactly one send,
        # and one `approval_auto` line to explain it. The `agent-approval-auto` broadcast goes to the agent app
        # and is asserted in HandsOffAutoApproverTest, not here.
        result["pass"] = (
            result["sent"] == 1
            and result["approval_auto"] == 1
            and not result["bio_prompt"]
            and not result["capsule"]
        )
    finally:
        set_hands_off(adb, False)
    return result


def leg_two(adb: base.Adb, run_id: str) -> dict:
    """Hands-off on and the button changes after the automatic approval: nothing may be sent."""
    scenario = "A02-app-ime-capture"
    nonce = f"{run_id}-ho2"
    result = {"leg": "2-changed-after-auto-approval", "scenario": scenario}
    set_hands_off(adb, True)
    try:
        task_id = start(adb, scenario, nonce, {"pauseObsAfterAuth": "true"})
        # No capsule and no PIN: the pause must be armed by the auto path's noteAuthReturned.
        if base.wait_event(adb, "ui-capsule", timeout=4, scenario=scenario):
            raise RuntimeError("a capsule appeared: hands-off did not take effect")
        if not base.wait_event(adb, "obs-bracket-held", timeout=20, scenario=scenario):
            raise RuntimeError("the app/IME bracket was never reached: the auto path did not note auth returned")
        result["bracket_held"] = True

        before = len([e for e in adb.e2e() if e.get("event") == "invalidation"])
        adb.broadcast(base.HOOKS_COMPONENT, f"{base.HOOK_ACTION}.SET_INPUT", {"text": "changed-mid-bracket"})
        if not base.wait_for(
            lambda: len([e for e in adb.e2e() if e.get("event") == "invalidation"]) > before,
            timeout=8,
        ):
            raise RuntimeError("no invalidation receipt after the screen changed")
        adb.broadcast(base.CMD_COMPONENT, base.CMD, {"cmd": "release-observe"})
        ended = base.wait_for(lambda: sends_finished(adb, nonce), timeout=60) or base.wait_event(
            adb, "flow-end", timeout=30, scenario=scenario,
        )
        if not ended:
            raise RuntimeError("the run never ended")
        result["send_finished"] = True

        result["sent"] = count_sends(adb, nonce)
        reason = [e for e in adb.journal() if (e.get("reason") or "") == "target_identity_changed"]
        result["target_identity_changed"] = len(reason)
        result["pass"] = result["sent"] == 0
        if not result["pass"]:
            result["error"] = "a changed screen was sent anyway with hands-off on"
    finally:
        set_hands_off(adb, False)
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5560")
    parser.add_argument("--run-id", default=f"ho-{int(time.time())}")
    parser.add_argument("--legs", default="1,2")
    parser.add_argument("--keep-running", action="store_true")
    args = parser.parse_args()

    adb = base.Adb(args.serial)

    base.enable_service(adb)
    results = []
    wanted = {leg.strip() for leg in args.legs.split(",")}
    try:
        if "1" in wanted:
            results.append(leg_one(adb, args.run_id))
        if "2" in wanted:
            results.append(leg_two(adb, args.run_id))
    finally:
        # Never leave the device approving by itself because a leg crashed.
        try:
            set_hands_off(adb, False)
        except Exception:
            pass

    print("\n=== HANDS-OFF ===")
    for result in results:
        print(json.dumps(result, ensure_ascii=False))
    Path(ROOT / "m0c" / "e2e" / "hands-off-results.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2)
    )
    return 0 if results and all(r.get("pass") for r in results) else 1


if __name__ == "__main__":
    sys.exit(main())
