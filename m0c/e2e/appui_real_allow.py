"""Real app run: appui (fixedPlanner) -> M0-C -> m0target on one emulator. Usage: python3 appui_real_<allow|deny>.py [serial]"""
import sys, time
import os; sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run_e2e as base
S = sys.argv[1] if len(sys.argv) > 1 else "emulator-5560"; I = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../..")); PK = "dev.pocketagent.appui.proto"
adb = base.Adb(S)
for apk in ["m0c/build/outputs/apk/debug/m0c-debug.apk", "m0target/build/outputs/apk/debug/m0target-debug.apk", "appui/build/outputs/apk/debug/appui-debug.apk"]:
    print(apk.split("/")[-1], adb.run("install", "-r", "-t", f"{I}/{apk}", timeout=180).stdout.strip()[-20:])
adb.shell("pm", "grant", PK, "android.permission.POST_NOTIFICATIONS")
base.set_pin(adb)
base.enable_service(adb)
print("service_ready", base.service_ready(adb, timeout=10))
base.clear_target(adb, f"real-{time.time_ns()}")
adb.shell("am", "start", "-S", "-n", f"{PK}/dev.pocketagent.appui.MainActivity", "--ez", "skipWelcome", "true", "--ez", "fixedPlanner", "true", "--es", "draft", "Hello-Miodo")
time.sleep(16)
adb.shell("input", "tap", "973", "2253")
cap = base.wait_event(adb, "ui-capsule", timeout=90)
print("capsule", bool(cap))
def proc():
    out = adb.shell("dumpsys", "activity", "processes").stdout
    return [l.strip() for l in out.splitlines() if "Proc #" in l and PK in l][:1]
def notif():
    out = adb.shell("dumpsys", "notification", "--noredact").stdout
    blk = [l.strip() for l in out.splitlines() if ("android.title=" in l or "android.text=" in l)]
    return [l for l in blk if "Using" in l or "Step" in l or "Waiting" in l or "turn" in l or "Done" in l or "Miodo" in l or "M0 Inbox" in l][:6]
time.sleep(4)
top = adb.shell("dumpsys", "activity", "activities").stdout
print("top", [l.strip() for l in top.splitlines() if "topResumedActivity" in l][:1])
print("appui proc during task", proc())
print("notif during task", notif())
base.tap_allow(adb, cap)
assert base.wait_event(adb, "bio-prompt", timeout=20), "no bio prompt"
time.sleep(2); base.enter_pin(adb); time.sleep(2)
print("flow_end", bool(base.wait_flow_end(adb, "M1-send", None, timeout=60)))
time.sleep(4)
print("sent", adb.sent())
print("appui proc after", proc())
print("notif after", notif())
svc = adb.shell("dumpsys", "activity", "services", PK).stdout
print("service after", [l.strip() for l in svc.splitlines() if "ServiceRecord" in l or "isForeground" in l][:2])
