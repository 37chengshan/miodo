package dev.pocketagent.m0c.care

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1d: the locked-device verdict and the gate that suspends on it.
 *
 * The readings below are the four a real phone produces. The two that matter most are the ones that broke the
 * reference implementation: a ROM that reports `keyguardLocked` after an unlock, and a ROM that never sends
 * `USER_PRESENT`.
 */
class DeviceStateTest {

    // --- the verdict ------------------------------------------------------------------------------------

    @Test
    fun aSwipeOnlyKeyguardIsNotLocked() {
        // keyguard up, but no credential: the agent can swipe it away itself, so the run must not stop.
        val reading = DeviceReading(interactive = true, keyguardLocked = true, deviceLocked = false)
        assertFalse(reading.locked)
    }

    @Test
    fun aRomThatKeepsReportingALockedKeyguardAfterUnlockDoesNotStrandTheRun() {
        // The HyperOS case (#590): keyguardLocked stays true, isDeviceLocked is false. Reading the keyguard would
        // leave the task waiting for an unlock that already happened.
        val reading = DeviceReading(interactive = true, keyguardLocked = true, deviceLocked = false)
        assertFalse("the verdict must come from isDeviceLocked", reading.locked)
    }

    @Test
    fun anOffScreenCountsAsLockedEvenWhenUnlocked() {
        // The panel being off is not the same as the device being locked, but injected touches are dropped all the
        // same, so a run must wait.
        val reading = DeviceReading(interactive = false, keyguardLocked = false, deviceLocked = false)
        assertTrue(reading.locked)
    }

    @Test
    fun aCredentialLockedDeviceIsLocked() {
        assertTrue(DeviceReading(interactive = true, keyguardLocked = true, deviceLocked = true).locked)
    }

    @Test
    fun theStateTracksReadingsAndRemembersThatItWaited() {
        var reading = DeviceReading.USABLE
        val state = LockState { reading }
        assertFalse(state.locked.value)

        reading = DeviceReading(interactive = false, keyguardLocked = false, deviceLocked = true)
        assertTrue(state.refresh())
        assertTrue(state.locked.value)
        assertTrue(state.needsPolling())

        reading = DeviceReading.USABLE
        assertFalse(state.refresh())
        assertFalse(state.needsPolling())
        assertTrue("the run earned a resume", state.recovered())
    }

    @Test
    fun aPhoneThatWasNeverLockedDidNotEarnAResume() {
        val state = LockState { DeviceReading.USABLE }
        state.refresh()
        assertFalse(state.recovered())
    }

    // --- the gate ---------------------------------------------------------------------------------------

    private class FakeSleep {
        var slept = 0L
        val sleep: suspend (Long) -> Unit = { ms -> slept += ms }
    }

    private class Time {
        var now = 0L
    }

    private fun gate(
        locked: MutableStateFlow<Boolean>,
        time: Time,
        sleep: FakeSleep = FakeSleep(),
        refresh: () -> Boolean = { locked.value },
        onWaitStart: () -> Unit = {},
        onWaitEnd: () -> Unit = {},
    ): DeviceGate = DeviceGate(
        locked = locked as StateFlow<Boolean>,
        refresh = refresh,
        onWaitStart = onWaitStart,
        onWaitEnd = onWaitEnd,
        clock = { time.now },
        sleep = { ms -> sleep.slept += ms; time.now += ms },
    )

    @Test
    fun anUnlockedPhoneCostsOneReadAndNeverSuspends() = runBlocking {
        val time = Time()
        val sleep = FakeSleep()
        val locked = MutableStateFlow(false)
        var waits = 0
        val g = gate(locked, time, sleep, onWaitStart = { waits++ })

        assertTrue(g.awaitUsable())
        assertEquals(0, waits)
        assertEquals(0L, sleep.slept)
        assertEquals(GateStatus.Ready, g.status.value)
    }

    @Test
    fun aLockedPhoneSuspendsAndResumesByItselfWhenTheOwnerUnlocks() = runBlocking {
        val time = Time()
        val locked = MutableStateFlow(true)
        val sleep = FakeSleep()
        var started = 0
        var ended = 0
        val g = gate(locked, time, sleep, onWaitStart = { started++ }, onWaitEnd = { ended++ })

        // The owner unlocks after two polls.
        var polls = 0
        val gate = DeviceGate(
            locked = locked,
            refresh = { locked.value },
            onWaitStart = { started++ },
            onWaitEnd = { ended++ },
            clock = { time.now },
            sleep = { ms ->
                time.now += ms
                if (++polls == 2) locked.value = false
            },
        )

        assertTrue("the run resumes after the unlock", gate.awaitUsable())
        assertEquals(GateStatus.Ready, gate.status.value)
        assertEquals(1, gate.waits)
        assertEquals(1, started)
        assertEquals(1, ended)
        assertTrue("the wait is measured", gate.waitedMs >= 2 * DeviceGate.POLL_STEP_MS)
        assertNull(gate.lastRefusal)
    }

    @Test
    fun aPhoneThatStaysLockedRefusesPastTheCapRatherThanSpinningForever() = runBlocking {
        val time = Time()
        val locked = MutableStateFlow(true)
        val gate = DeviceGate(
            locked = locked,
            refresh = { true },
            clock = { time.now },
            sleep = { ms -> time.now += ms },
        )
        assertFalse(gate.awaitUsable())
        assertEquals(GateRefusal.StillLocked, gate.lastRefusal)
    }

    @Test
    fun aRunGetsOnlyTwoWaits() = runBlocking {
        // A third unlock means the task is not going to finish unattended; it hands back instead.
        val time = Time()
        val locked = MutableStateFlow(true)
        val gate = DeviceGate(
            locked = locked,
            refresh = { true },
            clock = { time.now },
            sleep = { ms -> time.now += ms },
            waitCapMs = 1_000L,
        )
        assertFalse(gate.awaitUsable())
        assertFalse(gate.awaitUsable())
        assertFalse("the third wait is refused before it starts", gate.awaitUsable())
        assertEquals(GateRefusal.TooManyWaits, gate.lastRefusal)
        assertEquals(DeviceGate.MAX_WAITS, gate.waits)
    }

    @Test
    fun theBudgetBracketRunsExactlyOncePerWait() = runBlocking {
        // The loop pauses its budget inside these brackets; a bracket that runs twice would subtract the same time
        // twice and quietly hand the run a longer budget than it was given.
        val time = Time()
        var paused = false
        var pauses = 0
        var unpauses = 0
        var polls = 0
        val gate = DeviceGate(
            locked = MutableStateFlow(true),
            refresh = { polls < 1 },
            onWaitStart = { paused = true; pauses++ },
            onWaitEnd = { paused = false; unpauses++ },
            clock = { time.now },
            sleep = { ms -> time.now += ms; polls++ },
        )
        assertTrue(gate.awaitUsable())
        assertEquals(1, pauses)
        assertEquals(1, unpauses)
        assertFalse(paused)
    }

    @Test
    fun aThrowingPlatformReadFallsBackToTheFlowsLastValueInsteadOfCrashing() {
        val gate = DeviceGate(
            locked = MutableStateFlow(false),
            refresh = { error("platform went away") },
        )
        assertFalse("a failed read means 'usable' only if the flow says so", gate.blocked())
    }
}
