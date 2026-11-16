#!/usr/bin/env python3
"""Local-only OCR robustness probe. Reads private crops, writes results/text only under out/.
Never prints OCR text or expected names."""
from PIL import Image, ImageEnhance, ImageOps
import io, json, re, statistics as st, time, unicodedata
from pathlib import Path

HERE = Path(__file__).parent
OUT = HERE / "out"
CROPS = OUT / "crops"
EXPECTED = json.loads((OUT / "expected.json").read_text())
ROWS = [(311, 523), (529, 747), (756, 971)]


def norm(s: str) -> str:
    s = unicodedata.normalize("NFKC", s or "")
    return re.sub(r"\s+", "", s)


def make_crops():
    src = Image.open("/Users/cc/code/pocket-agent/m0/out/10AF3N0RRS003MT/wechat-alt.jpg").convert("RGB")
    for i, (t, b) in enumerate(ROWS, 1):
        src.crop((0, t, 1260, b)).save(CROPS / f"row{i}_full.png")
        src.crop((220, t + 25, 900, t + 115)).save(CROPS / f"row{i}_name.png")
        src.crop((220, t + 25, 1100, t + 115)).save(CROPS / f"row{i}_name_wide.png")


def variants(img):
    yield "clean", img
    for name, f in (("scale_0.5", 0.5), ("scale_0.75", 0.75)):
        yield name, img.resize((max(1, int(img.width * f)), max(1, int(img.height * f))), Image.LANCZOS)
    buf = io.BytesIO(); img.save(buf, "JPEG", quality=50); buf.seek(0)
    yield "jpeg_q50", Image.open(buf).convert("RGB")
    yield "bright_0.75", ImageEnhance.Brightness(img).enhance(0.75)
    yield "bright_1.25", ImageEnhance.Brightness(img).enhance(1.25)
    yield "invert", ImageOps.invert(img)


def line_texts(result):
    """result: [[box, text, score], ...]; return texts in reading order."""
    if not result:
        return []
    def key(item):
        box = item[0]
        top = min(p[1] for p in box)
        left = min(p[0] for p in box)
        return (round(top / 10), left)
    return [norm(item[1]) for item in sorted(result, key=key)]


def first_name_line(result, width, height):
    """For a full row crop: the leftmost title box (ignore time/badge/preview)."""
    if not result:
        return ""
    items = []
    for box, text, score in result:
        left = min(p[0] for p in box); top = min(p[1] for p in box)
        # Coordinates are relative so downscaled variants still find the title.
        if 0.14 * width <= left < 0.56 * width and top < 0.62 * height:
            items.append((top, left, norm(text)))
    items.sort()
    return items[0][2] if items else ""


def main():
    from rapidocr_onnxruntime import RapidOCR
    engine = RapidOCR()
    make_crops()
    report = {"engine": "rapidocr_onnxruntime", "clean": {}, "variants": {}, "latency": {}, "wide_name": {}}

    def run(img):
        t0 = time.perf_counter()
        result, _ = engine(__import__("numpy").array(img))
        return line_texts(result), first_name_line(result or [], img.width, img.height), time.perf_counter() - t0

    # Warm-up (not counted).
    run(Image.open(CROPS / "row1_name.png"))

    for i in range(3):
        name_img = Image.open(CROPS / f"row{i+1}_name.png").convert("RGB")
        full_img = Image.open(CROPS / f"row{i+1}_full.png").convert("RGB")
        expected = norm(EXPECTED[i])
        name_text, _, _ = run(name_img)
        full_text, full_name, _ = run(full_img)
        report["clean"][f"row{i+1}"] = {
            "name_exact": "".join(name_text) == expected,
            "name_ocr_boxes": len(name_text),
            "full_exact": "".join(full_text) == expected,
            "full_name_line_exact": full_name == expected,
            "full_boxes": len(full_text),
        }
        # per-crop clean latency (3 runs each)
        for label, img in (("name", name_img), ("full", full_img)):
            ts = []
            for _ in range(3):
                ts.append(run(img)[2])
            report["latency"].setdefault(label, []).append(round(st.median(ts) * 1000, 1))

    for region in ("name", "full"):
        report["variants"][region] = {}
        for var, _ in variants(Image.open(CROPS / "row1_name.png")):
            ok = 0
            for i in range(3):
                img = Image.open(CROPS / f"row{i+1}_{region}.png").convert("RGB")
                variant_img = dict(variants(img))[var]
                name_text, full_name, _ = run(variant_img)
                got = "".join(name_text) if region == "name" else full_name
                ok += int(got == norm(EXPECTED[i]))
            report["variants"][region][var] = ok

    # Wide name region (demonstrates the right-side badge/time interference).
    for i in range(3):
        img = Image.open(CROPS / f"row{i+1}_name_wide.png").convert("RGB")
        name_text, _, _ = run(img)
        report["wide_name"][f"row{i+1}"] = "".join(name_text) == norm(EXPECTED[i])

    # Optional PaddleOCR, only if importable and cheap enough to construct.
    try:
        from paddleocr import PaddleOCR  # type: ignore
        p = PaddleOCR(use_angle_cls=False, lang="ch", show_log=False)
        ok = 0
        for i in range(3):
            img = __import__("numpy").array(Image.open(CROPS / f"row{i+1}_name.png").convert("RGB"))
            res = p.ocr(img, cls=False)
            texts = []
            for line in res or []:
                if line:
                    for item in line:
                        texts.append(norm(item[1][0]))
            ok += int("".join(texts) == norm(EXPECTED[i]))
        report["paddleocr_name_exact"] = ok
    except Exception as e:
        report["paddleocr"] = f"unavailable: {type(e).__name__}: {str(e)[:160]}"

    # Model files on disk.
    import rapidocr_onnxruntime, pathlib
    root = pathlib.Path(rapidocr_onnxruntime.__file__).parent
    files = []
    for p in root.rglob("*.onnx"):
        files.append({"path": str(p.relative_to(root)), "bytes": p.stat().st_size})
    report["models"] = {"root": str(root), "files": files, "total_bytes": sum(f["bytes"] for f in files)}

    (OUT / "ocr_results.json").write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(json.dumps({k: report[k] for k in ("clean", "variants", "latency", "wide_name", "paddleocr", "paddleocr_name_exact") if k in report}, ensure_ascii=False, indent=1))
    print("models", [(f["path"], f["bytes"]) for f in files], "total", report["models"]["total_bytes"])


if __name__ == "__main__":
    main()
