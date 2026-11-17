# AUDIT-A report

## Done
- A1: new Android library `:m0c-lib` holds the product code/resources/manifest; `:m0c` is a shell app with
  debug-only CommandReceiver/UiGalleryActivity (`m0c/build.gradle.kts`, `m0c-lib/build.gradle.kts`,
  `settings.gradle.kts`). appui depends on `:m0c-lib`.
- A1: appui manifest `allowBackup=false`; appui strings `service_description` override the library
  service description in zh/en.
- A3: `Readiness.engine(ctx)` now uses `ctx.packageName + "/dev.pocketagent.m0c.M0cService"`
  (`appui/.../Setup.kt`).
- EngineSession.command: same-process direct `M0cService.instance.handleDebugCommand`; falls back to
  the debug command receiver only when no local service instance (test shells).
- A2/A4: `:agent` has zh/en resource strings for unsupported package, busy, four planner failure
  classes, engine unreachable, rejected. EngineSession uses them; planner errors classified
  (auth/network/unconfigured/parse).
- A5/debug: `:m0c` debug CommandReceiver no longer requires the signature permission, so adb-driven
  E2E can use the test shell; release has no CommandReceiver.
- Build: `:m0c-core:test :agent:testDebugUnitTest :appui:assembleDebug :appui:assembleRelease
  :m0c:assembleDebug` BUILD SUCCESSFUL. core 99/99, agent 9/9.

## Gaps / not verified
- `run_e2e.py` 19/19 and `r5_android.py` 8/8 were not rerun after the module move.
- `m1_e2e.sh` was retargeted to appui and private evidence, but the appui-only run still fails:
  after capsule allow, PIN 1234 is typed into the target (sent body "1234") and no flow-end is
  produced; auth/UI timing on merged app is unresolved.
- A2 tests for unsupported-package and four planner failure resources are not added yet; EngineSession
  uses resources but no red/green tests exist.
- The appui E2E "allow and deny" paths, 2 consecutive + animations-on runs are not green.
- No device evidence for merged app; emulator 5554 was not leased (no emu lease used).

No push.
