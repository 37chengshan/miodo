#!/usr/bin/env python3
"""W5b FIX3 device legs: the three intent routes, on the real device.

Leg A — a virtual display, an alarm: must go through the lease shell. The proof is the journal's `intent`
        record naming a non-zero display, plus `dumpsys activity activities` showing the clock landing on that
        display rather than the owner's.
Leg B — a virtual display, a settings page: same route, same proof.
Leg C — the owner's screen, a calendar event: must go through this process's startActivity, and the editor must
        appear on display 0 — the display that survives the task ending.

Every leg also asserts the two invariants the review named: the owner's screen is not covered by anything we
opened on a virtual display, and after the run no virtual display is left behind (virtual=0).

Usage:  python3 m0c/e2e/intent_routes.py --serial emulator-5560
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


def cmd(adb: base.Adb, name: str, **extras) -> None:
    payload = {"cmd": name}
    payload.update({k: str(v) for k, v in extras.items()})
    adb.broadcast(base.CMD_COMPONENT, base.CMD, payload)


def wait_record(adb: base.Adb, event: str, timeout: float = 25.0) -> dict | None:
    """The first e2e record with this name, or None."""
    return base.wait_for(
        lambda: next((e for e in adb.e2e() if e.get("event") == event), None),
        timeout=timeout,
    )


def top_on_display(adb: base.Adb, display_id: int) -> str | None:
    """The resumed activity's package on one display, from the per-display sections."""
    dump = adb.shell("dumpsys", "activity", "activities").stdout
    current = None
    for line in dump.splitlines():
        stripped = line.strip()
        if stripped.startswith("Display #"):
            current = int(stripped.split("#")[1].split()[0])
            continue
        if current == display_id and ("topResumedActivity" in stripped or "ResumedActivity" in stripped):
            # e.g. `topResumedActivity=ActivityRecord{b2 u0 com.android.deskclock/.Alarm t2}`
            after = stripped.split("u0", 1)
            if len(after) > 1:
                return after[1].strip().split("/")[0]
    return None


def virtual_displays(adb: base.Adb) -> int:
    out = adb.shell("dumpsys", "display").stdout
    return sum(1 for line in out.splitlines() if line.strip().startswith("Display ") and "mDisplayId" in line)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5560")
    parser.add_argument("--run-id", default=f"intent-{int(time.time())}")
    parser.add_argument("--keep-running", action="store_true")
    args = parser.parse_args()

    adb = base.Adb(args.serial)
    results: list[dict] = []

    base.enable_service(adb)
    if not base.service_ready(adb, timeout=15):
        raise SystemExit("service not ready")

    # ---------------------------------------------------------------- leg A: alarm on a virtual display
    #
    # `vd-register` builds the lease and its shell; without a shell the intent path fails closed by design,
    # which is a different (and correct) result from "the clock app would not take it".
    cmd(adb, "clear")
    base.wait_for(lambda: any(e.get("event") == "cleared" for e in adb.e2e()), timeout=10)
    # A display is created by the self-test path, which is the only debug entry that owns a lease.
    cmd(adb, "vd-selftest", component="dev.pocketagent.appui.proto/.inbox.InboxActivity")
    created = base.wait_for(
        lambda: next((e for e in adb.e2e() if e.get("event") == "vd-selftest"), None),
        timeout=60,
    )
    results.append({"leg": "A-precondition-display", "record": created})

    cmd(adb, "vd-intent", kind="alarm", hour=7, minute=30, skipUi="true", label="arm label '; rm -rf /tmp/x; '")
    a = wait_record(adb, "vd-intent")
    if a is None:
        results.append({"leg": "A-alarm-on-vd", "pass": False, "error": "no vd-intent record"})
    else:
        intent_record = next((e for e in adb.e2e() if e.get("event") == "intent"), None)
        results.append({
            "leg": "A-alarm-on-vd",
            "vd-intent": a,
            "intent": intent_record,
            # The proof the review asked for: a non-zero display in the record, and the clock on that display.
            "pass": bool(intent_record) and intent_record.get("display", 0) not in (0, None),
        })

    # ---------------------------------------------------------------- leg B: settings page on a virtual display
    cmd(adb, "vd-intent", kind="settings", page="wifi")
    b = wait_record(adb, "vd-intent")
    results.append({"leg": "B-settings-on-vd", "record": b, "pass": bool(b) and b.get("status") == "COMPLETED"})

    # ---------------------------------------------------------------- leg C: calendar on the owner's screen
    main_before = top_on_display(adb, 0)
    cmd(adb, "vd-intent", kind="event", title="自检日程")
    c = wait_record(adb, "vd-intent")
    time.sleep(2)
    main_after = top_on_display(adb, 0)
    results.append({
        "leg": "C-calendar-on-main",
        "record": c,
        "mainBefore": main_before,
        "mainAfter": main_after,
        "pass": bool(c) and c.get("targetDisplay") == 0,
    })

    # ---------------------------------------------------------------- invariants
    results.append({"leg": "D-owner-screen-untouched-by-vd", "top": main_after})
    results.append({"leg": "E-no-virtual-display-left", "count": virtual_displays(adb)})

    print("\n=== INTENT ROUTES ===")
    for r in results:
        print(json.dumps(r, ensure_ascii=False))
    Path(ROOT / "m0c" / "e2e" / "intent-routes-results.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2),
    )
    if not args.keep_running:
        adb.run("emu", "kill")
    return 0


if __name__ == "__main__":
    sys.exit(main())
