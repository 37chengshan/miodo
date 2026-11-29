package dev.pocketagent.m0c.display;

import com.pocketagent.helper.DisplayAwake;

import org.junit.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * LANE AWAKE: policy tests for {@link DisplayAwake} (ported from Mika's DisplayAwake.kt, Apache-2.0).
 *
 * Each test documents its red-before mutation — the bug it would catch if the policy regressed.
 */
public class DisplayAwakeTest {

    private static final int OWN_GROUP = 1 << 11;
    private static final int TRUSTED = 1 << 10;

    // Red-before: without the `groupId != DEFAULT_DISPLAY_GROUP` guard in DisplayAwake.needed(),
    // a display that ended up in display group 0 would be poked and keep the owner's main screen awake.
    @Test
    public void neededOnlyWhenOwnGroupFlagIsSetAndNotInDefaultGroup() {
        assertTrue("own group flag + non-default group needs keep-awake",
                DisplayAwake.needed(TRUSTED | OWN_GROUP, OWN_GROUP, 3));
        assertTrue("own group flag + unreadable groupId falls back to flag",
                DisplayAwake.needed(TRUSTED | OWN_GROUP, OWN_GROUP, null));
        assertFalse("default display group (0) must never be poked",
                DisplayAwake.needed(TRUSTED | OWN_GROUP, OWN_GROUP, DisplayAwake.DEFAULT_DISPLAY_GROUP));
        assertFalse("display without OWN_DISPLAY_GROUP flag does not need keep-awake",
                DisplayAwake.needed(TRUSTED, OWN_GROUP, 3));
        assertFalse("zero ownGroupFlag must not match",
                DisplayAwake.needed(TRUSTED | OWN_GROUP, 0, 3));
    }

    // Red-before: if boundPeriodMs() returned the raw input without clamping, a 0 ms or 50 ms period
    // would busy-loop PowerManager, and a 60_000 ms period would let Android's 15 s timeout sleep the VD.
    @Test
    public void periodIsBoundedBetweenMinAndMax() {
        assertEquals(DisplayAwake.DEFAULT_PERIOD_MS, DisplayAwake.boundPeriodMs(0L));
        assertEquals(DisplayAwake.DEFAULT_PERIOD_MS, DisplayAwake.boundPeriodMs(-500L));
        assertEquals(DisplayAwake.MIN_PERIOD_MS, DisplayAwake.boundPeriodMs(250L));
        assertEquals(DisplayAwake.MAX_PERIOD_MS, DisplayAwake.boundPeriodMs(60_000L));
        assertEquals(5_000L, DisplayAwake.boundPeriodMs(5_000L));
    }

    // Red-before: if start() did not schedule/log or stop() did not cancel and log once,
    // the timer would leak after virtual display release or spam duplicate stop lines.
    @Test
    public void startSchedulesBoundedPeriodAndStopCancelsAndLogsOnce() {
        List<String> logs = new ArrayList<>();
        AtomicInteger pokes = new AtomicInteger();
        AtomicInteger cancels = new AtomicInteger();
        long[] seenPeriod = new long[1];

        DisplayAwake awake = new DisplayAwake(
                displayId -> {
                    pokes.incrementAndGet();
                    return true;
                },
                (periodMs, task) -> {
                    seenPeriod[0] = periodMs;
                    task.run();
                    return cancels::incrementAndGet;
                },
                30_000L, // above MAX_PERIOD_MS -> clamped
                logs::add
        );

        assertEquals(DisplayAwake.MAX_PERIOD_MS, awake.periodMs());
        assertTrue(awake.start(7));
        assertEquals(DisplayAwake.MAX_PERIOD_MS, seenPeriod[0]);
        assertEquals(1, pokes.get());
        assertTrue(awake.isRunning(7));
        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("start display=7"));

        assertTrue(awake.stop(7));
        assertFalse(awake.isRunning(7));
        assertEquals(1, cancels.get());
        assertEquals(2, logs.size());
        assertTrue(logs.get(1).contains("stop display=7"));

        // Second stop is idempotent: no extra cancel, no extra log line.
        assertFalse(awake.stop(7));
        assertEquals(1, cancels.get());
        assertEquals(2, logs.size());
    }

    // Red-before: without the `displayId <= 0` guard in start(), a bug passing Display.DEFAULT_DISPLAY (0)
    // would poke the owner's main display.
    @Test
    public void refusesDefaultOrNegativeDisplayId() {
        AtomicInteger scheduled = new AtomicInteger();
        DisplayAwake awake = new DisplayAwake(
                id -> true,
                (periodMs, task) -> {
                    scheduled.incrementAndGet();
                    return () -> { };
                }
        );

        assertFalse(awake.start(0));
        assertFalse(awake.start(-1));
        assertEquals(0, scheduled.get());
    }

    // Red-before: if giveUp() did not cancel an immediate failure occurring before running.put(),
    // the scheduled timer would keep firing forever against an unsupported PowerManager API.
    @Test
    public void immediatePokeFailureGivesUpAndCancelsTimer() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> logs = new ArrayList<>();

        DisplayAwake awake = new DisplayAwake(
                id -> false,
                (periodMs, task) -> {
                    task.run(); // fails synchronously before start() stores the cancel handle
                    return () -> cancelled.set(true);
                },
                DisplayAwake.DEFAULT_PERIOD_MS,
                logs::add
        );

        assertFalse(awake.start(9));
        assertTrue("must mark unavailable after failure", awake.isUnavailable());
        assertTrue("must cancel timer even when failure happened synchronously", cancelled.get());
        assertFalse(awake.isRunning(9));
        assertFalse("subsequent start must not retry once unavailable", awake.start(10));
    }

    // Red-before: a later poke failure (permission revoked, PowerManager restarted) that only set a flag
    // would leave the repeating task alive, poking the owner's display forever after the policy had given up.
    @Test
    public void aLaterPokeFailureCancelsTheTimerAndStopsOnce() {
        List<String> logs = new ArrayList<>();
        AtomicReference<Runnable> scheduled = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger pokes = new AtomicInteger();

        DisplayAwake awake = new DisplayAwake(
                id -> {
                    pokes.incrementAndGet();
                    return false; // the first periodic poke after start fails
                },
                (periodMs, task) -> {
                    scheduled.set(task);
                    return () -> cancelled.set(true);
                },
                DisplayAwake.DEFAULT_PERIOD_MS,
                logs::add
        );

        assertTrue(awake.start(11));
        scheduled.get().run();

        assertTrue("a failed poke marks the policy unavailable", awake.isUnavailable());
        assertFalse("the timer must be cancelled, not left running", awake.isRunning(11));
        assertTrue("the cancel handle must run", cancelled.get());
        assertEquals("one stop line only", 2, logs.size());
        assertTrue(logs.get(1).contains("stop display=11"));
    }

    // Red-before: if userActivityMethod() matched by name alone without checking the 4-arg per-display
    // signature, it could invoke legacy userActivity(long, int, int) and keep the owner's main screen awake.
    @Test
    public void userActivityMethodMatchesOnlyFourArgPerDisplayOverload() {
        Method perDisplay = DisplayAwake.userActivityMethod(ModernPowerManager.class);
        assertNotNull("Android 12+ 4-arg overload must be found", perDisplay);
        assertEquals(4, perDisplay.getParameterCount());

        assertNull("legacy 3-arg overload must be rejected",
                DisplayAwake.userActivityMethod(LegacyPowerManager.class));
        assertNull("null class must return null", DisplayAwake.userActivityMethod(null));
    }

    public static final class ModernPowerManager {
        public void userActivity(long time, int event, int flags) {
        }

        public void userActivity(int displayId, long time, int event, int flags) {
        }
    }

    public static final class LegacyPowerManager {
        public void userActivity(long time, int event, int flags) {
        }
    }
}
