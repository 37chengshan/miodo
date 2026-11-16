#!/usr/bin/env bash
# 用法: art/tools/video2frames.sh <input.mp4> <state> [out_dir=art/mascot/v3]
# 抠掉纯蓝 #0047FF 背景 → 15fps → 512x512 透明 PNG 序列: <out>/<state>_NN.png
set -euo pipefail
in="$1"; state="$2"; out="${3:-art/mascot/v3}"
mkdir -p "$out"
ffmpeg -hide_banner -loglevel error -y -i "$in" \
  -vf "fps=15,colorkey=0x0047FF:0.28:0.08,despill=type=blue:mix=0.6,scale=512:512:flags=lanczos:force_original_aspect_ratio=decrease,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000,format=rgba" \
  "$out/${state}_%02d.png"
ls "$out"/${state}_*.png | wc -l | xargs echo "frames:"
