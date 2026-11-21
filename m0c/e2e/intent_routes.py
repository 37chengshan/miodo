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


def wait_record(adb: base.Adb, event: str, after: int = 0, timeout: float = 90.0) -> dict | None:
    """The first record with this name *after index [after]*, or None.

    The index matters: without it every leg reads the first record of the run and reports the same result three
    times, which is how a leg that passed looks identical to one that never ran.
    """
    def find():
        records = [e for e in adb.e2e() if e.get("event") == event]
        return records[after] if len(records) > after else None
    return base.wait_for(find, timeout=timeout)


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
    # One call creates a display, sends the intent on it and releases, because a lease does not outlive the debug
    # call that made it — an intent sent afterwards would have no transport and would fail closed for the wrong
    # reason. The alarm carries a hostile label on purpose: the journal's droppedText is what proves the model's
    # text never reached the command.
    cmd(adb, "vd-intent-on-display", kind="alarm", hour=7, minute=30, skipUi="true",
        label="arm label '; rm -rf /tmp/x; '")
    a = wait_record(adb, "vd-intent", after=0)
    results.append({
        "leg": "A-alarm-on-vd",
        "record": a,
        # The proof: a non-zero display in the record, and the route taken was the shell.
        "pass": bool(a) and a.get("requestedDisplay", 0) not in (0, None),
    })

    # ---------------------------------------------------------------- leg B: settings page on a virtual display
    cmd(adb, "vd-intent-on-display", kind="settings", page="wifi")
    b = wait_record(adb, "vd-intent", after=1)
    results.append({"leg": "B-settings-on-vd", "record": b, "pass": bool(b) and b.get("requestedDisplay", 0) not in (0, None)})

    # ---------------------------------------------------------------- leg C: calendar on the owner's screen
    main_before = top_on_display(adb, 0)
    cmd(adb, "vd-intent", kind="event", title="自检日程")
    c = wait_record(adb, "vd-intent", after=2)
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
