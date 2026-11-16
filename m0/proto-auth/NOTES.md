# M0-C approval round-trip prototype (T5-P)

Emulator-only spike in `m0/proto-auth/` (standalone Android build, AGP 9.2.1 / built-in Kotlin,
compileSdk 37, minSdk 34). No physical phone was connected or used. No model calls.

Environment: AVD `xiaopiao-phone-4`, API 34 (`sdk_gphone64_arm64`, arm64-v8a), headless on
`emulator-5554`. App id `dev.pocketagent.protoauth`; accessibility service
`dev.pocketagent.protoauth/.ProtoAuthService`; approval surface
`dev.pocketagent.protoauth/.ApprovalActivity` (`taskAffinity="dev.pocketagent.protoauth.approval"`,
`excludeFromRecents=true`, started with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`).

Raw logcat evidence is in `evidence/`:

| file | contents |
|---|---|
| `q1-service.log` | Q1 start from the accessibility service, capsule overlay present |
| `q1-service-no-overlay.log` | Q1 start from the accessibility service after removing the capsule |
| `q1-overlay.log` | Q1 start from a tap on the TYPE_ACCESSIBILITY_OVERLAY capsule |
| `q2-q3-success.log` | PIN automation, onAuthenticationSucceeded, finish → target observation |
| `q2-cancel.log` | BACK cancels BiometricPrompt → onAuthenticationError |
| `q4-no-lock.log` | no secure lock screen: canAuthenticate + prompt result |

Build / install commands (from repo root):

```sh
./gradlew -p m0/proto-auth assembleDebug
adb -s emulator-5554 install -r m0/proto-auth/build/outputs/apk/debug/m0-proto-auth-debug.apk
adb -s emulator-5554 shell settings put secure enabled_accessibility_services \
    dev.pocketagent.protoauth/.ProtoAuthService
adb -s emulator-5554 shell settings put secure accessibility_enabled 1
adb -s emulator-5554 shell am start -a android.settings.SETTINGS
```

The service registered a shell-friendly dynamic receiver:

```sh
adb -s emulator-5554 shell am broadcast -a dev.pocketagent.protoauth.CMD \
  --es cmd start --es mode service --es stage q1 -p dev.pocketagent.protoauth
adb -s emulator-5554 shell am broadcast -a dev.pocketagent.protoauth.CMD \
  --es cmd start --es mode service --es stage auth -p dev.pocketagent.protoauth
adb -s emulator-5554 shell am broadcast -a dev.pocketagent.protoauth.CMD \
  --es cmd status -p dev.pocketagent.protoauth
```

Capsule: `TYPE_ACCESSIBILITY_OVERLAY` `Button("Approve")` at `(40,240)-(380,410)`, added from
`onServiceConnected()`. A tap was simulated with `adb shell input tap 210 325`.

## Q1 — Can an AccessibilityService start ApprovalActivity over another app?

**Yes on this API-34 emulator; the background-activity-launch rules did not block either path.**
Settings (`com.android.settings`) was top-resumed in every attempt.

### Q1a — start from the accessibility service (capsule present)

`q1-service.log`:

```text
I/PROTOAUTH: start-request mode=service stage=q1 target=com.android.settings
I/ActivityTaskManager: START u0 {flg=0x10800000 cmp=dev.pocketagent.protoauth/.ApprovalActivity (has extras)} \
  with LAUNCH_MULTIPLE from uid 10192 (BAL_ALLOW_VISIBLE_WINDOW) result code=0
I/PROTOAUTH: start-ok mode=service stage=q1 intentFlags=NEW_TASK|EXCLUDE_FROM_RECENTS
I/PROTOAUTH: activity-create mode=service stage=q1 target=com.android.settings taskId=138 isTaskRoot=true
I/PROTOAUTH: activity-resume mode=service stage=q1 taskId=138
```

`BAL_ALLOW_VISIBLE_WINDOW` is attributed to the visible accessibility-overlay window. To separate
that from the accessibility-service exemption, the capsule was removed (`remove-overlay`) and the
same service-context start was repeated:

```text
I/PROTOAUTH: overlay-remove-ok
I/PROTOAUTH: start-request mode=service stage=q1 target=com.android.settings
I/ActivityTaskManager: START u0 {flg=0x10800000 cmp=dev.pocketagent.protoauth/.ApprovalActivity (has extras)} \
  with LAUNCH_MULTIPLE from uid 10192 (BAL_ALLOW_PERMISSION) result code=0
I/PROTOAUTH: activity-create mode=service stage=q1 target=com.android.settings taskId=143 isTaskRoot=true
I/PROTOAUTH: activity-finish-q1 taskId=143
```

So the enabled accessibility service itself is enough (`BAL_ALLOW_PERMISSION`); the capsule only
upgrades the reason to `BAL_ALLOW_VISIBLE_WINDOW`. No `Background activity launch blocked` line
appeared in any run.

### Q1b — start from a tap on the capsule

`q1-overlay.log`:

```text
I/PROTOAUTH: overlay-tap package=dev.pocketagent.protoauth foreground=com.android.settings
I/ActivityTaskManager: START u0 {flg=0x10800000 cmp=dev.pocketagent.protoauth/.ApprovalActivity (has extras)} \
  with LAUNCH_MULTIPLE from uid 10192 (BAL_ALLOW_VISIBLE_WINDOW) result code=0
I/PROTOAUTH: start-ok mode=overlay stage=q1 intentFlags=NEW_TASK|EXCLUDE_FROM_RECENTS
I/PROTOAUTH: activity-create mode=overlay stage=q1 target=com.android.settings taskId=139 isTaskRoot=true
I/PROTOAUTH: activity-resume mode=overlay stage=q1 taskId=139
```

`flg=0x10800000` = `FLAG_ACTIVITY_NEW_TASK` (0x10000000) | `FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`
(0x00800000). The activity became the top-resumed window and a separate task (`isTaskRoot=true`,
distinct task ids 138/139/143); after its `finish()` Settings was top-resumed again.
Caveat: this is AOSP API 34 behaviour; OEM background-start policy may differ.

## Q2 — BiometricPrompt + PIN automation

PIN set with `adb shell locksettings set-pin 1234` (`locksettings verify --old 1234` says
“Lock credential verified successfully”). `ApprovalActivity` then builds a platform
`BiometricPrompt` with `setAllowedAuthenticators(BIOMETRIC_STRONG | DEVICE_CREDENTIAL)`.

The system showed its credential UI as a `com.android.systemui` `TYPE_SYSTEM` window
(`mCurrentFocus=Window{... BiometricPrompt}`). Automation worked exactly as asked:

```text
adb -s emulator-5554 shell input text 1234
adb -s emulator-5554 shell input keyevent 66
```

`q2-q3-success.log`:

```text
I/PROTOAUTH: q4-canAuthenticate authenticators=BIOMETRIC_STRONG|DEVICE_CREDENTIAL \
  result=0(BIOMETRIC_SUCCESS) isDeviceSecure=true isKeyguardSecure=true
I/PROTOAUTH: q2-authenticate-called stage=auth canAuthenticate=0
I/PROTOAUTH: q2-auth-success authenticationType=1 atNanos=403663949775
```

So **yes**, `adb shell input text 1234` + `input keyevent 66` reaches the system PIN screen and
`onAuthenticationSucceeded` fires (`authenticationType=1`, device credential). No tap coordinates
or keypad keyevents were needed.

Cancel: with the prompt up, one BACK first closed the PIN IME
(`GoogleInputMethodService ... Received KEYCODE_BACK`); a second BACK canceled the prompt.
`q2-cancel.log`:

```text
D/AuthController: onDialogDismissed: 3
I/PROTOAUTH: q2-auth-error code=10(ERROR_USER_CANCELED) msg=Authentication canceled
```

So **yes**, cancel produces `onAuthenticationError` (here `ERROR_USER_CANCELED`, code 10); the
activity then finished and Settings was top-resumed again. A single BACK is unreliable while the
IME is up; the engine should account for that if it ever synthesizes a cancel.

## Q3 — After success + finish(), what is foreground next?

**The target app (Settings) is revealed directly, without relaunch and without an “open app”
confirmation.** Measured from just before `finish()` to the first `rootInActiveWindow` poll whose
package equals the target, polling every 20 ms:

```text
I/PROTOAUTH: q2-auth-success authenticationType=1 atNanos=403663949775
I/PROTOAUTH: q3-finish-called target=com.android.settings finishAtNanos=403690064525
I/PROTOAUTH: q3-watch-start target=com.android.settings finishAtNanos=403690064525
I/PROTOAUTH: q3-poll pkg=dev.pocketagent.protoauth elapsedMs=29
I/PROTOAUTH: q3-poll pkg=com.android.settings elapsedMs=267
I/PROTOAUTH: q3-foreground target=com.android.settings observed=com.android.settings afterFinishMs=267
I/PROTOAUTH: win reason=q3-foreground ... type=1(TYPE_APPLICATION) pkg=com.android.settings active=true focused=true
```

Adjacent runs measured 235 ms and 252 ms (same method); this run is **267 ms** (±20 ms poll
granularity). Independent `adb` checks before/after show the exact same target task and process:

```text
BEFORE: topResumedActivity=... com.android.settings/.homepage.SettingsHomepageActivity t132
        pidof com.android.settings -> 989
AFTER:  topResumedActivity=... com.android.settings/.homepage.SettingsHomepageActivity t132
        pidof com.android.settings -> 989
```

No new `am start`, no new Settings task, no process restart, and no chooser/confirmation dialog in
logcat. Finishing the NEW_TASK approval activity simply reveals the task underneath.

## Q4 — No secure lock screen

`adb shell locksettings clear --old 1234` → `Lock credential cleared`. Launching the auth stage:

```text
I/PROTOAUTH: q4-canAuthenticate authenticators=BIOMETRIC_STRONG|DEVICE_CREDENTIAL \
  result=11(BIOMETRIC_ERROR_NONE_ENROLLED) isDeviceSecure=false isKeyguardSecure=false
I/PROTOAUTH: q2-authenticate-called stage=q4 canAuthenticate=11
D/BiometricService: handleAuthenticate: ... CredentialAvailable: false ...
I/PROTOAUTH: q2-auth-error code=11(ERROR_NO_BIOMETRICS) msg=You haven’t set up Face Unlock
```

**`canAuthenticate(BIOMETRIC_STRONG | DEVICE_CREDENTIAL)` returns `11`
(`BIOMETRIC_ERROR_NONE_ENROLLED`)**. Calling `authenticate()` immediately errors with code 11
(`ERROR_NO_BIOMETRICS`); there is no allow path. The activity cleaned up and Settings was
top-resumed again.

## Q5 — Is our own UI visible in `getWindows()`?

**Yes, but the engine must filter by package (and by system-UI type), not rely on “top window is
the target”.**

With ApprovalActivity visible over Settings (`q1-service.log` / `q1-overlay.log`):

```text
win-snapshot ... count=3 foreground=dev.pocketagent.protoauth
win id=61 type=4(TYPE_ACCESSIBILITY_OVERLAY) pkg=dev.pocketagent.protoauth cls=android.widget.Button \
  active=false focused=false layer=2 bounds=Rect(40, 240 - 380, 410)
win id=54 type=3(TYPE_SYSTEM) pkg=com.android.systemui cls=android.widget.FrameLayout \
  active=false focused=false layer=1 bounds=Rect(0, 0 - 1080, 132)
win id=67 type=1(TYPE_APPLICATION) pkg=dev.pocketagent.protoauth cls=android.widget.FrameLayout \
  active=true focused=true layer=0 bounds=Rect(47, 53 - 1127, 2400)
```

So in `AccessibilityService.getWindows()`:

| our UI | AccessibilityWindowInfo type | package |
|---|---|---|
| capsule Button | `4` = `TYPE_ACCESSIBILITY_OVERLAY` | `dev.pocketagent.protoauth` |
| ApprovalActivity | `1` = `TYPE_APPLICATION` | `dev.pocketagent.protoauth` |
| BiometricPrompt / status bar | `3` = `TYPE_SYSTEM` | `com.android.systemui` |

While the BiometricPrompt is up, `rootInActiveWindow` is **`com.android.systemui`**, and
`windows-changed` summaries at that moment list only the overlay + the system prompt:

```text
win-snapshot ... count=2 foreground=com.android.systemui
win id=61 type=4(TYPE_ACCESSIBILITY_OVERLAY) pkg=dev.pocketagent.protoauth ...
win id=72 type=3(TYPE_SYSTEM) pkg=com.android.systemui ... active=true focused=true
```

The ApprovalActivity window may still appear in `getWindows()` in that interval but inactive and
with a null root (logged as `pkg=?`); after the prompt closes it is active again with
`pkg=dev.pocketagent.protoauth`. After `finish()`, the approval window disappears and the list is
overlay + Settings `TYPE_APPLICATION`.

Practical rule for the engine: ignore windows whose package is `dev.pocketagent.protoauth`
(own overlay and own activity), ignore `TYPE_SYSTEM`/`com.android.systemui` while an auth prompt
or system UI is up, and use the remaining `TYPE_APPLICATION` window as the app foreground.

Note on constants: `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` is **2032**
(that is what `overlay-add-ok type=2032` logs), while `AccessibilityWindowInfo` reports the same
window as type **4**. The two numbering spaces differ; don’t compare them directly.

## Cleanup

After the measurements:

```sh
adb -s emulator-5554 shell locksettings verify --old 1234   # -> "Old password provided but user has no password"
adb -s emulator-5554 shell settings delete secure enabled_accessibility_services
adb -s emulator-5554 shell settings put secure accessibility_enabled 0
adb -s emulator-5554 uninstall dev.pocketagent.protoauth
adb -s emulator-5554 emu kill
```

PIN cleared, accessibility service disabled, app uninstalled, emulator killed. The physical phone
`10AF3N0RRS003MT` was never connected or addressed; every `adb` command used `-s emulator-5554`.

## Caveats

- These are AOSP API-34 emulator results. OEM background-activity-launch and biometric UX may
  differ; the BAL reasons above are the useful signal, not just the yes/no.
- `input text` into the system PIN screen worked on this AVD. A production engine should verify
  focus/IME state before typing, and should treat the first BACK as IME dismissal when the PIN
  keyboard is up.
- The 20 ms foreground poll is prototype instrumentation; the 235–267 ms figures include
  window-transition animation and are not a performance benchmark.
