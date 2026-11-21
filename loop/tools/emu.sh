#!/bin/sh
# loop/tools/emu.sh — 模拟器启动 + 租约（LOOP v2）
#   emu.sh up <port> <avd>     冷启动（-gpu host），等开机，必要时用测试 PIN 1234 解锁并清掉
#   emu.sh lease <port> <who>  占用一台模拟器（目录锁）；已被别人占用则退出 1 并打印占用者
#   emu.sh release <port> <who>
#   emu.sh who                 列出所有租约
# 主控截图只用 5560；worker/E2E 用 5554/5556。跑之前先 lease，跑完 release。
# 一台 AVD 只能同时跑一个实例：5560=xiaopiao-phone-4，5556=xiaopiao-phone-3，5554=xiaopiao-phone-2（up 会拒绝重复）。
# 整机同时最多两台模拟器（11-21 负载 32 时 5554/5556/5560 都掉线）。
set -e
LEASES=/tmp/pocket-agent-emu-leases
EMU=${ANDROID_HOME:-$HOME/Library/Android/sdk}/emulator/emulator
ADB=${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb
mkdir -p "$LEASES"
cmd=$1; port=$2
case "$cmd" in
  up)
    avd=$3; s=emulator-$port
    pkill -f -- "-port $port" 2>/dev/null || true; sleep 3
    # 11-21: two emulators on one AVD write the same userdata image; tonight that corrupted 5560 three times
    # (ART boot image, appops.xml, then Rescue Party). The locks are only cleared when no emulator uses this AVD.
    if pgrep -f -- "-avd $avd( |$)" >/dev/null; then
      echo "AVD $avd is already running ($(pgrep -fl -- "-avd $avd( |$)" | grep -oE -- '-port [0-9]+' | head -1)); pick another AVD"; exit 1
    fi
    rm -f "$HOME/.android/avd/$avd.avd/"*.lock
    nohup "$EMU" -avd "$avd" -no-window -no-audio -no-boot-anim -gpu host -no-snapshot -port "$port" > "/tmp/emu-$port.log" 2>&1 &
    i=0; until [ "$("$ADB" -s $s shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do i=$((i+1)); [ $i -gt 60 ] && { echo "boot timeout"; tail -5 "/tmp/emu-$port.log"; exit 1; }; sleep 5; done
    "$ADB" -s $s shell input keyevent KEYCODE_WAKEUP
    if "$ADB" -s $s shell dumpsys window | grep -q FallbackHome; then
      "$ADB" -s $s shell wm dismiss-keyguard; sleep 2
      "$ADB" -s $s shell input text 1234; "$ADB" -s $s shell input keyevent 66; sleep 4
      "$ADB" -s $s shell locksettings clear --old 1234 || true
    fi
    "$ADB" -s $s shell dumpsys SurfaceFlinger | grep -m1 "GLES:" ;;
  lease)
    who=$3
    if mkdir "$LEASES/$port" 2>/dev/null; then echo "$who $(date +%H:%M)" > "$LEASES/$port/owner"; echo "leased $port to $who";
    else echo "BUSY $port: $(cat "$LEASES/$port/owner")"; exit 1; fi ;;
  release)
    who=$3; [ -f "$LEASES/$port/owner" ] && grep -q "^$who " "$LEASES/$port/owner" && rm -rf "$LEASES/$port" && echo "released $port" || { echo "not owner"; exit 1; } ;;
  who) for d in "$LEASES"/*; do [ -d "$d" ] && echo "$(basename $d): $(cat $d/owner)"; done; true ;;
  *) echo "usage: emu.sh up|lease|release|who"; exit 2 ;;
esac
