# T8 — image-only tap grounding on `wechat-alt`

Model: `commandcode/deepseek/deepseek-v4.1-flash` via OCX (`http://127.0.0.1:10100/v1`).
Only `wechat-alt` and `taobao` images were sent; no other screen. Frozen goals and scoring in
`goals.json` were not changed. Default `eval.py` behaviour (normalized 0–1000, half-size image,
one call) is unchanged; all T8 behaviour is behind new flags. The default half-image JPEG was
checked byte-identical to the old path (44,218 bytes for `wechat-alt`), and the default prompt
hash is unchanged.

## Variants

| variant | what it sends | implementation |
|---|---|---|
| baseline (existing run, reference) | half image, normalized coords | `eval.py` defaults |
| grid (existing run, reference) | half image + red 0–1000 grid | `--grid` |
| **V1 pixel** | half image (630×1400), tap_xy in image pixels | `--coords pixel`; convert `x*1260/630`, `y*2800/1400` |
| **V2 pixel full** | full image (1260×2800, JPEG q80), tap_xy in image pixels | `--coords pixel --full`; 1:1 conversion |
| **V3 zoom** | half image for coarse call, then a 600×600 screen-px crop around the coarse point upscaled 2× (1200×1200), tap_xy in crop pixels | `--zoom`; both calls counted |

## Results — `wechat-alt` (8 goals × 3 reps; image rows only)

`hits/n` = points inside the frozen goal box, tree+img condition.

| variant | hits/n (tree+img) | p50 latency | mean prompt tokens | result file |
|---|---:|---:|---:|---|
| baseline (norm, half) | 13/24 | 2.42 s | 1012.1 | `results/20261116-023927-3240.jsonl` |
| grid (norm, half) | 14/24 | 2.65 s | 1040.1 | `results/20261116-024154-8dc6.jsonl` |
| **V1 pixel (half)** | **23/24** | **2.28 s** | **1040.1** | `results/20261116-025629-7de6.jsonl` |
| V2 pixel (full) | 13/24 | 2.84 s | 1442.1 | `results/20261116-025715-2da3.jsonl` |
| V3 zoom | 19/24 | 6.85 s | 2438.0 | `results/20261116-025808-8977.jsonl` |

Tree-only rows for reference: V1 8/24 (empty app tree; the model guesses from prior), V2 9/24,
V3 10/24. They are not the comparison of interest.

## Miss pattern

**V1 the only wechat miss is a near-edge miss, not a systematic offset.** g50 rep 2 was
`(790, 2624)` against box `[630, 2629, 945, 2800]`: x correct, y only 5 px above the top edge.
All other V1 points are inside their boxes (list rows at y≈420–920, tabs at y≈2634–2736,
icons at y≈220–228). This removes the old ~150 px y-offset.

**V2 full-resolution made list-row grounding worse.** Full-resolution pixel mode misses all
three g45 reps and all three g46 reps: points were y≈420–600 while boxes were y≈529–747 and
756–971 (50–370 px high). g44 hit only 1/3 (two points at y 290/274, box starts 311), g47 1/3
(two points at y 159/166, box starts 174), g48 2/3 (one point at y 170). Bottom tabs still hit
3/3. The extra pixels did not help; prompt cost rose from ~1040 to ~1442 tokens.

**V3 zoom was limited by the coarse point and often did not refine.** Hits 19/24; misses:
g50 0/3 (coarse y 1851/1946/2601 vs box top 2629; the 2601 one is only 28 px high), g45 1/3
(coarse y 465 vs box 529), g46 1/3 (coarse y 1386 vs box 756–971). In 8/24 second calls the
model returned exactly `(600,600)`, the crop center, so the “precise” point was just the coarse
point; when the coarse point is >300 px outside the target, a 600 px crop cannot contain it.
Latency doubled (6.85 s) and prompt tokens rose to ~2438.

## Taobao check with the best variant (V1)

Command:

```sh
python3 eval.py commandcode/deepseek/deepseek-v4.1-flash 3 taobao \
  --coords pixel --goals g08,g09,g10,g11,g12
```

These are the five `not_in_tree` goals; only these five were run, to stay inside the ~200-call
budget. Result: `results/20261116-025945-8cb0.jsonl`.

| condition | hits/n | p50 | mean prompt tokens | result file |
|---|---:|---:|---:|---|
| tree only | 0/15 | 6.82 s | 1226.8 | `results/20261116-025945-8cb0.jsonl` |
| tree+img, V1 pixel | 6/15 | 4.6 s | 1813.8 | `results/20261116-025945-8cb0.jsonl` |

Per goal: g08 2/3, g09 1/3, g10 0/3, g11 2/3, g12 0/3.

The misses are again near-edge, not a large systematic offset:
g08 `(280,524)` vs box bottom 520 (4 px low); g10 `(880,556)` vs top 560 (4 px high), plus two
20–70 px low; g11 one 67 px below; g12 one 30 px left and two 30–42 px below; g09 one 43 px
right. The older `eco` tree+img run got 9/15 on these five (`results/20261116-001733-6c9b.jsonl`),
but that is a different model and cannot be compared directly. Against tree-only (0/15) V1 is
clearly better; a same-model tree+img baseline was not run because the total call budget was
already 200. So “does not hurt” is not established against a same-model tree+img baseline on
taobao; it is established against tree-only, and the miss pattern is bounded/near-edge.

## Budget

Actual model calls: V1 48 + V2 48 + V3 72 (two calls per image row) + taobao 30 + one 2-call
smoke (g47, excluded) = **200**. No transport retries were needed.

## Takeaway

V1 (`--coords pixel` on the half-size image) is the clear win for image-only screens: 23/24 vs
13/24 baseline, same latency, same prompt cost. Two-stage zoom costs 3× latency and still
depends on the coarse point; full-resolution pixel coordinates did not help and made list rows
worse. Remaining V1 errors are small near-edge errors (about 4–70 px) on small targets; a small
coordinate tolerance/box margin or a calibration step is the next thing to test, not more zoom.
