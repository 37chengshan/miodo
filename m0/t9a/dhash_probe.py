#!/usr/bin/env python3
"""64-bit dHash feasibility on the three WeChat list avatars. No network, no OCR, no names."""
from PIL import Image, ImageEnhance
import io, json

SRC = "/Users/cc/code/pocket-agent/m0/out/10AF3N0RRS003MT/wechat-alt.jpg"
ROWS = [(311, 523), (529, 747), (756, 971)]
SIZE = 180
X0 = 40

def crop_avatar(im, top, bottom, dx=0, dy=0):
    cy = (top + bottom) // 2
    left = X0 + dx
    upper = cy - SIZE // 2 + dy
    return im.crop((left, upper, left + SIZE, upper + SIZE)).convert("RGB")

def dhash64(img):
    g = img.convert("L").resize((9, 8), Image.LANCZOS)
    px = list(g.getdata())
    bits = 0
    for y in range(8):
        for x in range(8):
            bits = (bits << 1) | (1 if px[y * 9 + x] > px[y * 9 + x + 1] else 0)
    return bits

def hamming(a, b):
    return (a ^ b).bit_count()

def variants(img):
    out = {}
    for name, f in (("down_0.5", 0.5), ("down_0.75", 0.75)):
        out[name] = img.resize((max(1, int(img.width * f)), max(1, int(img.height * f))), Image.LANCZOS)
    for name, f in (("bright_0.75", 0.75), ("bright_1.25", 1.25)):
        out[name] = ImageEnhance.Brightness(img).enhance(f)
    buf = io.BytesIO(); img.save(buf, "JPEG", quality=50); buf.seek(0)
    out["jpeg_q50"] = Image.open(buf).convert("RGB")
    return out

def main():
    im = Image.open(SRC).convert("RGB")
    base = [crop_avatar(im, t, b) for t, b in ROWS]
    hashes = [dhash64(a) for a in base]
    result = {"pairwise": {}, "intra": {}, "hashes": [hex(h) for h in hashes]}
    for i in range(3):
        for j in range(i + 1, 3):
            result["pairwise"][f"row{i+1}-row{j+1}"] = hamming(hashes[i], hashes[j])
    for i, avatar in enumerate(base):
        row = {}
        for name, v in variants(avatar).items():
            row[name] = hamming(hashes[i], dhash64(v))
        shifts = {}
        for dx, dy in ((4,0),(-4,0),(0,4),(0,-4),(4,4),(4,-4),(-4,4),(-4,-4)):
            shifts[f"shift_{dx:+d}_{dy:+d}"] = hamming(hashes[i], dhash64(crop_avatar(im, ROWS[i][0], ROWS[i][1], dx, dy)))
        row["shift_min"] = min(shifts.values()); row["shift_max"] = max(shifts.values())
        row["shift_variants"] = shifts
        result["intra"][f"row{i+1}"] = row
        avatar.save(f"out/avatar_row{i+1}.png")
    json.dump(result, open("out/dhash.json", "w"), indent=2)
    print(json.dumps({k: result[k] for k in ("pairwise",)}, ensure_ascii=False))
    for i in range(3):
        r = result["intra"][f"row{i+1}"]
        vals = [v for k, v in r.items() if k != "shift_variants"]
        print(f"row{i+1}: intra max={max(vals)} shift_max={r['shift_max']} down={r['down_0.5']},{r['down_0.75']} jpeg={r['jpeg_q50']} bright={r['bright_0.75']},{r['bright_1.25']}")

if __name__ == "__main__":
    main()
