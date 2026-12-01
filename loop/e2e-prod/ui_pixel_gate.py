#!/usr/bin/env python3
"""Zero-dependency PNG pixel gate for detecting bottom white navigation bar / top white haze regressions.

Decodes 8-bit PNG images using Python's built-in `struct` + `zlib` (no Pillow/numpy dependency).
Exit codes:
  0 = PASS
  2 = FAIL (white bar detected or color diverges from theme background)
  4 = UNVERIFIED (missing/corrupt image or invalid rect)
"""
from __future__ import annotations

import argparse
import json
import struct
import sys
import zlib
from pathlib import Path
from typing import Any

PNG_SIG = b"\x89PNG\r\n\x1a\n"

THEME_BG = {
    "light": (237, 239, 243),  # #EDEFF3
    "dark": (5, 7, 13),        # #05070D
}


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def decode_png_rgb(path: Path) -> tuple[int, int, list[bytearray]]:
    """Decode an 8-bit non-interlaced PNG into per-row RGB bytearrays (3 bytes/pixel)."""
    data = path.read_bytes()
    if len(data) < 8 or data[:8] != PNG_SIG:
        raise ValueError("Not a valid PNG signature")

    pos = 8
    width = height = bit_depth = color_type = interlace = 0
    palette: list[tuple[int, int, int]] = []
    idat_chunks: list[bytes] = []

    while pos + 8 <= len(data):
        length, ctype = struct.unpack(">I4s", data[pos : pos + 8])
        pos += 8
        chunk_data = data[pos : pos + length]
        pos += length + 4  # skip CRC
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, _comp, _filt, interlace = struct.unpack(">IIBBBBB", chunk_data)
        elif ctype == b"PLTE":
            palette = [
                (chunk_data[i], chunk_data[i + 1], chunk_data[i + 2])
                for i in range(0, len(chunk_data) - 2, 3)
            ]
        elif ctype == b"IDAT":
            idat_chunks.append(chunk_data)
        elif ctype == b"IEND":
            break

    if width <= 0 or height <= 0:
        raise ValueError("Missing or invalid IHDR")
    if bit_depth != 8:
        raise ValueError(f"Unsupported PNG bit_depth={bit_depth} (expected 8)")
    if interlace != 0:
        raise ValueError(f"Unsupported interlaced PNG (interlace={interlace})")

    channels_map = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
    if color_type not in channels_map:
        raise ValueError(f"Unsupported PNG color_type={color_type}")
    bpp = channels_map[color_type]
    stride = width * bpp

    raw = zlib.decompress(b"".join(idat_chunks))
    expected_len = height * (1 + stride)
    if len(raw) < expected_len:
        raise ValueError(f"Truncated IDAT payload: got {len(raw)}, expected {expected_len}")

    prev_row = bytearray(stride)
    rgb_rows: list[bytearray] = []
    offset = 0
    for _y in range(height):
        ftype = raw[offset]
        offset += 1
        scan = bytearray(raw[offset : offset + stride])
        offset += stride

        if ftype == 0:
            pass
        elif ftype == 1:
            for i in range(bpp, stride):
                scan[i] = (scan[i] + scan[i - bpp]) & 0xFF
        elif ftype == 2:
            for i in range(stride):
                scan[i] = (scan[i] + prev_row[i]) & 0xFF
        elif ftype == 3:
            for i in range(stride):
                left = scan[i - bpp] if i >= bpp else 0
                scan[i] = (scan[i] + ((left + prev_row[i]) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(stride):
                left = scan[i - bpp] if i >= bpp else 0
                up = prev_row[i]
                up_left = prev_row[i - bpp] if i >= bpp else 0
                scan[i] = (scan[i] + _paeth(left, up, up_left)) & 0xFF
        else:
            raise ValueError(f"Unsupported PNG filter type {ftype}")

        prev_row = scan
        rgb = bytearray(width * 3)
        if color_type == 6:
            for x in range(width):
                rgb[x * 3 : x * 3 + 3] = scan[x * 4 : x * 4 + 3]
        elif color_type == 2:
            rgb[:] = scan
        elif color_type == 0:
            for x in range(width):
                v = scan[x]
                rgb[x * 3] = v
                rgb[x * 3 + 1] = v
                rgb[x * 3 + 2] = v
        elif color_type == 4:
            for x in range(width):
                v = scan[x * 2]
                rgb[x * 3] = v
                rgb[x * 3 + 1] = v
                rgb[x * 3 + 2] = v
        elif color_type == 3:
            for x in range(width):
                idx = scan[x]
                r, g, b = palette[idx] if idx < len(palette) else (0, 0, 0)
                rgb[x * 3] = r
                rgb[x * 3 + 1] = g
                rgb[x * 3 + 2] = b
        rgb_rows.append(rgb)

    return width, height, rgb_rows


def _sample_rect(
    rgb_rows: list[bytearray],
    width: int,
    height: int,
    rect: tuple[int, int, int, int],
    white_threshold: float,
) -> dict[str, Any]:
    x1, y1, x2, y2 = rect
    x1 = max(0, min(x1, width))
    x2 = max(0, min(x2, width))
    y1 = max(0, min(y1, height))
    y2 = max(0, min(y2, height))
    if x2 <= x1 or y2 <= y1:
        raise ValueError(f"Empty sample rect after clamping: {(x1, y1, x2, y2)}")

    r_sum = g_sum = b_sum = 0
    white_cnt = 0
    near_white_cnt = 0
    px_cnt = 0
    row_stats: list[dict[str, Any]] = []
    row_width = x2 - x1
    for y in range(y1, y2):
        row = rgb_rows[y]
        rr = rg = rb = 0
        row_nw = 0
        row_pw = 0
        for x in range(x1, x2):
            base = x * 3
            r = row[base]
            g = row[base + 1]
            b = row[base + 2]
            r_sum += r
            g_sum += g
            b_sum += b
            rr += r
            rg += g
            rb += b
            if r >= white_threshold and g >= white_threshold and b >= white_threshold:
                white_cnt += 1
            if r >= 252 and g >= 252 and b >= 252:
                row_pw += 1
            if r >= 245 and g >= 245 and b >= 245:
                near_white_cnt += 1
                row_nw += 1
            px_cnt += 1
        rm = rr / row_width
        gm = rg / row_width
        bm = rb / row_width
        row_stats.append(
            {
                "y": y,
                "minChannel": min(rm, gm, bm),
                "luma": (rm + gm + bm) / 3.0,
                "nearWhiteRatio": row_nw / row_width,
                "pureWhitePixelRatio": row_pw / row_width,
            }
        )

    mean_rgb = [round(r_sum / px_cnt, 2), round(g_sum / px_cnt, 2), round(b_sum / px_cnt, 2)]
    return {
        "rect": [x1, y1, x2, y2],
        "pixelCount": px_cnt,
        "meanRgb": mean_rgb,
        "pureWhiteRatio": round(white_cnt / px_cnt, 4),
        "nearWhiteRatio": round(near_white_cnt / px_cnt, 4),
        "rowStats": row_stats,
    }


def _parse_rect(rect_str: str | None) -> tuple[int, int, int, int] | None:
    if not rect_str:
        return None
    parts = [int(p.strip()) for p in rect_str.split(",")]
    if len(parts) != 4:
        raise ValueError(f"Expected 4 ints for rect, got: {rect_str}")
    return (parts[0], parts[1], parts[2], parts[3])


def evaluate_ui_pixels(
    image_path: Path,
    theme: str = "light",
    rect: tuple[int, int, int, int] | None = None,
    top_rect: tuple[int, int, int, int] | None = None,
    tolerance: float = 16.0,
    white_threshold: float = 248.0,
) -> dict[str, Any]:
    if theme not in THEME_BG:
        return {
            "schema": "miodo.e2e-prod.pixel/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "violations": [f"Unknown theme: {theme}"],
        }
    if not image_path.is_file():
        return {
            "schema": "miodo.e2e-prod.pixel/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "violations": [f"Image not found: {image_path}"],
        }

    try:
        width, height, rgb_rows = decode_png_rgb(image_path)
    except Exception as exc:
        return {
            "schema": "miodo.e2e-prod.pixel/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "violations": [f"PNG decode error: {exc}"],
        }

    if rect is None:
        # Proportional to 1260x2800 Rect(0, 2737, 1260, 2800) -> bottom 63px
        y1 = max(0, min(height - 1, round(height * 2737 / 2800)))
        sample_bottom = (0, y1, width, height)
    else:
        sample_bottom = rect

    try:
        bottom_raw = _sample_rect(rgb_rows, width, height, sample_bottom, white_threshold)
        top_raw = (
            _sample_rect(rgb_rows, width, height, top_rect, white_threshold)
            if top_rect is not None
            else None
        )
        # Sample middle body band as page reference brightness
        body_y1 = max(0, min(height - 1, height // 3))
        body_y2 = max(body_y1 + 1, min(height, (height * 2) // 3))
        page_ref = _sample_rect(rgb_rows, width, height, (0, body_y1, width, body_y2), white_threshold)
    except ValueError as exc:
        return {
            "schema": "miodo.e2e-prod.pixel/1",
            "verdict": "UNVERIFIED",
            "exitCode": 4,
            "violations": [str(exc)],
        }

    bottom_rows = bottom_raw.pop("rowStats", [])
    top_rows = top_raw.pop("rowStats", []) if top_raw is not None else []
    page_ref.pop("rowStats", None)
    bottom_stats = bottom_raw
    top_stats = top_raw

    target_bg = THEME_BG[theme]
    mean_rgb = bottom_stats["meanRgb"]
    deltas = [round(abs(mean_rgb[i] - target_bg[i]), 2) for i in range(3)]
    max_delta = max(deltas)

    violations: list[str] = []
    if (
        all(c >= white_threshold for c in mean_rgb)
        or bottom_stats["pureWhiteRatio"] >= 0.70
    ):
        violations.append(
            f"BOTTOM_WHITE_BAR_DETECTED: bottom meanRgb={mean_rgb}, pureWhiteRatio={bottom_stats['pureWhiteRatio']}"
        )
    if max_delta > tolerance:
        violations.append(
            f"BOTTOM_COLOR_MISMATCH: meanRgb={mean_rgb} vs target {list(target_bg)} (maxDelta={max_delta} > {tolerance})"
        )

    # Light mode semi-transparent white scrim & narrow horizontal white strip detection:
    # - 30%-40% white scrim raises bottom mean RGB relative to #EDEFF3 (237,239,243) by +4..+18 across all 3 channels.
    # - Narrow horizontal white strip requires >= 8 consecutive near-white rows (filtering 3px card dividers).
    if theme == "light" and bottom_rows:
        pos_deltas = [round(mean_rgb[i] - target_bg[i], 2) for i in range(3)]
        bottom_stats["positiveChannelDeltas"] = pos_deltas
        if all(d >= 3.0 for d in pos_deltas) and max(pos_deltas) >= 4.5:
            violations.append(
                f"BOTTOM_WHITE_SCRIM_DETECTED: bottom meanRgb={mean_rgb} vs {list(target_bg)} "
                f"(positiveDeltas={pos_deltas})"
            )

        page_luma = sum(page_ref["meanRgb"]) / 3.0
        target_luma = sum(target_bg) / 3.0
        ref_luma = min(page_luma, target_luma)
        nw_flags = [
            (r["minChannel"] >= 245.0 or r["nearWhiteRatio"] >= 0.80) and (r["luma"] - ref_luma >= 6.0)
            for r in bottom_rows
        ]
        max_consec = cur_consec = 0
        for flag in nw_flags:
            if flag:
                cur_consec += 1
                max_consec = max(max_consec, cur_consec)
            else:
                cur_consec = 0
        nw_row_ratio = sum(1 for f in nw_flags if f) / len(nw_flags)
        bottom_stats["nearWhiteRowRatio"] = round(nw_row_ratio, 4)
        bottom_stats["maxConsecutiveNearWhiteRows"] = max_consec
        if max_consec >= 8 or nw_row_ratio >= 0.50:
            violations.append(
                f"BOTTOM_NEAR_WHITE_SCRIM_OR_STRIP: nearWhiteRowRatio={bottom_stats['nearWhiteRowRatio']}, "
                f"maxConsecRows={max_consec}, meanRgb={mean_rgb}"
            )

    if top_stats is not None:
        t_mean = top_stats["meanRgb"]
        if all(c >= white_threshold for c in t_mean) or top_stats["pureWhiteRatio"] >= 0.85:
            violations.append(
                f"TOP_WHITE_HAZE_DETECTED: top meanRgb={t_mean}, pureWhiteRatio={top_stats['pureWhiteRatio']}"
            )
        elif theme == "dark":
            top_deltas = [round(abs(t_mean[i] - target_bg[i]), 2) for i in range(3)]
            top_max_delta = max(top_deltas)
            top_luma = round(sum(t_mean) / 3.0, 2)
            top_stats["channelDeltas"] = top_deltas
            top_stats["maxChannelDelta"] = top_max_delta
            top_stats["meanLuma"] = top_luma
            if top_luma > 35.0 or top_max_delta > tolerance:
                violations.append(
                    f"TOP_HAZE_OR_COLOR_MISMATCH: top meanRgb={t_mean}, meanLuma={top_luma}, "
                    f"maxDelta={top_max_delta} > {tolerance}"
                )
        elif theme == "light" and top_rows:
            # Distinguish normal #F7F8FA (247,248,250) light top bar from pure-white (#FFFFFF, min>=252) status bar occlusion
            leading_pw = 0
            for r in top_rows:
                if r["minChannel"] >= 252.0 or r["pureWhitePixelRatio"] >= 0.85:
                    leading_pw += 1
                else:
                    break
            leading_pw_ratio = leading_pw / len(top_rows)
            top_stats["leadingPureWhiteRatio"] = round(leading_pw_ratio, 4)
            if leading_pw_ratio >= 0.15:
                violations.append(
                    f"TOP_WHITE_BAR_DETECTED: top meanRgb={t_mean}, "
                    f"leadingPureWhiteRatio={top_stats['leadingPureWhiteRatio']}"
                )

    verdict = "PASS" if not violations else "FAIL"
    exit_code = 0 if verdict == "PASS" else 2
    return {
        "schema": "miodo.e2e-prod.pixel/1",
        "verdict": verdict,
        "exitCode": exit_code,
        "imageSize": [width, height],
        "theme": theme,
        "targetBgRgb": list(target_bg),
        "tolerance": tolerance,
        "whiteThreshold": white_threshold,
        "bottom": bottom_stats,
        "channelDeltas": deltas,
        "maxChannelDelta": max_delta,
        "top": top_stats,
        "violations": violations,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="UI screenshot bottom/top white-bar pixel gate")
    parser.add_argument("--image", required=True, help="Path to PNG screenshot")
    parser.add_argument("--theme", choices=["light", "dark"], default="light", help="Expected UI theme")
    parser.add_argument("--rect", default=None, help="Explicit bottom sample rect x1,y1,x2,y2")
    parser.add_argument("--top-rect", default=None, help="Optional top sample rect x1,y1,x2,y2")
    parser.add_argument("--tolerance", type=float, default=16.0, help="Max allowed per-channel RGB delta")
    parser.add_argument("--white-threshold", type=float, default=248.0, help="Pure white RGB threshold")
    parser.add_argument("--out", default=None, help="Optional JSON output path")
    args = parser.parse_args(argv)

    result = evaluate_ui_pixels(
        image_path=Path(args.image),
        theme=args.theme,
        rect=_parse_rect(args.rect),
        top_rect=_parse_rect(args.top_rect),
        tolerance=args.tolerance,
        white_threshold=args.white_threshold,
    )

    if args.out:
        out_p = Path(args.out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    b_mean = (result.get("bottom") or {}).get("meanRgb")
    print(
        f"ui_pixel_gate: {result['verdict']} theme={args.theme} "
        f"bottomMean={b_mean} maxDelta={result.get('maxChannelDelta')}"
    )
    for v in result["violations"]:
        print(f"  - {v}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
