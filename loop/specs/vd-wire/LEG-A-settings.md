# Leg A — "打开设置看看连的是哪个 Wi-Fi"

## What was proved

The task's app is opened **on the virtual display**, by the session, through the lease's shell:

```
11-19 08:30:01.461 EngineSession: target-launch-decision service=true display=2 anyVd=true pkg=com.android.settings
11-19 08:30:01.926 M0C: launch display=2 refused=false output=Starting: Intent { flg=0x8000 cmp=com.android.settings/.Settings } -- exit=0
```

and the platform agrees it is there:

```
dumpsys window windows | grep -A4 'Window #.*com.android.settings/com.android.settings.Settings'
    mDisplayId=2 rootTaskId=164
```

`mDisplayId=2` is the helper's display; the owner's screen is 0 — so the app never appeared on the owner's
screen, which is the property this leg exists to check.

A second run reproduced it with a stable process (`procs: 1`):

```
11-19 08:31:31.372 EngineSession: target-launch-decision service=true display=2 anyVd=true pkg=com.android.settings
11-19 08:31:31.682 M0C: launch display=2 refused=false ... exit=0
```

## What did not complete, and why

The loop's steps and its answer did not reach the task row on this device. The process died mid-run:

```
FATAL EXCEPTION: main
Process: dev.pocketagent.appui.proto, PID: 7212
android.app.RemoteServiceException$ForegroundServiceDidNotStartInTimeException:
    Context.startForegroundService() did not then call Service.startForeground()
```

`AgentRunService.onStartCommand` does call `startForeground` immediately, so the exception is the framework's
5-second deadline expiring because the process was being torn down — the same process also shows an
accessibility re-bind at 08:30:04 (`svc-connected ... pid=7212`) and lowmemorykiller activity at 08:30:49 on a
host at load 14–16 with ~430 MB free on the emulator.

So this leg proves the **launch half** (one launch, correct display, nothing on the owner's screen) and does not
prove the **loop half** on this device. The loop half is proved off-device by `DisplayAgentLoopTest` and
`StepRunTest` (three verified actions become three steps), and by the fact that the same `DisplayRun` object is
what both paths use.

## Harness notes

- `--ez fixedPlanner true` needs its value: `--ez fixedPlanner` alone makes `am start` fail with
  `Invalid boolean value: --es`.
- `--es replayPlanner tap:Network` must not contain spaces; the label match is a substring, so a label with
  spaces is matched by its first word.
- Registering the display and arming the transport must happen **after** the accessibility service is bound;
  force-stopping the app to do either kills the process the run needs.
