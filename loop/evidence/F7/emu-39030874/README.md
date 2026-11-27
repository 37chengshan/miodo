# F7 · emulator smoke of the Mika path at 39030874 (2026-11-27, main agent)

Emulator `sdk_gphone64_arm64` Android 14, debug APK seeded with the eco model, `--engine mika`.

| attempt | dir | result | cause |
| --- | --- | --- | --- |
| 1 | vd01/20261127-212223 | false FAIL in 8 s | runner read the previous run's probe.txt (fixed: probe removed before start); vd01 still sent a replay plan to a model-driven loop (fixed: no replay on mika) |
| 2 | vd01/20261127-212319 | FAIL | runner's force-stop removed our service from enabled_accessibility_services (fixed: value restored after the stop, launch without -S) |
| 3 | vd01/20261127-212407 | BLOCKED, 300 s | auto mode needs the wireless-debugging transport; the emulator has none. Runner never applied the mode it recorded (fixed: `--es runMode`, debug only) |
| 4 | vd01/20261127-212957 | **FAIL, real** | Mika loop ran on the main screen: opened Settings, scrolled to "About emulated device", then could not tap it. See below. |

## Attempt 4: why the Mika path cannot tap

From `model-trace.slice.jsonl` and `journal.jsonl` in attempt 4:

1. The observation handed to the model carries the host's refs (`android:id/title`, `path:370:…`), but Mika's tool
   argument check (`mika-loop-core/.../tool/Args.kt:110`) only accepts `@eN`. Every `phone_tap` with a ref was
   rejected as `ref: must look like @e3`; `phone_list_elements` / `phone_query` also return host refs.
2. A coordinate tap is refused outright: `GateScreenPort.tapPoint` returns `point_not_addressable`
   (`agent/.../mika/GateScreenPort.kt:97-99`). `back()` and `pressKey()` are refused too (lines 121-123).
3. Only `scroll` worked, because it falls back to the first scrollable element; the third scroll hit the end and
   the gate handed back `scroll_failed`, which ended the run.
4. The card then said 「手机不肯执行这一步」, though the phone refused nothing: the loop had no usable tap.
5. Trace rows all say `phase=screen turn=0` (MikaRunContext is built with a constant), and the journal's
   `toolCallId` is the target ref, not the model's call id.
6. Two model calls failed (`Network` after 34.5 s, `BadResponse` after 12.9 s); the loop carried on after the first.
