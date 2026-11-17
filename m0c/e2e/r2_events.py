import sys, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_e2e as base

adb = base.Adb(sys.argv[1] if len(sys.argv) > 1 else "emulator-5556")
base.setup_device(adb)
adb.shell("am", "start", "-n", "dev.pocketagent.m0target/.MainActivity")
time.sleep(1.5)
before = len(adb.e2e())
adb.broadcast("dev.pocketagent.m0target/.TestHooks", "dev.pocketagent.m0target.SET_INPUT", {"text": "r2-text"})
time.sleep(0.6)
adb.shell("input", "tap", "540", "1246")  # input focus (portrait full screen)
time.sleep(0.6)
adb.shell("input", "keyevent", "KEYCODE_MOVE_END")
adb.shell("input", "keyevent", "--longpress", "KEYCODE_SHIFT_LEFT")
time.sleep(0.6)
adb.shell("input", "swipe", "540", "1800", "540", "1200", "200")
time.sleep(1.0)
events = adb.e2e()[before:]
types = sorted({e.get("type") for e in events if e.get("event") == "invalidation"})
print("invalidation-types", types)
# TYPE_VIEW_TEXT_CHANGED=16, TYPE_VIEW_FOCUSED=8, TYPE_VIEW_SELECTED=4,
# TYPE_VIEW_SCROLLED=4096, TYPE_VIEW_TEXT_SELECTION_CHANGED=8192
for name, code in [("text", 16), ("focus", 8), ("selection", 8192), ("scroll", 4096)]:
    print(name, "present" if code in types else "MISSING")
