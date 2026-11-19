#!/bin/sh
# loop/tools/shots.sh — L2 截图矩阵（LOOP v2），只在主控的 5560 上跑。
#   shots.sh <out_dir> [states...]   默认 states: home chat drawer settings welcome
# 输出：<out_dir>/NN-<state>-<theme>-<lang>-<font>.png，外加 contact.png（一张联系表，主控逐格看）。
# 矩阵：亮/暗 × zh/en × 字号 1.0/2.0。debug 包，fake 模式。
set -eu
S=emulator-5560; PKG=dev.pocketagent.appui.proto; ACT=$PKG/dev.pocketagent.appui.MainActivity
OUT=$1; shift; mkdir -p "$OUT"; rm -f "$OUT"/*.png
STATES=${*:-home chat drawer settings welcome}
A="adb -s $S shell"
extras() { case $1 in
  home) echo "--ez skipWelcome true";; chat) echo "--ez skipWelcome true --es step 6";;
  drawer) echo "--ez skipWelcome true --es page drawer";; settings) echo "--ez skipWelcome true --es page settings";; model) echo "--ez skipWelcome true --es page model";;
  welcome) echo "";; *) echo "--ez skipWelcome true $1";; esac; }
n=0
for theme in light dark; do
  [ $theme = dark ] && $A cmd uimode night yes >/dev/null || $A cmd uimode night no >/dev/null
  for lang in zh en; do
    [ $lang = zh ] && $A cmd locale set-app-locales $PKG --locales zh-CN || $A cmd locale set-app-locales $PKG --locales en-US
    for font in 1.0 2.0; do
      $A settings put system font_scale $font
      # Warm-up: the first launch after a theme/locale/font change is slow and can be caught half-drawn.
      $A am start -S -n $ACT --ez fake true --ez skipWelcome true >/dev/null; sleep 5
      for st in $STATES; do
        n=$((n+1)); f=$(printf "%s/%02d-%s-%s-%s-%s.png" "$OUT" $n $st $theme $lang $font)
        $A am start -S -n $ACT --ez fake true $(extras $st) >/dev/null
        sleep 4
        adb -s $S exec-out screencap -p > "$f"
        # A blank (half-launched) frame is a small PNG: wait and retake, at most 3 times.
        k=0; while [ $(wc -c < "$f") -lt 40000 ] && [ $k -lt 3 ]; do k=$((k+1)); sleep 4; adb -s $S exec-out screencap -p > "$f"; done
      done
    done
  done
done
$A settings put system font_scale 1.0; $A cmd uimode night no >/dev/null; $A cmd locale set-app-locales $PKG --locales ""
cols=$(echo $STATES | wc -w | tr -d ' ')
ffmpeg -loglevel error -y -pattern_type glob -i "$OUT/*.png" -vf "scale=216:-2,tile=${cols}x8:padding=4:color=gray" -frames:v 1 "$OUT/contact.png"
echo "$n shots -> $OUT/contact.png (${cols} 列 = 状态；8 行 = 亮zh1 亮zh2 亮en1 亮en2 暗zh1 暗zh2 暗en1 暗en2)"
