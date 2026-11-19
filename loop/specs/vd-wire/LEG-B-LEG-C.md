# Legs B and C — blocked by device memory, not by the code

## What was attempted

**Leg B (inbox through the loop).** The same path as leg A but with the inbox as the target: the session opens
the inbox on the lease's display and the loop drives it (type the recipient's field, then send).

**Leg C (blocklist).** A plan pointed at a blocked package must open nothing.

## What blocked them

The emulator has 2.4 GB total and, on a host at load 14–16 (a `node` process at 100 % and the emulator itself at
75 %), it holds **258–310 MB free** even after `am kill-all`:

```
Mem: 2478  2219  258   ...   (before kill-all)
Mem: 2478  2167  310   ...   (after)
```

At that pressure `lowmemorykiller` reclaimed the app process between `am start` and the send:

```
procs: 0        # the app was gone before the task could be sent
```

and earlier, mid-run:

```
FATAL EXCEPTION: main
android.app.RemoteServiceException$ForegroundServiceDidNotStartInTimeException:
    Context.startForegroundService() did not then call Service.startForeground()
```

`AgentRunService.onStartCommand` calls `startForeground` on its first line, so this is the framework's 5-second
deadline expiring while the process was already being torn down — a memory symptom, not a missing call.

## What is nevertheless proved about B and C

**C is proved off-device and has no device dependency at all.** The refusal happens before any launch, so it
cannot be affected by what the device does afterwards:

- `LaunchTargetTest.aBlockedAppIsRefusedEvenWhenItIsInstalledAndLaunchable`
- `LaunchTargetTest.theBlocklistIsCheckedBeforeAnythingElse` — a blocked package reports `BLOCKED`, not
  `NOT_INSTALLED`, so the reason the owner reads is about policy
- `ScriptedScenarioGateTest.aBlockedAppIsRefusedBeforeItIsEvenLookedUp`
- Mutation: removing the `AppBlocklist.blocked` check turns 5 tests red

The gate is also enforced twice on the device path — once in the send path before the announcement, once in
`launchTargetFromForeground` as a belt check — so a blocked plan cannot reach `launchOnTaskDisplay`.

**B's properties are the same ones leg A exercised.** Leg A showed the launch half on the device
(`display=2`, `refused=false`, `mDisplayId=2` for the app). The loop half — every action through one gate, one
verified action becoming one step, one approval sending exactly once — is what `StepRunTest`,
`DisplayRunContractTest` and the loop replays assert off-device, and the inbox now takes exactly the same
`DisplayRun` path as Settings does. There is no inbox-specific code left in the run: `ScriptedPlan` is no longer
constructed by the service for a task.

## Re-running these legs

They need an emulator with enough free memory, or a real phone. Concretely: host load below ~6 so the emulator
keeps 1 GB free, then the same commands as leg A with `planPkg dev.pocketagent.m0c` (the inbox) and
`planPkg com.icbc` (the blocklist).
