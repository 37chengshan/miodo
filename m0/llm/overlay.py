#!/usr/bin/env python3
"""Draw application-window element bounds + refs onto the screenshot (labeling aid, never sent to a model)."""
import json, sys, pathlib
from PIL import Image, ImageDraw, ImageFont
OUT = pathlib.Path(__file__).resolve().parents[1] / "out" / "10AF3N0RRS003MT"
dst = pathlib.Path(sys.argv[2])
name = sys.argv[1]
d = json.loads((OUT / f"{name}-imp.json").read_text())
app = {w["id"] for w in d["windows"] if w["type"] == "application" and w.get("active")}
im = Image.open(OUT / f"{name}.jpg").convert("RGB")
dr = ImageDraw.Draw(im)
try:
    font = ImageFont.truetype("/System/Library/Fonts/Supplemental/Arial Bold.ttf", 34)
except Exception:
    font = ImageFont.load_default()
for e in d["elements"]:
    if e["win"] not in app:
        continue
    l, t, r, b = map(int, e["b"].split())
    if r <= l or b <= t:
        continue
    lab = e.get("text") or e.get("desc")
    col = (255, 0, 0) if e.get("click") and not lab else ((0, 160, 255) if e.get("click") else (0, 200, 0))
    dr.rectangle([l, t, r, b], outline=col, width=4)
    dr.rectangle([l, t, l + 22 * len(str(e["ref"])) + 8, t + 38], fill=col)
    dr.text((l + 4, t), str(e["ref"]), fill=(255, 255, 255), font=font)
im.thumbnail((900, 2000))
im.save(dst, quality=85)
