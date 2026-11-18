#!/usr/bin/env python3
"""
AUDIT-H-FIX3: check the dim's hole by *pixels*, comparing two screenshots.

`baseline.png` is the same screen with no menu open (no dim). `dimmed.png` has the menu open. For each sample the
script prints both pixels and the ratio, and decides:

  1. the centre of the pressed bubble must be **unchanged** (the hole spared it);
  2. a spot outside the bubble must be **darker by the veil** (8 % in light, 30 % in dark).

Comparing two shots removes every guess about absolute colours, so light and dark share one rule.

  ./hole_pixels.py baseline.png dimmed.png --bubble 216,565,1014,705 --outside 540,1400 --veil 0.08
"""
import argparse
import sys


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("baseline")
    ap.add_argument("dimmed")
    ap.add_argument("--bubble", required=True, help="left,top,right,bottom of the pressed bubble, in px")
    ap.add_argument("--outside", default="", help="x,y of a point that must be dimmed (default: page corner)")
    ap.add_argument("--veil", type=float, default=0.08)
    ap.add_argument("--tolerance", type=float, default=0.02, help="how far the measured veil may be from --veil")
    ap.add_argument("--density", type=float, default=2.625, help="px per dp (xxhdpi on this emulator)")
    ap.add_argument("--rim-dp", type=float, default=3.0, help="just outside the bubble, this far out, must be dimmed")
    args = ap.parse_args()

    from PIL import Image

    base = Image.open(args.baseline).convert("RGB")
    dim = Image.open(args.dimmed).convert("RGB")
    l, t, r, b = (int(v) for v in args.bubble.split(","))
    cx, cy = (l + r) // 2, (t + b) // 2
    ox, oy = (int(v) for v in args.outside.split(",")) if args.outside else (4, base.height // 2)

    def luma(c):
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]

    def veil_at(x, y):
        lb, ld = luma(base.getpixel((x, y))), luma(dim.getpixel((x, y)))
        return (1.0 - ld / lb) if lb else 0.0

    inside = veil_at(cx, cy)
    outside = veil_at(ox, oy)
    # UI-SWEEP: a hole even 1 dp wider than the bubble leaves an undimmed rim that reads as a glow. Just outside
    # the bubble's right edge, the pixel must be dimmed like the page.
    rimx = r + int(args.rim_dp * args.density)
    rim = veil_at(rimx, cy)

    print(f"{'sample':<16}{'at':<14}{'baseline':<20}{'dimmed':<20}{'veil':>8}")
    print(f"{'bubble centre':<16}{f'{cx},{cy}':<14}{str(base.getpixel((cx, cy))):<20}{str(dim.getpixel((cx, cy))):<20}{inside:>8.3f}")
    print(f"{'outside':<16}{f'{ox},{oy}':<14}{str(base.getpixel((ox, oy))):<20}{str(dim.getpixel((ox, oy))):<20}{outside:>8.3f}")
    print(f"{'rim +3dp':<16}{f'{rimx},{cy}':<14}{str(base.getpixel((rimx, cy))):<20}{str(dim.getpixel((rimx, cy))):<20}{rim:>8.3f}")
    print()

    ok_inside = inside <= 0.01
    ok_outside = abs(outside - args.veil) <= args.tolerance
    print(f"hole spared the bubble: {'PASS' if ok_inside else 'FAIL'} (veil {inside:.3f}, want <= 0.01)")
    print(f"outside dimmed:         {'PASS' if ok_outside else 'FAIL'} (veil {outside:.3f}, want {args.veil:.2f}±{args.tolerance:.2f})")
    ok_rim = abs(rim - args.veil) <= args.tolerance
    print(f"no bright rim:          {'PASS' if ok_rim else 'FAIL'} (veil {rim:.3f} at +{args.rim_dp:g}dp, want {args.veil:.2f}±{args.tolerance:.2f})")
    return 0 if (ok_inside and ok_outside and ok_rim) else 1


if __name__ == "__main__":
    sys.exit(main())
