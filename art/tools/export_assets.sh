#!/usr/bin/env bash
# art/mascot/v4/<state>_NNN.png → appui/src/main/assets/mascot/<state>/NNN.webp（320px，有损 q82，保留透明）
set -euo pipefail
cd "$(dirname "$0")/../.."
src="${1:-art/mascot/v4}"; dst=appui/src/main/assets/mascot
rm -rf "$dst"; mkdir -p "$dst"
cp "$src/manifest.json" "$dst/manifest.json"
for f in "$src"/*_[0-9][0-9][0-9].png; do
  b=$(basename "$f" .png); state=${b%_*}; n=${b##*_}
  mkdir -p "$dst/$state"
  cwebp -quiet -q 82 -alpha_q 90 -resize 320 320 "$f" -o "$dst/$state/$n.webp"
done
du -sh "$dst"
