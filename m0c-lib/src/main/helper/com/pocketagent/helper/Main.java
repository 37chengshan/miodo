/*
 * Virtual-display helper for 喵办 / Miodo.
 *
 * Ported from PhoneGo's android-helper (MIT, commit c46fc0b):
 *   Project:  HKUDS/PhoneGo — https://github.com/HKUDS/PhoneGo
 *   Copyright (c) 2024 xuyifan-0731
 *   Copyright (c) 2025 yangqin-jiang
 * See third_party/phonego/LICENSE and NOTICE.
 *
 * Why this cannot live in the app: only a process running as `shell` (uid 2000) may create a
 * virtual display that can host other apps' tasks. The app pushes this dex to its own private
 * directory and starts it through `app_process` over its own adb shell connection.
 *
 * Changes from upstream:
 *  - package renamed to com.pocketagent.helper
 *  - the `--launch=` self-test path and the in-process launch are gone: the app launches with
 *    `am start --display N` and verifies the window itself, which is also what the spike proved
 *    works. Starting from here hit "package android does not belong to uid 2000" on API 34.
 *  - the frame command is kept (a PNG for step screenshots) and a `stream <port>` command is new:
 *    MediaCodec H.264 encoded from the display surface, sent over a loopback socket, so the app
 *    can show a smooth live picture instead of 2 fps stills.
 *  - `fps <n>` changes the encoder's frame-rate ceiling without recreating the display.
 */
package com.pocketagent.helper;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Looper;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;

/**
 * Creates a hostable virtual display from a shell-uid process.
 *
 * The public DisplayManager API stamps the display with the *context's* package name and rejects a
 * mismatch with the calling uid, which is why a shell process cannot use it. Calling
 * DisplayManagerGlobal directly lets us pass our own context, so the wrapper below answers
 * "com.android.shell" (uid 2000's package) and the check passes.
 */
public final class Main {

    /**
     * True once stdout no longer accepts a byte, i.e. the app that owns this display is gone.
     *
     * A helper is a `app_process` child of an adb shell owned by the app's connection: when the app
     * dies the connection drops, our next write fails, and there is nobody left who could release the
     * display. This flag is what turns "the write failed" into "release and exit" without waiting for a
     * `stop` that will never come.
     */
    private static volatile boolean outputBroken = false;

    private static volatile VirtualDisplay ownedDisplay = null;
    private static volatile DisplayAwake displayAwake = null;
    private static volatile java.util.concurrent.ScheduledExecutorService awakeExecutor = null;

    /**
     * Writes one protocol line, and gives the display back if the write fails.
     *
     * Returns false when the line could not be written. Callers that only print can ignore the result;
     * the loop stops as soon as [outputBroken] is set.
     */
    private static boolean emit(String line) {
        if (outputBroken) return false;
        try {
            System.out.println(line);
            System.out.flush();
            if (System.out.checkError()) throw new java.io.IOException("stdout checkError");
            return true;
        } catch (Throwable t) {
            outputBroken = true;
            return false;
        }
    }

    /**
     * Writes [png] to [targetPath] atomically via a sibling `.tmp` file so readers never observe a half-written PNG.
     * Falls back to direct write if rename fails on a restrictive filesystem, and always emits an explicit
     * `ERROR frame-write ...` line on failure so the app does not spin until `file_never_appeared`.
     */
    private static boolean writeAtomically(String targetPath, byte[] png) {
        java.io.File target = new java.io.File(targetPath);
        java.io.File tmp = new java.io.File(targetPath + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(png);
                out.getFD().sync();
            }
            if (tmp.renameTo(target)) {
                return true;
            }
            // Some tmpfs/FUSE mounts refuse rename over an existing path; retry after delete or fall back.
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (tmp.renameTo(target)) {
                return true;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(png);
                out.getFD().sync();
            }
            return true;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            emit("ERROR frame-write " + t.getClass().getSimpleName() + ":" + t.getMessage());
            return false;
        }
    }

    /** Gives the display back exactly once, whichever path ends this process. */
    private static synchronized void releaseOwnedDisplay() {
        DisplayAwake awake = displayAwake;
        displayAwake = null;
        if (awake != null) {
            try {
                awake.stopAll("released");
            } catch (Throwable ignored) {
            }
        }
        java.util.concurrent.ScheduledExecutorService exec = awakeExecutor;
        awakeExecutor = null;
        if (exec != null) {
            try {
                exec.shutdownNow();
            } catch (Throwable ignored) {
            }
        }
        VirtualDisplay display = ownedDisplay;
        ownedDisplay = null;
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
                // Already gone (the app died and that alone may have torn it down).
            }
        }
    }

    /**
     * Stops the process because its owner is gone.
     *
     * Called when a write fails or the heartbeat fails: there is no app left to send `stop`, and a
     * display whose helper keeps running would stay in the task's slot forever.
     */
    private static void abandonBecauseOwnerGone(String why) {
        outputBroken = true;
        releaseOwnedDisplay();
        try {
            Runtime.getRuntime().halt(3);
        } catch (Throwable ignored) {
            System.exit(3);
        }
    }

    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Method systemMain = activityThread.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return (Context) getSystemContext.invoke(thread);
    }

    /**
     * Find createVirtualDisplay by shape, not by exact signature.
     *
     * The last parameter is a Handler on Android 13 and earlier, an Executor from Android 14 on --
     * looking the method up by exact signature is how this helper used to fail with
     * NoSuchMethodException on API 33. Both forms accept null for that parameter, so only the
     * position matters.
     */
    private static Method findCreateVirtualDisplay(Class<?> globalClass, Class<?> configClass)
            throws NoSuchMethodException {
        for (Method method : globalClass.getDeclaredMethods()) {
            if (!method.getName().equals("createVirtualDisplay")) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length < 5) continue;
            boolean configInThird = params[2] == configClass
                    || params[2].getName().equals(configClass.getName());
            if (!configInThird) continue;
            return method;
        }
        throw new NoSuchMethodException("no createVirtualDisplay taking " + configClass.getSimpleName());
    }

    private static String describeCreateCandidates(Class<?> globalClass) {
        StringBuilder out = new StringBuilder();
        for (Method method : globalClass.getDeclaredMethods()) {
            if (!method.getName().equals("createVirtualDisplay")) continue;
            out.append("\n    ").append(method);
        }
        return out.length() == 0 ? "(none)" : out.toString();
    }

    /**
     * WindowConfiguration.WINDOWING_MODE_FULLSCREEN on one display (Mika `ShellService.kt:1703`, Apache-2.0).
     *
     * Only this display is touched; a failure is a log line, never a reason not to run — the app still works, it may
     * just be laid out as a freeform window with scaled accessibility coordinates.
     */
    private static void setFullscreenWindowingMode(int displayId) {
        applyToWindowManager("setWindowingMode", displayId, 1, null);
    }

    /**
     * Calls one method on the window manager through ServiceManager.
     *
     * Android 17's `WindowManagerGlobal.getWindowManagerService()` throws "ApplicationSharedMemory not
     * initialized" in an app_process helper (VIVO-FINDINGS-1123PM), which is why the old fullscreen and IME calls
     * silently did nothing there. `ServiceManager.getService("window")` + `IWindowManager.Stub.asInterface` is the
     * route the helper already uses for the IME policy, and it needs no initialisation.
     */
    private static void applyToWindowManager(String method, int arg1, int arg2, String fallbackCommand) {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            android.os.IBinder binder = (android.os.IBinder) serviceManager
                    .getMethod("getService", String.class).invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            wm.getClass().getMethod(method, int.class, int.class).invoke(wm, arg1, arg2);
        } catch (Throwable t) {
            emit("NOTE wm-" + method + " failed: " + t.getClass().getSimpleName());
            if (fallbackCommand != null) {
                try {
                    Process p = new ProcessBuilder("sh", "-c",
                            fallbackCommand + " " + arg1 + " " + arg2).redirectErrorStream(true).start();
                    p.waitFor();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * An editor focused on this display (the agent typing into a field) would otherwise bring the soft keyboard up
     * on the phone's own screen: a display without system decorations falls back to the default display for its
     * IME. LOCAL is tried first (keyboard on the agent's display, the owner's screen untouched) and HIDE is the
     * fallback for builds that ignore it.
     *
     * Silent on failure by design — the app reads this process's first line as its reply, and a missing API only
     * means the old behaviour (a keyboard that shows), never a failed display.
     */
    private static void hideImeOn(int displayId) {
        // Mika (ShellService.kt:1721, measured on Android 14): LOCAL keeps the keyboard on the agent's display and
        // leaves the owner's screen alone, so it is tried first. HIDE is the old fallback for builds that ignore it.
        // On vivo LOCAL threw and the product swallowed the exception, so the keyboard popped on the main screen
        // (VIVO-FINDINGS-1123PM); the second attempt is what makes that failure visible and survivable.
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            android.os.IBinder binder = (android.os.IBinder) serviceManager
                    .getMethod("getService", String.class).invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            Method set = wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class);
            try {
                set.invoke(wm, displayId, 0 /* DISPLAY_IME_POLICY_LOCAL */);
            } catch (Throwable localRefused) {
                emit("NOTE ime-local failed: " + localRefused.getClass().getSimpleName() + ", using hide");
                set.invoke(wm, displayId, 2 /* DISPLAY_IME_POLICY_HIDE */);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Reads `DisplayInfo.displayGroupId` (hidden field) via `DisplayManagerGlobal.getDisplayInfo(displayId)`.
     * Returns null when unavailable; `DisplayAwake.needed` then falls back to the `OWN_DISPLAY_GROUP` flag bit.
     */
    private static Integer readDisplayGroupId(Object displayManagerGlobal, int displayId) {
        try {
            Object info = displayManagerGlobal.getClass()
                    .getMethod("getDisplayInfo", int.class)
                    .invoke(displayManagerGlobal, displayId);
            if (info == null) return null;
            java.lang.reflect.Field field = info.getClass().getDeclaredField("displayGroupId");
            field.setAccessible(true);
            return field.getInt(info);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Starts Mika-ported keep-awake (`DisplayAwake`, Apache-2.0) when the virtual display owns its display group.
     * Logs one line at start and one line at stop under tag `MiodoAwake`.
     */
    private static void startDisplayAwakeIfNeeded(Object displayManagerGlobal, int displayId, int usedFlags) {
        int ownGroupFlag = DisplayFlags.ownDisplayGroupFlag(DisplayFlags.platform());
        Integer groupId = readDisplayGroupId(displayManagerGlobal, displayId);
        if (!DisplayAwake.needed(usedFlags, ownGroupFlag, groupId)) {
            return;
        }
        final Object power;
        final Method userActivity;
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            android.os.IBinder binder = (android.os.IBinder) serviceManager
                    .getMethod("getService", String.class).invoke(null, "power");
            power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            userActivity = power != null ? DisplayAwake.userActivityMethod(power.getClass()) : null;
            if (power == null || userActivity == null) {
                android.util.Log.w(DisplayAwake.LOG_TAG,
                        "unavailable display=" + displayId + " reason=no_per_display_userActivity");
                emit("NOTE awake_failed display=" + displayId + " reason=no_per_display_userActivity");
                return;
            }
        } catch (Throwable t) {
            android.util.Log.w(DisplayAwake.LOG_TAG,
                    "unavailable display=" + displayId + " reason=" + t.getClass().getSimpleName());
            emit("NOTE awake_failed display=" + displayId + " reason=" + t.getClass().getSimpleName());
            return;
        }
        java.util.concurrent.ScheduledExecutorService exec =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "pa-display-awake");
                    t.setDaemon(true);
                    return t;
                });
        DisplayAwake awake = new DisplayAwake(
                id -> {
                    try {
                        userActivity.invoke(power, id, android.os.SystemClock.uptimeMillis(),
                                DisplayAwake.EVENT_TOUCH, 0);
                        return true;
                    } catch (Throwable t) {
                        android.util.Log.w(DisplayAwake.LOG_TAG,
                                "poke-failed display=" + id + " cause=" + t.getClass().getSimpleName());
                        return false;
                    }
                },
                (periodMs, task) -> {
                    java.util.concurrent.ScheduledFuture<?> f = exec.scheduleWithFixedDelay(
                            task, 0L, periodMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                    return () -> f.cancel(false);
                },
                DisplayAwake.DEFAULT_PERIOD_MS,
                msg -> android.util.Log.i(DisplayAwake.LOG_TAG, msg)
        );
        awakeExecutor = exec;
        displayAwake = awake;
        if (!awake.start(displayId)) {
            emit("NOTE awake_failed display=" + displayId + " reason=start_rejected");
            displayAwake = null;
            awakeExecutor = null;
            exec.shutdownNow();
        }
    }

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        try {
            run(args);
        } catch (Throwable t) {
            emit("ERROR " + t);
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(4);
        }
    }

    private static void run(String[] args) throws Exception {
        int width = args.length > 0 ? Integer.parseInt(args[0]) : 1280;
        int height = args.length > 1 ? Integer.parseInt(args[1]) : 2772;
        int dpi = args.length > 2 ? Integer.parseInt(args[2]) : 520;
        String name = args.length > 3 ? args[3] : "pa-helper";

        Context context = new ContextWrapper(systemContext()) {
            @Override
            public String getPackageName() {
                return "com.android.shell";
            }

            @Override
            public String getOpPackageName() {
                // the display service validates *this* one against the calling uid; leaving it as
                // the base context's "android" throws "packageName must match the calling uid"
                return "com.android.shell";
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }
        };

        // Still pictures for step screenshots, and the encoder's input surface for the live stream.
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        Surface surface = reader.getSurface();

        Class<?> builderClass =
                Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Constructor<?> ctor = builderClass.getDeclaredConstructor(
                String.class, int.class, int.class, int.class);
        ctor.setAccessible(true);
        Object builder = ctor.newInstance(name, width, height, dpi);

        Method setSurface = builderClass.getDeclaredMethod("setSurface", Surface.class);
        setSurface.setAccessible(true);
        setSurface.invoke(builder, surface);

        Method setFlags = builderClass.getDeclaredMethod("setFlags", int.class);
        setFlags.setAccessible(true);
        // VD-1124 §2: Mika's flag set (ShellService.kt:1846-1898, Apache-2.0), not the old PUBLIC-only one. The two
        // differences that matter on a device: OWN_DISPLAY_GROUP stops an empty display showing the phone's home
        // screen, and OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED stop the agent's screen taking the owner's focus.
        //
        // The trusted bits need ADD_TRUSTED_DISPLAY. Where the shell lacks them the platform refuses the whole create
        // with SecurityException: that refusal is *reported* (and the owner is asked), never retried untrusted —
        // an untrusted display mirrors the phone on vivo (VIVO-FINDINGS-1123PM).
        int sdk = android.os.Build.VERSION.SDK_INT;
        final DisplayFlags.Choice trustedChoice = DisplayFlags.build(sdk, true, DisplayFlags.platform());
        setFlags.invoke(builder, trustedChoice.flags);
        emit("NOTE display-flags " + trustedChoice);
        if (!trustedChoice.missing.isEmpty()) {
            emit("NOTE display-flags missing=" + trustedChoice.missing);
        }
        // canHostTasks is not a setter: DisplayManager derives it from the config. Without a
        // home-capable display, `am start --display N` creates a task that never becomes active,
        // windows stay focused=false/active=false, and an accessibility service gets a null root
        // for every window on it.
        try {
            Method setHomeSupported = builderClass.getDeclaredMethod("setHomeSupported", boolean.class);
            setHomeSupported.setAccessible(true);
            setHomeSupported.invoke(builder, true);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Method setIgnore = builderClass.getDeclaredMethod(
                    "setIgnoreActivitySizeRestrictions", boolean.class);
            setIgnore.setAccessible(true);
            setIgnore.invoke(builder, true);
        } catch (NoSuchMethodException ignored) {
        }
        // Without this an empty display shows a copy of the phone's screen: the ImageReader then
        // hands back the default display's pixels instead of black.
        try {
            Method setMirror = builderClass.getDeclaredMethod(
                    "setWindowManagerMirroringEnabled", boolean.class);
            setMirror.setAccessible(true);
            setMirror.invoke(builder, false);
        } catch (NoSuchMethodException ignored) {
        }

        Method setUniqueId = builderClass.getDeclaredMethod("setUniqueId", String.class);
        setUniqueId.setAccessible(true);
        setUniqueId.invoke(builder, "virtual:com.android.shell/" + name);

        Method build = builderClass.getDeclaredMethod("build");
        build.setAccessible(true);
        Object config = build.invoke(builder);

        Class<?> globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Method getInstance = globalClass.getDeclaredMethod("getInstance");
        getInstance.setAccessible(true);
        Object global = getInstance.invoke(null);

        VirtualDisplay display;
        int usedFlags = trustedChoice.flags;
        try {
            Method create = findCreateVirtualDisplay(globalClass, config.getClass());
            create.setAccessible(true);
            // The tail differs by version: Handler on 13 and earlier, Executor on 14+, plus an
            // extra Context on some builds. Everything after the config is optional.
            Object[] callArgs = new Object[create.getParameterCount()];
            Class<?>[] paramTypes = create.getParameterTypes();
            for (int i = 0; i < paramTypes.length; i++) {
                if (paramTypes[i] == Context.class) callArgs[i] = context;
            }
            callArgs[0] = context;
            callArgs[2] = config;
            display = (VirtualDisplay) create.invoke(global, callArgs);
            usedFlags = trustedChoice.flags;
        } catch (NoSuchMethodException | IllegalStateException e) {
            emit("ERROR no usable createVirtualDisplay: " + e);
            emit("ERROR candidates: " + describeCreateCandidates(globalClass));
            System.exit(4);
            return;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            // VD-1124 §2, per the vivo finding (VIVO-FINDINGS-1123PM): an untrusted display is worse than no
            // display — it mirrored the phone, its frames were black, and a cold Taobao launch escaped to the
            // main screen. So a refusal of the trusted flags is REPORTED, never silently downgraded: the app turns
            // this into CREATE_FAILED and asks the owner, which is a state they can act on.
            if (DisplayFlags.isTrustRefusal(cause)) {
                emit("ERROR trusted-display-refused " + cause.getClass().getSimpleName()
                        + " (shell lacks ADD_TRUSTED_DISPLAY); not falling back to an untrusted display");
            } else {
                emit("ERROR createVirtualDisplay failed: " + cause);
            }
            System.exit(5);
            return;
        }
        if (display == null) {
            emit("ERROR createVirtualDisplay returned null");
            System.exit(5);
        }
        ownedDisplay = display;
        // The retry path assigns `display` twice, so the lambdas below (heartbeat, frame listener) need a final
        // handle to the display that actually exists.
        final VirtualDisplay live = display;
        int displayId = live.getDisplay().getDisplayId();
        // VD-1124 §2 (Mika ShellService.kt:1703-1723): a new display defaults to freeform on some builds, which
        // shrinks apps into windows and scales accessibility coordinates. Fullscreen is set before anything is
        // launched, and the IME is kept on this display instead of popping up on the owner's screen.
        setFullscreenWindowingMode(displayId);
        hideImeOn(displayId);
        startDisplayAwakeIfNeeded(global, displayId, usedFlags);
        emit("OK display=" + live.getDisplay().getDisplayId()
                + " size=" + width + "x" + height + " flags=" + usedFlags);
        if (outputBroken) abandonBecauseOwnerGone("ok-line");

        // The display's only consumer is this ImageReader: screencap cannot resolve a display
        // created by another process, so frames are grabbed here and written as PNG on demand.
        // The main thread blocks on stdin below, so the listener needs its own looper.
        android.os.HandlerThread frameThread = new android.os.HandlerThread("pa-frames");
        frameThread.setDaemon(true);
        frameThread.start();
        final android.os.Handler frameHandler = new android.os.Handler(frameThread.getLooper());
        final Bitmap[] latest = new Bitmap[1];
        // When the newest image arrived and how many images this helper has accepted. `frameb64` sends both so
        // the app can tell a static page (old frame, sequence unchanged) from a stalled capture pipeline (the same
        // picture keeps arriving, or no new picture has been accepted since the last probe).
        final java.util.concurrent.atomic.AtomicLong latestAtMs = new java.util.concurrent.atomic.AtomicLong(0L);
        final java.util.concurrent.atomic.AtomicInteger latestSeq = new java.util.concurrent.atomic.AtomicInteger(0);
        // The last still written for this display. A capture whose file went missing (a cleanup, a race with the
        // app's own `rm`) can be answered from here instead of spending another five seconds compressing.
        final byte[][] lastStill = new byte[1][];
        final int[] lastStillDims = new int[2];
        // VD-1124 §2: "an empty display must never emit the phone's screen". The old set mirrored display 0 even
        // with setWindowManagerMirroringEnabled(false) (VIVO-FINDINGS-1123PM, "空屏镜像主屏"); OWN_DISPLAY_GROUP in
        // the trusted set is what actually stops it — the vivo probe's trusted rows show "无帧（不镜像）". So the
        // structural fix is the flag set above, and this reader simply never sees the phone's pixels.
        // One packed frame buffer for the life of the helper. The ImageReader's plane can carry padding at the end
        // of every row (rowStride > width * 4), which copyPixelsFromBuffer does not know about: on vivo that made
        // every frame arrive as diagonal stripes in the live window and the H.264 stream. Each frame is packed row
        // by row into this buffer first; it is sized for the largest display the app can ask for (the phone's own
        // resolution) and reused, so the fix costs no allocation per frame.
        final byte[] packedFrame =
                new byte[com.pocketagent.helper.FrameCopy.packedSize(width, height)];
        final java.util.concurrent.atomic.AtomicInteger lastRowStride =
                new java.util.concurrent.atomic.AtomicInteger(-1);
        final java.util.concurrent.atomic.AtomicBoolean reattachInProgress =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicInteger reattachBlackSkipped =
                new java.util.concurrent.atomic.AtomicInteger(0);
        android.os.HandlerThread stillThread = new android.os.HandlerThread("pa-stills");
        stillThread.setDaemon(true);
        stillThread.start();
        final android.os.Handler frameWrites = new android.os.Handler(stillThread.getLooper());
        // The display has one surface (the ImageReader). The live stream is fed from the same pictures:
        // every new image is also drawn onto the encoder's input surface, so stills and the stream never
        // fight over the display (2026-11-21, 5560: the encoder surface was never attached, offered=0).
        final Encoder encoder = new Encoder(width, height, display.getDisplay().getRefreshRate());
        final java.util.concurrent.atomic.AtomicBoolean stopping = new java.util.concurrent.atomic.AtomicBoolean();
        final Object surfaceLock = new Object();
        android.os.HandlerThread videoThread = new android.os.HandlerThread("pa-video");
        videoThread.setDaemon(true);
        videoThread.start();
        final android.os.Handler videoHandler = new android.os.Handler(videoThread.getLooper());
        final java.util.concurrent.atomic.AtomicBoolean videoQueued = new java.util.concurrent.atomic.AtomicBoolean();
        final Bitmap[] previousVideo = new Bitmap[1];
        final java.util.function.Consumer<Boolean> scheduleVideo = force -> {
            if (stopping.get() || !encoder.running || !videoQueued.compareAndSet(false, true)) return;
            if (!videoHandler.post(() -> {
                try {
                    if (!encoder.frameDue(force)) return;
                    Bitmap snapshot;
                    synchronized (latest) {
                        snapshot = latest[0] == null ? null : latest[0].copy(Bitmap.Config.ARGB_8888, false);
                    }
                    if (snapshot != null) {
                        encoder.draw(snapshot, force);
                        if (previousVideo[0] != null) previousVideo[0].recycle();
                        previousVideo[0] = snapshot;
                    }
                } finally {
                    videoQueued.set(false);
                }
            })) videoQueued.set(false);
        };
        reader.setOnImageAvailableListener(r -> {
            if (stopping.get()) return;
            Image image;
            try {
                image = r.acquireLatestImage();
            } catch (IllegalStateException closed) {
                return; // teardown closed the reader; there is no frame to take
            }
            if (image == null) return;
            try {
                Image.Plane plane = image.getPlanes()[0];
                int w = image.getWidth();
                int h = image.getHeight();
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                if (reattachInProgress.get()
                        && com.pocketagent.helper.FrameCopy.isAllBlack(
                                plane.getBuffer(), w, h, rowStride, pixelStride)) {
                    // MIUI / MediaTek SurfaceFlinger emits 1-2 blank all-black buffers right after
                    // VirtualDisplay.setSurface(null) -> setSurface(surface) before compositing the real
                    // window ~200-400 ms later. Drop them so we never overwrite a good frame or wake
                    // `frameb64 fresh` with a black transition frame.
                    if (reattachBlackSkipped.incrementAndGet() == 1) {
                        emit("NOTE frame-reattach-black-skipped");
                    }
                    return;
                }
                Bitmap bitmap = Bitmap.createBitmap(
                        w, h, Bitmap.Config.ARGB_8888);
                try {
                    if (com.pocketagent.helper.FrameCopy.isTight(w, rowStride, pixelStride)) {
                        bitmap.copyPixelsFromBuffer(plane.getBuffer());
                    } else {
                        // Padding (or a 3-byte plane): pack it, and say once which shape this device uses. The
                        // log line is the evidence for "was the stride fix what changed the picture".
                        int seen = lastRowStride.getAndSet(rowStride);
                        if (seen != rowStride) {
                            emit("NOTE frame-plane w=" + w + " h=" + h
                                    + " rowStride=" + rowStride + " pixelStride=" + pixelStride);
                        }
                        com.pocketagent.helper.FrameCopy.pack(
                                plane.getBuffer(), w, h, rowStride, pixelStride, packedFrame);
                        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packedFrame));
                    }
                } catch (IllegalStateException closed) {
                    // 5560: teardown closed the reader (and this image) between acquire and copy. The frame is
                    // gone; the helper must not be — this used to kill pa-frames at the end of every staged run.
                    bitmap.recycle();
                    return;
                }
                synchronized (latest) {
                    if (stopping.get()) {
                        bitmap.recycle();
                        return;
                    }
                    if (latest[0] != null) latest[0].recycle();
                    latest[0] = bitmap;
                    latestAtMs.set(android.os.SystemClock.uptimeMillis());
                    latestSeq.incrementAndGet();
                    latest.notifyAll();
                }
                scheduleVideo.accept(false);
            } finally {
                image.close();
            }
        }, frameHandler);


        // A line a second. A helper with nothing to do otherwise writes nothing, and a closed stdout is
        // only detectable on a write: without this, an app that died while the task sat idle left the
        // display and this process behind forever (nothing would ever send `stop`).
        Thread heartbeat = new Thread(() -> {
            while (!outputBroken) {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    return;
                }
                if (!emit("HB " + live.getDisplay().getDisplayId())) {
                    abandonBecauseOwnerGone("heartbeat");
                    return;
                }
            }
        }, "pa-heartbeat");
        heartbeat.setDaemon(true);
        heartbeat.start();

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while (true) {
            // EOF on stdin is not a shutdown order. adbd closes the child's stdin depending on how the
            // shell service was opened, and treating that as "stop" made the helper exit immediately
            // after printing nothing — which looked, from the app, exactly like a helper that never
            // started. The display is alive and its owner is still there; only an explicit `stop` or a
            // broken stdout ends this loop.
            if (outputBroken) abandonBecauseOwnerGone("before-read");
            line = in.readLine();
            if (line == null) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    break;
                }
                // The heartbeat owns "the app is gone" detection: this loop merely must not exit on EOF.
                continue;
            }
            line = line.trim();
            if (line.equals("stop")) {
                break;
            }
            if (line.equals("frameb64") || line.startsWith("frameb64 fresh ")) {
                final long minCapturedAt;
                final long staticFloorAt;
                final long requestId;
                try {
                    String[] frameArgs = line.equals("frameb64") ? new String[0] : line.substring(15).trim().split("\\s+");
                    minCapturedAt = frameArgs.length == 0 ? 0L : Long.parseLong(frameArgs[0]);
                    if (frameArgs.length >= 3) {
                        staticFloorAt = Long.parseLong(frameArgs[1]);
                        requestId = Long.parseLong(frameArgs[2]);
                    } else {
                        staticFloorAt = 0L;
                        requestId = frameArgs.length < 2 ? 0L : Long.parseLong(frameArgs[1]);
                    }
                } catch (NumberFormatException invalidCutoff) {
                    emit("ERROR bad_frame_cutoff");
                    continue;
                }
                frameWrites.post(() -> {
                    if (stopping.get()) return;
                    if (requestId > 0 && !emit("NOTE frame-reply=" + requestId)) return;
                    if (minCapturedAt > 0 && latestAtMs.get() < minCapturedAt) {
                        int previousSeq = latestSeq.get();
                        // A static surface can keep its last buffer indefinitely. Reattach the same sink once
                        // so the compositor supplies a new buffer without moving the task or changing its display.
                        // Hold `reattachInProgress` through the wait so MIUI/MediaTek's transient black reattach
                        // buffers are dropped until the real composited frame arrives.
                        reattachInProgress.set(true);
                        try {
                            try {
                                synchronized (surfaceLock) {
                                    if (stopping.get()) return;
                                    live.setSurface(null);
                                    // Back-to-back updates can coalesce without the compositor seeing the detach.
                                    android.os.SystemClock.sleep(120L);
                                    if (stopping.get()) return;
                                    live.setSurface(reader.getSurface());
                                }
                            } catch (RuntimeException refused) {
                                emit("NOFRAME");
                                return;
                            }
                            long deadline = android.os.SystemClock.uptimeMillis() + 1500L;
                            synchronized (latest) {
                                while (!stopping.get() && (latestSeq.get() <= previousSeq || latestAtMs.get() < minCapturedAt)) {
                                    long remaining = deadline - android.os.SystemClock.uptimeMillis();
                                    if (remaining <= 0) break;
                                    try {
                                        latest.wait(remaining);
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }
                            }
                        } finally {
                            reattachInProgress.set(false);
                        }
                        if (stopping.get()) return;
                        boolean freshArrived = latestSeq.get() > previousSeq && latestAtMs.get() >= minCapturedAt;
                        boolean staticPostMutationValid = staticFloorAt > 0L
                                && latestSeq.get() > 0
                                && latestAtMs.get() >= staticFloorAt;
                        if (!freshArrived && !staticPostMutationValid) {
                            emit("NOFRAME");
                            return;
                        }
                    }
                    byte[] png = null;
                    int fw = 0;
                    int fh = 0;
                    long capturedAtMs = 0L;
                    int seq = 0;
                    Bitmap snapshot = null;
                    synchronized (latest) {
                        Bitmap current = latest[0];
                        if (current != null && !current.isRecycled()) {
                            snapshot = current.copy(Bitmap.Config.ARGB_8888, false);
                            capturedAtMs = latestAtMs.get();
                            seq = latestSeq.get();
                        }
                    }
                    if (snapshot != null) {
                        fw = snapshot.getWidth();
                        fh = snapshot.getHeight();
                        try {
                            // tt 11-30: a lossless 1260x2800 PNG was ~1.6 MB, ~2.2 MB of base64 lines, and cost ~8 s per
                            // step on the vivo. The loop re-encodes to JPEG for the model anyway, so send JPEG from here.
                            java.io.ByteArrayOutputStream jpegBuf = new java.io.ByteArrayOutputStream(1 << 17);
                            snapshot.compress(Bitmap.CompressFormat.JPEG, 85, jpegBuf);
                            png = jpegBuf.toByteArray();
                            if (png.length == 0) {
                                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(1 << 17);
                                snapshot.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                                png = buffer.toByteArray();
                            }
                        } catch (Throwable t) {
                            emit("ERROR frame-encode " + t.getClass().getSimpleName() + ":" + t.getMessage());
                            return;
                        } finally {
                            snapshot.recycle();
                        }
                        synchronized (lastStill) {
                            lastStill[0] = png;
                            lastStillDims[0] = fw;
                            lastStillDims[1] = fh;
                        }
                    } else {
                        synchronized (lastStill) {
                            png = lastStill[0];
                            fw = lastStillDims[0];
                            fh = lastStillDims[1];
                        }
                    }
                    if (png == null || png.length == 0) {
                        emit("NOFRAME");
                        return;
                    }
                    final int maxInlineBytes = 4 * 1024 * 1024;
                    if (png.length > maxInlineBytes) {
                        emit("ERROR frame-inline-too-large " + png.length);
                        return;
                    }
                    String b64 = android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP);
                    if (!emit("FRAMEB64_BEGIN " + png.length + " " + fw + "x" + fh
                            + " at=" + capturedAtMs + " seq=" + seq)) return;
                    final int chunkSize = 4096;
                    for (int off = 0; off < b64.length(); off += chunkSize) {
                        int end = Math.min(off + chunkSize, b64.length());
                        if (!emit("FRAMEB64_DATA " + b64.substring(off, end))) return;
                    }
                    emit("FRAMEB64_END");
                });
                continue;
            }
            if (line.equals("frame") || line.startsWith("frame ")) {
                String path = line.length() > 6 ? line.substring(6).trim() : "/data/local/tmp/pa-frame.png";
                final String framePath = path;
                frameWrites.post(() -> {
                    // Copy the latest bitmap under the lock and release immediately so pa-frames never stalls
                    // behind PNG compression or disk I/O.
                    Bitmap snapshot = null;
                    synchronized (latest) {
                        Bitmap current = latest[0];
                        if (current != null && !current.isRecycled()) {
                            snapshot = current.copy(Bitmap.Config.ARGB_8888, false);
                        }
                    }
                    if (snapshot == null) {
                        emit("NOFRAME");
                        return;
                    }
                    int fw = snapshot.getWidth();
                    int fh = snapshot.getHeight();
                    byte[] png;
                    try {
                        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(1 << 17);
                        snapshot.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                        png = buffer.toByteArray();
                    } catch (Throwable t) {
                        emit("ERROR frame-encode " + t.getClass().getSimpleName() + ":" + t.getMessage());
                        return;
                    } finally {
                        snapshot.recycle();
                    }
                    if (!writeAtomically(framePath, png)) {
                        return;
                    }
                    synchronized (lastStill) {
                        lastStill[0] = png;
                        lastStillDims[0] = fw;
                        lastStillDims[1] = fh;
                    }
                    emit("FRAME " + framePath + " " + fw + "x" + fh);
                });
                continue;
            }
            if (line.startsWith("recapture")) {
                String path = line.length() > 9 ? line.substring(9).trim() : "/data/local/tmp/pa-frame.png";
                final String stillPath = path;
                frameWrites.post(() -> {
                    byte[] png;
                    int fw;
                    int fh;
                    synchronized (lastStill) {
                        png = lastStill[0];
                        fw = lastStillDims[0];
                        fh = lastStillDims[1];
                    }
                    // If no previous `frame` succeeded yet, compress the live bitmap directly instead of
                    // answering NOFRAME while the H.264 stream is actively receiving frames.
                    if (png == null) {
                        Bitmap snapshot = null;
                        synchronized (latest) {
                            Bitmap current = latest[0];
                            if (current != null && !current.isRecycled()) {
                                snapshot = current.copy(Bitmap.Config.ARGB_8888, false);
                            }
                        }
                        if (snapshot == null) {
                            emit("NOFRAME");
                            return;
                        }
                        fw = snapshot.getWidth();
                        fh = snapshot.getHeight();
                        try {
                            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(1 << 17);
                            snapshot.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                            png = buffer.toByteArray();
                        } catch (Throwable t) {
                            emit("ERROR frame-encode " + t.getClass().getSimpleName() + ":" + t.getMessage());
                            return;
                        } finally {
                            snapshot.recycle();
                        }
                        synchronized (lastStill) {
                            lastStill[0] = png;
                            lastStillDims[0] = fw;
                            lastStillDims[1] = fh;
                        }
                    }
                    if (!writeAtomically(stillPath, png)) {
                        return;
                    }
                    emit("FRAME " + stillPath + " " + fw + "x" + fh);
                });
                continue;
            }
            // M01b: `streamstop` must be checked before `stream`. It used to sit after the `stream` branch,
            // whose `startsWith("stream")` matched it, tried to parse "stop" as a port and started the encoder
            // again — so the video never stopped.
            if (line.startsWith("streamstop")) {
                encoder.stop();
                emit("STREAMSTOPPED");
                System.out.flush();
                continue;
            }
            if (line.equals("stream") || line.startsWith("stream ")) {
                // `stream [port]` starts H.264 encoding and returns the port it listens on. The app
                // connects; every encoded frame then goes out on that socket.
                int requested = 0;
                String arg = line.length() > 6 ? line.substring(6).trim() : "";
                if (!arg.isEmpty()) {
                    try {
                        requested = Integer.parseInt(arg);
                    } catch (NumberFormatException ignored) {
                    }
                }
                String verdict = encoder.start(requested);
                scheduleVideo.accept(true);
                emit(verdict);
                System.out.flush();
                continue;
            }
            if (line.startsWith("fps")) {
                int fps = 60;
                try {
                    fps = Integer.parseInt(line.substring(3).trim());
                } catch (Exception ignored) {
                }
                encoder.setFps(fps);
                emit("FPS " + fps);
                System.out.flush();
                continue;
            }
            // M01b: a new app-side surface needs a key frame before it can start decoding; the app asks for
            // one when it attaches, so a window opened mid-stream is not left waiting for the next GOP.
            if (line.startsWith("keyframe")) {
                encoder.requestKeyframe();
                scheduleVideo.accept(true);
                emit("KEYFRAME");
                System.out.flush();
                continue;
            }
            if (line.startsWith("movetask ")) {
                emit(handleMoveTask(line.substring("movetask ".length()).trim()));
                System.out.flush();
                continue;
            }
            if (line.equals("list-tasks")) {
                handleListTasks();
                System.out.flush();
                continue;
            }
        }
        stopping.set(true);
        synchronized (latest) { latest.notifyAll(); }
        frameWrites.removeCallbacksAndMessages(null);
        stillThread.quitSafely();
        frameThread.quitSafely();
        synchronized (surfaceLock) {
            releaseOwnedDisplay();
            reader.close();
        }
        videoHandler.removeCallbacksAndMessages(null);
        videoHandler.post(encoder::stop);
        videoThread.quitSafely();
        emit("RELEASED");
    }

    /**
     * H.264 encode of the virtual display's surface.
     *
     * The display's own ImageReader keeps producing stills for step screenshots; the encoder is
     * attached as a second consumer through {@code createInputSurface()} and the platform composites
     * into it. Sending the stream over loopback (rather than replaying PNGs) is what makes the live
     * window smooth: ~60 fps at a fraction of the bytes.
     */
    static final class Encoder {
        private final int width;
        private final int height;
        private final float displayRefreshRate;
        private MediaCodec codec;
        private Surface inputSurface;
        private ServerSocket server;
        private Socket client;
        private Thread pump;
        private volatile boolean running;
        private volatile int fps = 60;

        Encoder(int width, int height, float displayRefreshRate) {
            // Even dimensions: encoders reject odd width/height.
            this.width = width & ~1;
            this.height = height & ~1;
            this.displayRefreshRate = displayRefreshRate > 0 ? displayRefreshRate : 60f;
        }

        /** Starts encoding; returns the reply line the app parses. */
        synchronized String start(int requestedPort) {
            if (running) return "STREAMING " + (server == null ? 0 : server.getLocalPort()) + " fps=" + fps;
            try {
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
                // The frame-rate ceiling is the smaller of the requested rate, the panel's refresh
                // rate and what the encoder advertises. The live UI asks for 30/60/90/120.
                int target = clampFps(fps);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(width, height, target));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, target);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                format.setInteger(MediaFormat.KEY_MAX_FPS_TO_ENCODER, target);
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
                codec = MediaCodec.createEncoderByType("video/avc");
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                inputSurface = codec.createInputSurface();

                server = new ServerSocket(requestedPort, 1, InetAddress.getByName("127.0.0.1"));
                codec.start();
                running = true;
                final MediaCodec localCodec = codec;
                pump = new Thread(() -> pump(localCodec), "pa-encoder-pump");
                pump.start();
                // Accept on its own thread: the app connects right after it reads this line.
                Thread acceptor = new Thread(() -> {
                    try {
                        client = server.accept();
                        client.setTcpNoDelay(true);
                    } catch (Throwable ignored) {
                    }
                }, "pa-encoder-accept");
                acceptor.setDaemon(true);
                acceptor.start();
                return "STREAMING " + server.getLocalPort() + " fps=" + target;
            } catch (Throwable t) {
                stop();
                return "STREAM_FAILED " + t;
            }
        }

        void setFps(int requested) {
            fps = requested;
            if (!running || codec == null) return;
            try {
                Bundle params = new Bundle();
                int target = clampFps(requested);
                params.putInt(MediaFormat.KEY_FRAME_RATE, target);
                params.putInt(MediaFormat.KEY_MAX_FPS_TO_ENCODER, target);
                codec.setParameters(params);
            } catch (Throwable ignored) {
                // Older encoders refuse parameter changes; the next start() picks the new rate up.
            }
        }

        /**
         * Asks the encoder for an immediate I frame.
         *
         * M01b: the app's decoder has no reference frames for a freshly attached surface, so it cannot render
         * anything until a key frame arrives. Waiting for the normal GOP would leave a window opened mid-stream
         * black for up to a second.
         */
        void requestKeyframe() {
            if (!running || codec == null) return;
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(params);
            } catch (Throwable ignored) {
                // A codec that refuses the request is not a failure: the next GOP still arrives.
            }
        }

        private long lastDrawMs;

        boolean frameDue(boolean force) {
            return running && (force || android.os.SystemClock.uptimeMillis() - lastDrawMs
                    >= 1000L / Math.max(clampFps(fps), 1));
        }

        /**
         * Paints one display picture onto the encoder's input surface, at most [fps] times a second
         * unless [force] (a keyframe request or a fresh stream must get a picture even on a still screen).
         */
        void draw(Bitmap bitmap, boolean force) {
            Surface surface = inputSurface;
            if (!running || surface == null || bitmap.isRecycled()) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (!force && now - lastDrawMs < 1000L / Math.max(clampFps(fps), 1)) return;
            lastDrawMs = now;
            try {
                android.graphics.Canvas canvas = surface.lockHardwareCanvas();
                try {
                    canvas.drawBitmap(bitmap, 0f, 0f, null);
                } finally {
                    surface.unlockCanvasAndPost(canvas);
                }
            } catch (Throwable t) {
                emit("STREAM_ERROR draw " + t);
                System.out.flush();
            }
        }

        synchronized void stop() {
            running = false;
            try {
                if (client != null) client.close();
            } catch (Throwable ignored) {
            }
            try {
                if (server != null) server.close();
            } catch (Throwable ignored) {
            }
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Throwable ignored) {
            }
            codec = null;
            try {
                if (inputSurface != null) inputSurface.release();
            } catch (Throwable ignored) {
            }
            inputSurface = null;
            client = null;
            server = null;
        }

        private int clampFps(int requested) {
            int panel = Math.round(displayRefreshRate);
            int ceiling = panel > 0 ? panel : 60;
            int target = Math.min(Math.max(requested, 1), ceiling);
            return Math.max(target, 15);
        }

        /** Roughly 0.08 bit per pixel per frame: smooth UI without starving the encoder. */
        private int bitrateFor(int w, int h, int f) {
            long bpp = (long) w * h * f / 12L;
            return (int) Math.max(1_000_000L, Math.min(bpp, 12_000_000L));
        }

        /**
         * Drains the encoder and writes frames to the connected socket.
         *
         * Wire format per frame: [1 byte flags][4 bytes length][8 bytes pts us][payload], all big
         * endian. Flags bit 0 = codec config (SPS/PPS, no picture), bit 1 = key frame.
         */
        private void pump(MediaCodec localCodec) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            // The codec emits its config once, possibly before the app has connected: keep it and send it
            // first to whichever client is connected, or the decoder never gets its csd and stays black.
            byte[] lastConfig = null;
            Socket configSentTo = null;
            while (running) {
                try {
                    int index = localCodec.dequeueOutputBuffer(info, 10_000);
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (index < 0) continue;
                    ByteBuffer buffer = localCodec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0) {
                        byte[] payload = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.get(payload, 0, info.size);
                        boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        byte flags = (byte) ((config ? 1 : 0) | (key ? 2 : 0));
                        if (config) lastConfig = payload;
                        Socket out = client;
                        if (out != null && !out.isClosed()) {
                            java.io.OutputStream os = out.getOutputStream();
                            if (!config && configSentTo != out && lastConfig != null) {
                                ByteBuffer cfg = ByteBuffer.allocate(13);
                                cfg.put((byte) 1);
                                cfg.putInt(lastConfig.length);
                                cfg.putLong(0L);
                                os.write(cfg.array());
                                os.write(lastConfig);
                            }
                            configSentTo = out;
                            ByteBuffer header = ByteBuffer.allocate(13);
                            header.put(flags);
                            header.putInt(payload.length);
                            header.putLong(info.presentationTimeUs);
                            os.write(header.array());
                            os.write(payload);
                            os.flush();
                        }
                    }
                    localCodec.releaseOutputBuffer(index, false);
                } catch (Throwable t) {
                    if (running) {
                        emit("STREAM_ERROR " + t);
                        System.out.flush();
                    }
                    return;
                }
            }
        }
    }

    private static String handleMoveTask(String args) {
        String[] parts = args.split("\\s+");
        if (parts.length < 2) {
            return "MOVETASK_ERR usage";
        }
        try {
            int taskId = Integer.parseInt(parts[0]);
            int targetDisplayId = Integer.parseInt(parts[1]);
            Object atm = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            if (atm == null) {
                return "MOVETASK_ERR atm_null";
            }
            Method moveMethod = null;
            for (Method m : atm.getClass().getMethods()) {
                String name = m.getName();
                Class<?>[] params = m.getParameterTypes();
                if (("moveRootTaskToDisplay".equals(name) || "moveStackToDisplay".equals(name))
                        && params.length == 2
                        && params[0] == int.class
                        && params[1] == int.class) {
                    moveMethod = m;
                    if ("moveRootTaskToDisplay".equals(name)) {
                        break;
                    }
                }
            }
            if (moveMethod == null) {
                return "MOVETASK_ERR method_unavailable";
            }
            moveMethod.invoke(atm, taskId, targetDisplayId);
            return "MOVETASK_OK " + taskId + " " + targetDisplayId;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String msg = cause.getMessage() != null ? cause.getMessage().replace('\n', ' ') : "";
            return "MOVETASK_ERR " + cause.getClass().getSimpleName() + ":" + msg;
        }
    }

    private static void handleListTasks() {
        try {
            Object atm = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            if (atm == null) {
                emit("LISTTASKS_END");
                return;
            }
            Method listMethod = null;
            for (Method m : atm.getClass().getMethods()) {
                if ("getAllRootTaskInfos".equals(m.getName()) && m.getParameterTypes().length == 0) {
                    listMethod = m;
                    break;
                }
            }
            if (listMethod == null) {
                emit("LISTTASKS_END");
                return;
            }
            Object raw = listMethod.invoke(atm);
            if (raw instanceof java.util.List<?>) {
                for (Object info : (java.util.List<?>) raw) {
                    if (info == null) continue;
                    Integer taskId = readIntField(info, "taskId", "stackId");
                    Integer dispId = readIntField(info, "displayId");
                    Integer userId = readIntField(info, "userId");
                    String pkg = readComponentPackage(info, "topActivity", "realActivity", "origActivity");
                    if (taskId != null && dispId != null) {
                        emit("TASK id=" + taskId + " display=" + dispId
                                + " user=" + (userId != null ? userId : 0)
                                + " pkg=" + (pkg != null ? pkg : "-"));
                    }
                }
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            emit("NOTE list-tasks-err " + cause.getClass().getSimpleName());
        }
        emit("LISTTASKS_END");
    }

    private static Integer readIntField(Object target, String... names) {
        for (String name : names) {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    Object v = f.get(target);
                    if (v instanceof Number) {
                        return ((Number) v).intValue();
                    }
                } catch (Throwable ignored) {
                }
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static String readComponentPackage(Object target, String... names) {
        for (String name : names) {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    Object v = f.get(target);
                    if (v instanceof android.content.ComponentName) {
                        return ((android.content.ComponentName) v).getPackageName();
                    }
                } catch (Throwable ignored) {
                }
                c = c.getSuperclass();
            }
        }
        return null;
    }
}
