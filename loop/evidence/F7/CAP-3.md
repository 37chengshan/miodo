# CAP-3 · device evidence — swipe/scroll, launch/list and the remaining failures

Branch `37chengshan/cap-3`, cut from `37chengshan/cap-1` (`68fa5c36`). Device: `emulator-5556`, debug APK built
from this branch, engine `mika`, mode `main`. The seeded model was `deepseek-v4.1-flash-eco`; no key is recorded here.

The requested AVD `xiaopiao-phone-3` was not present on this machine (the emulator reported an unknown AVD). The
lease was taken for 5556 and `pa-t5a-clean` (API 34) was used for this batch; the lease was released afterwards and
the instance stopped.

## Runs

All runs reset Settings with `am force-stop com.android.settings` and HOME before starting.

| case | run | final | wall (engine) | observations | actions |
| --- | --- | --- | ---: | ---: | ---: |
| vd01 | 20261129-115351 | Done | 93 741 ms | 6 | 26 |
| vd01 | 20261129-115608 | Done | 67 016 ms | 5 | 12 |
| vd01 | 20261129-115731 | Done | 71 227 ms | 5 | 22 |
| set01 | 20261129-115858 | Done | 80 971 ms | 6 | 19 |
| set01 | 20261129-120031 | Done | 163 135 ms | 6 | 20 |
| set01 | 20261129-120337 | **Failed** | 126 555 ms | 4 | 8 |

`vd01` is 3/3 Done. `set01` is 2/3 Done; the failed run never opened Settings search — the model tapped the search
bar and then tried to type into the still-unopened search surface, exhausted its retries and ended
`Failed Open Settings`. The other two set01 runs reached the Display settings page.

The evidence directories contain the manifest, probe, results, journal/observation/model slices, before/result
screenshots, screen tree and logcat. Full device artifacts are not committed; the slices and manifest are.

## Code under test

- `GateScreenPort.swipe` submits `ActionParams.Swipe` through the existing gate; one-path `gesture` uses it, a two-path
  gesture is explicitly `multi_touch_unsupported`.
- `GateScreenPort.scroll` picks the largest visible vertical scrollable (half-width guard against a horizontal strip),
  falls back to a vertical swipe, and maps a `scroll_failed` on that valid target to `Ok(changed=false)` so
  `ScreenSession` emits `atEnd=true`.
- `phone_launch_app` calls the session's launcher (`EngineSession.openAppDuringRun`) through a new `MikaRun.Options`
  seam; an already-front app is a no-op. `phone_list_apps` reads the session's installed app list.
- `phone_open_link` remains gated by the existing `deepLinks` flag (false on the Mika path, so it is not advertised).
  Unsupported system/share/wheel/command tools are filtered out by `ScreenPort` capability flags rather than
  advertised and then refused.
