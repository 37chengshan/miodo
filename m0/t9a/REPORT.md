# T9a — offline feasibility for the WeChat recipient gate

Local-only experiment. No screenshot, crop, OCR text, or expected label was sent to any model
or network service. Network was used only for pip wheels and the PP-OCR model files. Crops,
expected labels, and raw OCR output live under `m0/t9a/out/` (git-ignored); this report refers to
rows as row1..row3.

Input: `m0/out/10AF3N0RRS003MT/wechat-alt.jpg`, 1260x2800. The three chat rows are at
y=311–523, 529–747, 756–971. There is no open-chat screenshot yet, so the list-row titles are the
proxy for the chat titles, and the list-row avatars are the proxy for chat-header avatars.

## Method

- OCR: `rapidocr_onnxruntime` **1.4.4**, ONNX Runtime **1.32.0**, PP-OCRv4 detection and
  recognition + mobile direction classifier, CPU. Python 3.12 venv at `m0/t9a/.venv/`.
- Crops:
  - **tight name region**: x=220–900, y=row_top+25..row_top+115 (680x90 px).
  - **wide name region**: x=220–1100 (only used to show right-side badge/time interference).
  - **full row**: x=0–1260, row y range.
  - expected labels: 3 local strings stored only in `out/expected.json`; the strings are the
    list-row titles named by goals g44–g46. They were cross-checked with a local Tesseract 5.5
    (`chi_sim+eng`) pass on the tight crops (3/3).
- Exact match: NFKC + remove all whitespace, compare to the expected row title.
- Variants: downscale 0.5x / 0.75x (LANCZOS), JPEG quality 50, brightness 0.75x / 1.25x,
  and dark-mode inversion (`ImageOps.invert`).
- Latency: wall time of `RapidOCR(...)` per crop, median of 3 runs per row; engine init and first
  inference measured separately.

## OCR results

Clean crops, exact-match:

| region | row1 | row2 | row3 | total |
|---|---:|---:|---:|---:|
| tight name region | pass | pass | pass | **3/3** |
| full row, leftmost title box | pass | pass | pass | **3/3** |
| full row, all OCR text concatenated | fail | fail | fail | **0/3** |

The full-row raw result fails because a row contains title + time + preview text, and row1 also
has an extra 3-character badge/status box on the preview line (x≈991). OCR on the whole row is
therefore not a drop-in title reader; the gate must crop/select the title box.

Robustness (exact-match over the 3 rows):

| transform | tight name region | full row (title box) |
|---|---:|---:|
| clean | 3/3 | 3/3 |
| 0.5x downscale | 3/3 | 3/3 |
| 0.75x downscale | 3/3 | 3/3 |
| JPEG q50 | 3/3 | 3/3 |
| brightness 0.75x | 3/3 | 3/3 |
| brightness 1.25x | 3/3 | 3/3 |
| inverted (dark mode) | 3/3 | 3/3 |

The tight title crop is robust to every tested perturbation. The wide name region is not:
row1 1/1, row2 1/1, **row3 0/1** — a right-side 10-character date/status box starts at x≈948 and
enters the x≤1100 crop, adding text to the title. In the full row, that is why the all-text
comparison fails even though the leftmost title box is correct.

Latency on this Mac (Apple Silicon, CPU; RapidOCR warm):

| crop | per-row median | median of rows |
|---|---:|---:|
| tight name region | 468.6 / 468.4 / 443.8 ms | **~0.45 s** |
| full row | 480.4 / 380.4 / 452.0 ms | **~0.45 s** |

Cold start: import ~163 ms, engine init ~62 ms, first inference ~649 ms. Model files on disk:

| model | bytes | MiB |
|---|---:|---:|
| PP-OCRv4 det | 4,745,517 | 4.53 |
| PP-OCRv4 rec | 10,857,958 | 10.36 |
| mobile cls | 585,532 | 0.56 |
| **total** | **16,189,007** | **15.44** |

PaddleOCR was not installed: the PaddlePaddle macOS arm64 cp312 wheel alone is ~104.5 MB and
PaddleOCR adds its own model downloads; on this link (RapidOCR's ~100 MB of wheels took ~6 min)
it was not “easy”. RapidOCR's PP-OCRv4 already satisfies the OCR requirement.

## dHash on avatars

Avatar crop: 180x180 px at x=40–220, vertically centered on each row. Plain-Python 64-bit dHash
(9x8 grayscale, adjacent-pixel comparison), no external hashing library.

Pairwise Hamming distances between the three avatars:

| pair | Hamming |
|---|---:|
| row1–row2 | 20 |
| row1–row3 | 19 |
| row2–row3 | 23 |

Same-avatar variants (max Hamming for that row):

| row | down 0.75x | down 0.5x | JPEG q50 | bright 0.75x | bright 1.25x | ±4 px shift | shift + brightness/JPEG max |
|---|---:|---:|---:|---:|---:|---:|---:|
| row1 | 0 | 1 | 0 | 0 | 0 | 11 | 12 |
| row2 | 0 | 0 | 1 | 3 | 3 | 9 | 9 |
| row3 | 2 | 2 | 3 | 4 | 4 | 9 | 10 |

**Proposed threshold: Hamming ≤ 12 = same avatar; ≥ 19 = different; 13–18 = ambiguous/ask.**
The observed same-avatar max is 12 (row1, shift+brightness), the observed different-avatar min is
19. If the implementation wants extra tolerance for unseen resampling, 14 is still below 19 but
leaves only a 5-bit gap; for an auto-send gate, 12 is the safer default.

## What fails and why

- **Whole-row OCR**: includes time, preview, and badges; raw exact-match is 0/3. Row1 has an
  extra 3-char badge/status box at x≈991 on the preview line. Crop/select the title box.
- **Wide title crop**: row3 includes a right-side date/status box beginning at x≈948; exact-match
  fails. The tight x≤900 crop avoids it.
- **Clone badge**: the extra row1 badge is a real failure mode for “OCR the row” designs; it does
  not affect the tight title crop in this screenshot.
- **Downscale/JPEG/brightness/invert**: no failure for the tight name crop or the full-row title
  box in this sample.
- **Truncated names / emoji**: not present in these three titles (all exact); no evidence here.
  The gate still needs an ambiguity path for truncated titles and groups, per the draft.
- **Avatar shift**: dHash survived ±4 px, downscale, JPEG q50, and brightness; the worst combined
  case was 12 bits. This is feasible as a secondary check, not as the primary identity signal.

## Recommendation for the gate

1. Crop the title line narrowly (x≈220–900 in this layout) and OCR that, not the whole row.
2. Require exact title match; if OCR returns multiple boxes, use the leftmost title box and treat
   extra right-side/badge boxes as ambiguous, not as part of the name.
3. Require dHash ≤12 against the enrolled avatar; 13–18 → ask the owner; ≥19 → mismatch.
4. Keep group/truncated-title cases on the “ask” path. The open-chat screenshot is still needed
   to validate the actual header title/avatar crop (this experiment uses list-row proxies).

## Artifacts (all local, `out/` is git-ignored)

- `m0/t9a/out/ocr_results.json` — OCR/report metrics and raw OCR text.
- `m0/t9a/out/dhash.json` — all hashes and variant distances.
- `m0/t9a/out/crops/` — row/name/avatar crops.
- `m0/t9a/out/expected.json` — private expected labels; not committed.
- Scripts: `m0/t9a/ocr_probe.py`, `m0/t9a/dhash_probe.py`.
