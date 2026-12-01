package com.pocketagent.helper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps a virtual display that owns its display group awake while the helper holds it.
 *
 * Ported from Mika, `app/src/main/java/com/wangzan101/mika/cap/phone/shell/DisplayAwake.kt`
 * (Apache-2.0, Copyright Mika authors — see third_party/mika/LICENSE and NOTICE).
 *
 * Why this exists: a trusted virtual display created with `VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP` (Android 13+)
 * sits in its own display group and has its own screen-off timer. Injected input does not count as user activity
 * on that group, so without a periodic per-display `userActivity` poke the display eventually sleeps — SurfaceFlinger
 * stops compositing, captured frames freeze, and taps do nothing.
 *
 * Policy kept from Mika:
 *  - Only start when the display actually has its own display group (never poke `DEFAULT_DISPLAY_GROUP`, which
 *    would keep the owner's main screen awake).
 *  - Only call the Android 12+ per-display `IPowerManager.userActivity(int, long, int, int)` overload; never fall
 *    back to the legacy 3-argument overload that targets the default display group.
 *  - Bound the poke period to `[MIN_PERIOD_MS, MAX_PERIOD_MS]` (default `DEFAULT_PERIOD_MS = 4000ms`, well below
 *    Android's shortest 15s screen timeout).
 *  - If poking fails once (unsupported platform/API), stop trying and leave the display usable.
 *  - Log one line at start and one line at stop (tag `MiodoAwake`).
 *
 * Pure Java 8 with no Android SDK imports so the same class compiles into `pa-helper.jar` and runs in JVM unit tests.
 */
public final class DisplayAwake {

    public static final String LOG_TAG = "MiodoAwake";
    /** Default poke interval: Mika's 4 s (well under Android's shortest 15 s display timeout). */
    public static final long DEFAULT_PERIOD_MS = 4_000L;
    /** Lower bound so a misconfigured caller cannot busy-loop PowerManager. */
    public static final long MIN_PERIOD_MS = 1_000L;
    /** Upper bound so the poke still fires before Android's shortest 15 s screen-off timer. */
    public static final long MAX_PERIOD_MS = 10_000L;
    /** PowerManager.USER_ACTIVITY_EVENT_TOUCH. */
    public static final int EVENT_TOUCH = 2;
    /** Display.DEFAULT_DISPLAY_GROUP (hidden platform constant). */
    public static final int DEFAULT_DISPLAY_GROUP = 0;

    private static final Class<?>[] PER_DISPLAY_PARAMS = new Class<?>[] {
            int.class, long.class, int.class, int.class
    };

    /** Reports one user-activity poke for [displayId]; returns false when the platform cannot poke per display. */
    public interface Poker {
        boolean poke(int displayId);
    }

    /** Runs [task] immediately and then every [periodMs]; returns a cancel handle. */
    public interface Repeater {
        Runnable schedule(long periodMs, Runnable task);
    }

    /** Receives one-line lifecycle messages (wired to `Log.i(LOG_TAG, ...)` in the helper). */
    public interface Logger {
        void log(String message);
    }

    private final Poker poker;
    private final Repeater repeater;
    private final long periodMs;
    private final Logger logger;
    private final Map<Integer, Runnable> running = new HashMap<>();
    private volatile boolean unavailable = false;

    public DisplayAwake(Poker poker, Repeater repeater) {
        this(poker, repeater, DEFAULT_PERIOD_MS, message -> { });
    }

    public DisplayAwake(Poker poker, Repeater repeater, long periodMs, Logger logger) {
        if (poker == null) throw new IllegalArgumentException("poker is null");
        if (repeater == null) throw new IllegalArgumentException("repeater is null");
        this.poker = poker;
        this.repeater = repeater;
        this.periodMs = boundPeriodMs(periodMs);
        this.logger = logger != null ? logger : message -> { };
    }

    public long periodMs() {
        return periodMs;
    }

    public boolean isUnavailable() {
        return unavailable;
    }

    public boolean isRunning(int displayId) {
        synchronized (running) {
            return running.containsKey(displayId);
        }
    }

    /**
     * Starts periodic keep-awake pokes for [displayId].
     *
     * Refuses display 0 (`DEFAULT_DISPLAY`) and negative display IDs so a caller mistake can never keep the owner's
     * main screen awake. Logs one line when started.
     */
    public boolean start(int displayId) {
        if (unavailable || displayId <= 0) {
            return false;
        }
        Runnable cancel = repeater.schedule(periodMs, () -> {
            if (!poker.poke(displayId)) {
                giveUp();
            }
        });
        Runnable previous;
        synchronized (running) {
            previous = running.put(displayId, cancel);
        }
        if (previous != null) {
            previous.run();
        }
        // If the initial poke failed synchronously before `running.put`, cancel immediately.
        if (unavailable) {
            stopAll("poke_unavailable");
            return false;
        }
        logger.log("start display=" + displayId + " periodMs=" + periodMs);
        return true;
    }

    /** Stops keep-awake pokes for [displayId] if running, logging one line on transition. */
    public boolean stop(int displayId) {
        return stop(displayId, "released");
    }

    public boolean stop(int displayId, String reason) {
        Runnable cancel;
        synchronized (running) {
            cancel = running.remove(displayId);
        }
        if (cancel == null) {
            return false;
        }
        cancel.run();
        logger.log("stop display=" + displayId + " reason=" + reason);
        return true;
    }

    /** Stops all active keep-awake timers, logging one line per stopped display. */
    public void stopAll() {
        stopAll("released");
    }

    public void stopAll(String reason) {
        List<Map.Entry<Integer, Runnable>> entries;
        synchronized (running) {
            if (running.isEmpty()) {
                return;
            }
            entries = new ArrayList<>(running.entrySet());
            running.clear();
        }
        for (Map.Entry<Integer, Runnable> entry : entries) {
            entry.getValue().run();
            logger.log("stop display=" + entry.getKey() + " reason=" + reason);
        }
    }

    private void giveUp() {
        unavailable = true;
        stopAll("poke_unavailable");
    }

    /** Clamps a requested poke period to `[MIN_PERIOD_MS, MAX_PERIOD_MS]`, defaulting non-positive inputs. */
    public static long boundPeriodMs(long requestedMs) {
        if (requestedMs <= 0L) {
            return DEFAULT_PERIOD_MS;
        }
        if (requestedMs < MIN_PERIOD_MS) {
            return MIN_PERIOD_MS;
        }
        if (requestedMs > MAX_PERIOD_MS) {
            return MAX_PERIOD_MS;
        }
        return requestedMs;
    }

    /**
     * Whether keep-awake should run for a virtual display created with [flags].
     *
     * Only true when the display requested [ownGroupFlag] AND is not sitting in [DEFAULT_DISPLAY_GROUP] (0).
     * When [groupId] cannot be read (`null`), falls back to whether [ownGroupFlag] is set in [flags].
     */
    public static boolean needed(int flags, int ownGroupFlag, Integer groupId) {
        if (ownGroupFlag == 0 || (flags & ownGroupFlag) == 0) {
            return false;
        }
        return groupId == null || groupId.intValue() != DEFAULT_DISPLAY_GROUP;
    }

    /**
     * Finds the Android 12+ per-display `IPowerManager.userActivity(int displayId, long time, int event, int flags)`
     * overload. Returns `null` when only the older 3-argument overload exists (which pokes the default display group).
     */
    public static Method userActivityMethod(Class<?> powerManagerClass) {
        if (powerManagerClass == null) {
            return null;
        }
        Method found = scanUserActivityMethods(powerManagerClass.getMethods());
        if (found != null) {
            return found;
        }
        Class<?> current = powerManagerClass;
        while (current != null) {
            found = scanUserActivityMethods(current.getDeclaredMethods());
            if (found != null) {
                found.setAccessible(true);
                return found;
            }
            for (Class<?> iface : current.getInterfaces()) {
                found = scanUserActivityMethods(iface.getMethods());
                if (found != null) {
                    found.setAccessible(true);
                    return found;
                }
                found = scanUserActivityMethods(iface.getDeclaredMethods());
                if (found != null) {
                    found.setAccessible(true);
                    return found;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static Method scanUserActivityMethods(Method[] methods) {
        for (Method method : methods) {
            if (!"userActivity".equals(method.getName())) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length != PER_DISPLAY_PARAMS.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < PER_DISPLAY_PARAMS.length; i++) {
                if (params[i] != PER_DISPLAY_PARAMS[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return method;
            }
        }
        return null;
    }
}
