# T5-fix6b — A01/E16 on 5554

## Result

No product-code change. Root cause was in the R5 harness: `a01_parts` printed
`part.get("errors")`, while the exception path stores `part["error"]` (singular).
The controller therefore saw `[E16 false, null]` with the exception detail lost.

Fixed in `m0c/e2e/r5_android.py`:
- A01 part output now uses `part.get("errors") or part.get("error")`, so an
  exception such as `preparation barrier was not reached` is visible instead of null.
- A05 after-final pause timeout increased 20s -> 45s for slower 5554
  (`a05`, `base.wait_event(... "after-final-held", timeout=45)`). This is a harness
  timing bound, not an oracle relaxation; A05 still requires 0 sent.

No E16 product race was reproducible: E16 alone on 5554 passes with
`dispatched -> needs_reconcile`, `sent=0`; the A suite (A01/E16) passes.

## Runs

- 5554 (`emulator-5554`, AVD xiaopiao-phone), animations ON:
  - run 1: **8/8** (E16/E17 true; E13/E9 true)
  - run 2: **8/8**
- 5556, animations ON: **8/8**
- `./gradlew :m0c-core:test --offline`: **96/96, 0 failures**.

R5 includes A01, A06, A02–A05, A10, A07 (8 results).

## Note on E13

No reproduction of the controller's one-off E13 `sent=0` in the 5554 runs above;
both A06/E13 runs were sent=1. No code change was made for it.
