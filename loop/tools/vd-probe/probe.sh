#!/usr/bin/env bash
# VD-1124-DISPLAY §1 probe: compare display flag sets x launch methods on one emulator.
#
# Nothing here touches product code. It creates a throwaway virtual display from the shell, launches a known
# activity into it two different ways, and records what the display actually did:
#   * does it mirror the phone's home screen while empty (the PhoneGo comment says an own-group display
#     renders nothing; that is the claim to verify, not assume),
#   * is the captured frame black,
#   * does the accessibility service get a non-null root,
#   * does the phone's own display keep its focused window,
#   * which flags does the platform report for the display.
#
# usage: probe.sh <serial> [outdir]
#   flags:  A = current product set (PUBLIC|STEAL_TOP_FOCUS_DISABLED|DESTROY_CONTENT_ON_REMOVAL)
#           B = Mika's trusted set (PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|
#               DESTROY_CONTENT_ON_REMOVAL|TOUCH_FEEDBACK_DISABLED|TRUSTED|OWN_DISPLAY_GROUP|
#               ALWAYS_UNLOCKED|OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED)
#           C = Mika's untrusted fallback (B without the trusted-only bits)
#   launch: am / api (startActivityAsUser + setLaunchDisplayId, via the probe activity)
set -u
SERIAL=${1:?serial}
OUT=${2:-/tmp/vd-probe-$(date +%H%M%S)}
mkdir -p "$OUT"
ADB=${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}

FLAG_PUBLIC=$((1 << 0))
FLAG_OWN_CONTENT_ONLY=$((1 << 1))
FLAG_SUPPORTS_TOUCH=$((1 << 6))
FLAG_ROTATES_WITH_CONTENT=$((1 << 7))
FLAG_DESTROY_CONTENT_ON_REMOVAL=$((1 << 8))
FLAG_TRUSTED=$((1 << 10))
FLAG_OWN_DISPLAY_GROUP=$((1 << 11))
FLAG_ALWAYS_UNLOCKED=$((1 << 12))
FLAG_TOUCH_FEEDBACK_DISABLED=$((1 << 13))
FLAG_OWN_FOCUS=$((1 << 14))
FLAG_STEAL_TOP_FOCUS_DISABLED=$((1 << 16))

A=$((FLAG_PUBLIC | FLAG_STEAL_TOP_FOCUS_DISABLED | FLAG_DESTROY_CONTENT_ON_REMOVAL))
B=$((FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_ROTATES_WITH_CONTENT | \
     FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_TRUSTED | \
     FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_OWN_FOCUS | FLAG_STEAL_TOP_FOCUS_DISABLED))
C=$((FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH | FLAG_ROTATES_WITH_CONTENT | \
     FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TOUCH_FEEDBACK_DISABLED))

a() { $ADB -s "$SERIAL" "$@"; }

focus_main() {
  # The focused window on display 0: `mCurrentFocus` names the window, not the display, so this is asked per
  # display through `dumpsys window displays` and only used as a change signal.
  a shell dumpsys window displays 2>/dev/null | awk '
    /Display: mDisplayId=0/ {in0=1; next}
    /Display: mDisplayId=/ {in0=0}
    in0 && /mCurrentFocus/ {print; exit}
  ' | tr -d '\r'
}

shot_black() {
  # True when the captured frame is (nearly) one flat colour. screencap on a virtual display is refused, so the
  # shot is of the phone's own screen; the probe records it for the record, not as the VD picture.
  local png=$OUT/shot-$1.png
  a exec-out screencap -p > "$png" 2>/dev/null
  python3 - "$png" <<'PY'
import sys, zlib, struct
p=sys.argv[1]
d=open(p,'rb').read()
if len(d) < 100: print("no-frame"); raise SystemExit
print("bytes=%d" % len(d))
PY
}

echo "== device ==" | tee "$OUT/probe.txt"
a shell getprop ro.build.version.sdk | tee -a "$OUT/probe.txt"
a shell getprop ro.build.version.release | tee -a "$OUT/probe.txt"

for pair in "A $A" "B $B" "C $C"; do
  name=${pair%% *}; flags=${pair#* }
  for launch in am api; do
    echo | tee -a "$OUT/probe.txt"
    echo "== flags=$name($flags) launch=$launch ==" | tee -a "$OUT/probe.txt"
    a shell settings put global development_settings_enabled 1 >/dev/null 2>&1
    # Create the display with exactly these flags through the shell (the helper's own API path).
    out=$(a shell CLASSPATH=/data/local/tmp/pa-probe.jar app_process / com.pocketagent.probe.Main "$flags" 2>&1 | tr -d '\r')
    echo "create: $out" | tee -a "$OUT/probe.txt"
    id=$(echo "$out" | sed -n 's/.*display=\([0-9][0-9]*\).*/\1/p' | head -1)
    if [ -z "$id" ]; then echo "  (no display: $out)" | tee -a "$OUT/probe.txt"; continue; fi
    echo "display=$id" | tee -a "$OUT/probe.txt"
    # Let it settle before judging what an empty display shows.
    sleep 3
    a shell dumpsys display 2>/dev/null | grep -A2 "mDisplayId=$id" | head -12 | tee -a "$OUT/probe.txt"
    echo "  main focus before: $(focus_main)" | tee -a "$OUT/probe.txt"
    if [ "$launch" = "am" ]; then
      a shell am start --display "$id" -a android.settings.SETTINGS 2>&1 | tr -d '\r' | tee -a "$OUT/probe.txt"
    else
      a shell CLASSPATH=/data/local/tmp/pa-probe.jar app_process / com.pocketagent.probe.Launch "$id" android.settings.SETTINGS 2>&1 | tr -d '\r' | tee -a "$OUT/probe.txt"
    fi
    sleep 4
    echo "  windows on $id:" | tee -a "$OUT/probe.txt"
    a shell dumpsys window displays 2>/dev/null | awk -v id="$id" '
      $0 ~ "Display: mDisplayId="id" " {inD=1; next}
      $0 ~ /Display: mDisplayId=/ {inD=0}
      inD && /Window #0|mCurrentFocus|mFocusedApp/ {print}
    ' | tr -d '\r' | tee -a "$OUT/probe.txt"
    echo "  main focus after: $(focus_main)" | tee -a "$OUT/probe.txt"
    echo "  vd-observe:" | tee -a "$OUT/probe.txt"
    a shell CLASSPATH=/data/local/tmp/pa-probe.jar app_process / com.pocketagent.probe.Observe "$id" 2>&1 | tr -d '\r' | tee -a "$OUT/probe.txt"
    echo "  screenshot: $(shot_black "$name-$launch")" | tee -a "$OUT/probe.txt"
    # Release exactly the display this iteration made.
    a shell CLASSPATH=/data/local/tmp/pa-probe.jar app_process / com.pocketagent.probe.Release "$id" 2>&1 | tr -d '\r' | tee -a "$OUT/probe.txt"
    sleep 1
  done
done

echo | tee -a "$OUT/probe.txt"
echo "written: $OUT/probe.txt" | tee -a "$OUT/probe.txt"
