#!/usr/bin/env bash
# 用法: art/tools/video2frames.sh <input.mp4> <state> [out_dir=art/mascot/v3] [key=auto]
# 抠掉纯蓝背景（自动取色）→ 保持视频原始帧率，不抽帧 → 512x512 透明 PNG 序列: <out>/<state>_NNN.png（帧率写进 <out>/<state>.fps）
set -euo pipefail
in="$1"; state="$2"; out="${3:-art/mascot/v3}"; key="${4:-auto}"
if [ "$key" = auto ]; then
  # 取首帧四个角的平均色作为抠像色
  key=$(ffmpeg -hide_banner -loglevel error -i "$in" -vframes 1 -vf "crop=16:16:0:0,scale=1:1" -f rawvideo -pix_fmt rgb24 - | od -An -tu1 | head -1 | awk '{printf "0x%02X%02X%02X",$1,$2,$3}')
fi
echo "key: $key"
mkdir -p "$out"
ffmpeg -hide_banner -loglevel error -y -i "$in" \
  -vf "colorkey=$key:0.28:0.08,despill=type=blue:mix=0.6,scale=512:512:flags=lanczos:force_original_aspect_ratio=decrease,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000,format=rgba" \
  "$out/${state}_%03d.png"
ffprobe -v error -select_streams v:0 -show_entries stream=r_frame_rate -of csv=p=0 "$in" > "$out/${state}.fps"
ls "$out"/${state}_*.png | wc -l | xargs echo "frames:"
