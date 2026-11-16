# T6 — aggregate sibling/child text onto clickable tree nodes

Context: D2 in `m0/findings.md`: vivo Settings rows are clickable containers with no
text/desc while the visible text lives on a same-box non-clickable sibling (and sometimes on a
child). The model then taps the wrong row. This task adds an opt-in serializer mode; default
behaviour is untouched.

## Implementation

- New `m0/llm/tree_agg.py` is used by `eval.py` for tree serialization.
- `eval.py` has a new `--agg` flag (default **off**).
- For a clickable element with no own `text`/`desc`:
  1. aggregate non-clickable descendants (true `parent` links when synthetic/available,
     otherwise geometrically contained non-clickable nodes), in reading order, deduped;
  2. if still empty, aggregate non-clickable same-box sibling texts whose bounds are fully
     inside the clickable, nearest first.
  - never use another clickable element as a text source;
  - never cross windows;
  - never steal text belonging to a nested clickable's subtree;
  - aggregate at most 40 chars;
  - mark derived labels as `text~="…"` (own labels stay `"…"`).
- `--agg` off reproduces the previous serialization byte-for-byte; this was checked against the
  HEAD implementation on `settings` and `wechat-alt` (rows and element maps equal).

## Tests

`python3 -m pytest -q m0/llm/test_agg.py` → **9 passed**.

Covers: child label, same-box sibling, same-box sibling in a flat dump, nested clickables
(inner keeps its own; outer cannot steal inner-child text), cross-window exclusion, 40-char
truncation, reading order + dedup, default-off no derived label.

## Settings evaluation

Both runs: `commandcode/deepseek/deepseek-v4.1-flash`, 3 reps, `settings` screen only, default
normalized coordinates and half image. 48 calls per run; **96 total** (≤120 budget). No other
screen was sent.

| stratum | tree, no agg | tree+img, no agg | tree, --agg | tree+img, --agg |
|---|---:|---:|---:|---:|
| labeled | 21/21 | 19/21 | 21/21 | 21/21 |
| unlabeled | 3/3 | 3/3 | 3/3 | 3/3 |
| **all** | **24/24** | **22/24** | **24/24** | **24/24** |

Strict-ref counts equal the hit counts in this run.

| run | tree p50 / mean prompt | tree+img p50 / mean prompt | result |
|---|---|---|---|
| no agg | 1.93 s / 1371 tok | 2.41 s / 1930 tok | `results/20261116-043607-f37a.jsonl` |
| `--agg` | 1.75 s / 1449 tok | 2.89 s / 2008 tok | `results/20261116-043645-0d7e.jsonl` |

Aggregation marked 11 clickable rows with `text~=` labels on this screen, including the
Bluetooth row (goal g26), the notification row (g32), and the account row. The two baseline
tree+img misses were both g26: the model tapped ref 26 (the next row) instead of the Bluetooth
row. With `--agg` all three g26 reps tapped ref 22/23, and all tree+img cells became 24/24.
No regression was observed in tree-only or the unlabeled stratum.

## Notes / limits

- This is one screen, one model, 3 reps; the unlabeled stratum has only one goal (g32), which was
  already 3/3 without aggregation. The measurable win here is the labeled g26 row, where image
  input previously distracted the model into the next row.
- Aggregated labels can include secondary values (e.g. a status such as “已开启”) in addition to
  the row title; the `text~=` marker tells the model the label is derived. A stricter
  “title-only” extraction would need a layout-specific crop/region rule.
- The production dump has no parent refs, so the same-box sibling fallback is geometric. This is
  exactly the D2 case; nested-clickable exclusion is also geometric in that case.
- `--agg` is opt-in. `goals.json`, scoring, and `m0/findings.md` were not edited.
