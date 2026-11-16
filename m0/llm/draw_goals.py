#!/usr/bin/env python3
"""Draw goal boxes on a screen's screenshot for visual verification (local only)."""
import json, sys, pathlib
from PIL import Image, ImageDraw
H = pathlib.Path(__file__).parent
OUT = H.parents[0] / "out" / "10AF3N0RRS003MT"
screen, dst = sys.argv[1], sys.argv[2]
im = Image.open(OUT / f"{screen}.jpg").convert("RGB"); dr = ImageDraw.Draw(im)
for g in json.loads((H / "goals.json").read_text())["goals"]:
    if g["screen"] == screen:
        for b in g["boxes"]:
            dr.rectangle(b, outline=(255, 0, 255), width=6); dr.text((b[0] + 6, b[1] + 4), g["id"], fill=(255, 0, 255))
im.thumbnail((700, 1600)); im.save(dst)
