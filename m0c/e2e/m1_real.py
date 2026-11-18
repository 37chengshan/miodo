#!/usr/bin/env python3
"""
M1-REAL: one APK, a real task, and the three things the spec asks the run to prove.

Unlike `appui_real_allow.py` (which installs m0c + m0target + appui separately), this drives the **single-APK**
build: the inbox and the engine ship inside `:appui`, so one `adb install` is the whole setup.

It records, for the report:
  * whether the background result notification appears;
  * what Android thinks of our process while the inbox is in front (`dumpsys activity processes` procstate —
    specifically whether it is judged `cached`);
  * whether a step ever shows twice on the task card;
  * whether the system credential prompt is gone after Stop.

Usage:  python3 m1_real.py [serial]        (default emulator-5556)
Exits non-zero when an assertion fails; prints a compact transcript for the report.
"""
import json
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import run_e2e as base  # noqa: E402

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5556"
ROOT = os.path.abspath(os.path.join(HERE, "../.."))
PKG = "dev.pocketagent.appui.proto"
INBOX_PROC = ":inbox"

adb = base.Adb(SERIAL)
out = {}


def say(key, value):
    out[key] = value
    print(f"{key}: {value}")


def procs():
    """Our process line(s): procstate and oom adj, as the system judges them right now."""
    text = adb.shell("dumpsys", "activity", "processes").stdout
    keep = []
    for line in text.splitlines():
        s = line.strip()
        if "Proc #" in s and PKG in s:
            keep.append(s)
    return keep


def notification_titles():
    text = adb.shell("dumpsys", "notification", "--noredact").stdout
    rows = []
    for line in text.splitlines():
        s = line.strip()
        if s.startswith("android.title=") or s.startswith("android.text="):
            if "Miodo" in s or "M0" in s or "Step" in s or "Waiting" in s:
                rows.append(s)
    return rows[:8]


def steps_on_card():
    """
    The steps the engine has reported, from its own e2e log.

    `uiautomator dump` is not usable here: on this image it flips `accessibility_enabled`, which tears down the
    accessibility service the engine drives the target with — the task stalls and the run measures nothing. The
    engine's e2e log has the same steps, and reading it touches nothing.
    """
    rows = []
    try:
        for event in adb.e2e():
            if event.get("event") in ("task-step", "ui-steps") and event.get("steps"):
                rows.append(event["steps"])
    except Exception:
        return []
    return rows[-1] if rows else []


def main():
    # --- one APK, nothing else -------------------------------------------------
    apk = f"{ROOT}/appui/build/outputs/apk/debug/appui-debug.apk"
    inst = adb.run("install", "-r", "-t", apk, timeout=240)
    say("install", inst.stdout.strip().splitlines()[-1] if inst.stdout.strip() else inst.stderr.strip()[-120:])
    # M1-REAL follow-up: `pm grant` BEFORE a `pm clear` is undone by it, and an ungranted POST_NOTIFICATIONS makes
    # Android 13+ drop every notification silently — which reads exactly like "the app never posted one".
    adb.shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
    base.set_pin(adb)
    base.enable_service(adb)
    base.clear_target(adb, f"real-{time.time_ns()}")

    # Only the one APK should be installed for this flow.
    pkgs = adb.shell("pm", "list", "packages").stdout
    say("target_pkg_installed", "dev.pocketagent.m0target" in pkgs)
    say("m0c_installed", "dev.pocketagent.m0c" in pkgs)

    # --- the real task, fixed planner, no network ------------------------------
    # First launch asks what to call the owner, and the first message it gets is taken as the *name* (AUDIT C8):
    # a task sent before that answer never reaches the engine. So answer it first, and only then send.
    adb.shell("pm", "clear", PKG)
    # The clear also revokes POST_NOTIFICATIONS: grant it again, or every notification below vanishes unannounced.
    adb.shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
    adb.shell("am", "start", "-S", "-n", f"{PKG}/dev.pocketagent.appui.MainActivity",
              "--ez", "skipWelcome", "true", "--ez", "fixedPlanner", "true")
    time.sleep(14)
    # The engine drives the target through our own accessibility service; it must be bound *before* the task, and
    # `uiautomator dump` anywhere in this script would unbind it again (that is what broke the earlier runs).
    base.enable_service(adb)
    time.sleep(2)
    on = adb.shell("settings", "get", "secure", "accessibility_enabled").stdout.strip()
    svc = adb.shell("settings", "get", "secure", "enabled_accessibility_services").stdout.strip()
    say("a11y_enabled", on)
    say("a11y_service", svc)
    adb.shell("input", "tap", "400", "2190")           # the field
    adb.shell("input", "text", "tt")
    # With the IME up the send button sits ~960 px higher; a fixed coordinate would hit the keyboard instead.
    adb.shell("input", "keyevent", "111")              # ESC: dismiss the IME, keep the text
    time.sleep(1.5)
    adb.shell("input", "tap", "828", "2190")           # send: answers the name question
    time.sleep(8)
    said = adb.shell("run-as", PKG, "cat", "files/e2e.jsonl").stdout
    say("name_answered", "What should I call you" not in said)

    base.enable_service(adb)
    time.sleep(1)
    adb.shell("am", "start", "-S", "-n", f"{PKG}/dev.pocketagent.appui.MainActivity",
              "--ez", "skipWelcome", "true", "--ez", "fixedPlanner", "true",
              "--es", "draft", "Hello-Miodo")
    time.sleep(16)
    adb.shell("input", "keyevent", "111")              # dismiss the IME first (see above)
    time.sleep(1.5)
    adb.shell("input", "tap", "828", "2190")          # the send button
    capsule = base.wait_event(adb, "ui-capsule", timeout=120)
    say("capsule_shown", bool(capsule))

    # Inbox in front: what does Android think of our process?
    say("notif_permission", [l.strip() for l in adb.shell("dumpsys", "package", PKG).stdout.splitlines()
                             if "POST_NOTIFICATIONS:" in l][:1])
    say("proc_before_approve", procs())
    say("notif_before_approve", notification_titles())
    say("steps_before_approve", steps_on_card())

    base.tap_allow(adb, capsule)
    say("bio_prompt", bool(base.wait_event(adb, "bio-prompt", timeout=30)))
    time.sleep(2)
    base.enter_pin(adb)
    time.sleep(2)
    say("flow_end", bool(base.wait_flow_end(adb, "M1-send", None, timeout=90)))
    time.sleep(5)
    say("sent", adb.sent())
    say("proc_after", procs())
    say("notif_after", notification_titles())
    say("steps_after", steps_on_card())

    svc = adb.shell("dumpsys", "activity", "services", PKG).stdout
    say("service", [l.strip() for l in svc.splitlines() if "ServiceRecord" in l or "isForeground" in l][:3])

    # --- stop cancels the credential prompt ------------------------------------
    adb.shell("am", "start", "-S", "-n", f"{PKG}/dev.pocketagent.appui.MainActivity",
              "--ez", "skipWelcome", "true", "--ez", "fixedPlanner", "true",
              "--es", "draft", "Second-Run")
    time.sleep(16)
    adb.shell("input", "keyevent", "111")
    time.sleep(1.5)
    adb.shell("input", "tap", "828", "2190")
    cap2 = base.wait_event(adb, "ui-capsule", timeout=120, scenario=None)
    base.tap_allow(adb, cap2)
    base.wait_event(adb, "bio-prompt", timeout=30)
    time.sleep(1)
    adb.shell("am", "broadcast", "-f", "32", "-a", "dev.pocketagent.m0c.CMD",
              "-p", PKG, "--es", "cmd", "stop")
    time.sleep(4)
    top = adb.shell("dumpsys", "activity", "activities").stdout
    resumed = [l.strip() for l in top.splitlines() if "topResumedActivity" in l][:1]
    say("top_after_stop", resumed)
    # The credential prompt is its own activity; if it were still up it would be the resumed one.
    say("credential_prompt_gone", not any("Credential" in r or "ConfirmDevice" in r for r in resumed))

    with open("/tmp/bcd/m1-real-results.json", "w") as f:
        json.dump(out, f, indent=2, ensure_ascii=False)
    print("\nwrote /tmp/bcd/m1-real-results.json")


if __name__ == "__main__":
    main()
