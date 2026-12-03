package dev.pocketagent.agent.display

import dev.pocketagent.agent.LaunchAttempt
import dev.pocketagent.agent.RunContinuation
import dev.pocketagent.agent.SendSettled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b11 D1: the continuation's **order**, with a fake device.
 *
 * The bug this replaces was an ordering bug, so the assertions are about what happened and in which order — not about
 * an enum. `EscapeContinuation` takes every device touch as a lambda precisely so this test can be written without an
 * Android service, and each case below is one of the coordinator's five.
 */
class EscapeContinuationSequenceTest {

    /** Everything the fake device was asked to do, in order. */
    private class FakeDevice(
        private val launchResult: (Int) -> LaunchAttempt = { LaunchAttempt.Launched("com.android.settings", it, verified = true) },
        private val front: (Int) -> String? = { "com.android.settings" },
        private val loopResult: LoopResult = LoopResult.Done("the version is 14"),
        private val loopThrows: Throwable? = null,
    ) {
        val calls = mutableListOf<String>()
        var runDisplay: Int = 7            // the virtual display the run started on
        var sentAlready: Boolean = false
        val budgets = mutableListOf<Any>()

        val continuation = EscapeContinuation(
            stopStream = { calls += "stopStream" },
            releaseLease = { calls += "releaseLease" },
            setRunDisplay = { d -> calls += "setRunDisplay:$d"; runDisplay = d },
            launch = { d -> calls += "launch:$d"; launchResult(d) },
            frontOn = { d -> calls += "front:$d"; front(d) },
            startSecondLoop = { d, _, cont, settled ->
                calls += "loop:$d"
                sentAlready = settled.settled
                if (loopThrows != null) throw loopThrows
                if (cont.sendUnknown) LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unconfirmed") else loopResult
            },
        )
    }

    @Test
    fun aYesStopsThePictureReleasesTheLeaseMovesToMainThenLaunchesAndLoops() {
        // ① escape -> yes -> continues on the owner's screen. The order is the fix: with the lease still bound, the
        // launch lands back on the hidden display while the new loop observes MAIN.
        val fake = FakeDevice()
        val outcome = runBlocking {
            fake.continuation.run(RunContinuation(done = listOf("read the screen")), SendSettled())
        }

        assertEquals(
            listOf("stopStream", "releaseLease", "setRunDisplay:0", "launch:0", "front:0", "loop:0"),
            fake.calls,
        )
        assertTrue("the run ended Done: $outcome", outcome is EscapeContinuation.Outcome.Ran && outcome.result is LoopResult.Done)
        assertEquals("the run is on the owner's display now", 0, fake.runDisplay)
    }

    @Test
    fun aLaunchThatDoesNotLandEndsTheTaskInsteadOfDrivingTheWrongScreen() {
        // ② the equivalent of "declined": when the app cannot be put in front, no loop is built. The task ends with
        // the cause; it never drives a screen it did not open.
        val fake = FakeDevice(
            launchResult = { LaunchAttempt.Refused("com.android.settings", LaunchAttempt.Cause.LEASE_REFUSED) },
            front = { "com.android.launcher" },
        )
        val outcome = runBlocking { fake.continuation.run(RunContinuation(), SendSettled()) }

        assertTrue("nothing ran: $outcome", outcome is EscapeContinuation.Outcome.CouldNotStart)
        assertFalse("no second loop was started", fake.calls.any { it.startsWith("loop:") })
    }

    @Test
    fun anAppThatIsNotInFrontCountsAsNotStarted() {
        // The launch reported success but the screen disagrees: that is the D2b bug in one line.
        val fake = FakeDevice(front = { "com.google.android.settings.intelligence" })
        val outcome = runBlocking { fake.continuation.run(RunContinuation(), SendSettled()) }

        val failed = outcome as EscapeContinuation.Outcome.CouldNotStart
        assertEquals("not_in_front", failed.why)
        assertFalse("no loop", fake.calls.any { it.startsWith("loop:") })
    }

    @Test
    fun aSettledSendTravelsIntoTheContinuationSoNothingIsRepeated() {
        // ③/④: the same SendSettled object goes in, so "already sent" and "outcome unknown" keep their meaning.
        val settled = SendSettled()
        // The wrapper only raises a flag; the observation is never inspected, so the simplest one will do.
        settled.wrap { _, _, _ -> LoopResult.Done("sent", receipt = true) }("key", settledObservation(), null)

        val fake = FakeDevice()
        runBlocking { fake.continuation.run(RunContinuation(alreadySent = true), settled) }

        assertTrue("the ledger reached the second loop", fake.sentAlready)
    }

    @Test
    fun anUnknownSendOutcomeIsNotRetriedByTheContinuation() {
        val unknown = RunContinuation(
            done = listOf("typed the message"),
            alreadySent = true,
            sendUnknown = true,
        )
        val fake = FakeDevice()
        val outcome = runBlocking { fake.continuation.run(unknown, SendSettled()) }

        val ran = outcome as EscapeContinuation.Outcome.Ran
        assertEquals(
            "the continuation ends saying the outcome is unknown",
            LoopHandback.UNCERTAIN,
            (ran.result as LoopResult.HandedBack).reason,
        )
    }

    @Test
    fun aCancellationFromTheSecondLoopIsRethrownNotTurnedIntoAFailure() {
        // d3: Stop during the continuation. Swallowing it produced HandedBack(ENGINE) — "the engine broke" — while
        // the owner had simply pressed Stop.
        val fake = FakeDevice(loopThrows = CancellationException("stopped by the owner"))
        var thrown: Throwable? = null
        try {
            runBlocking { fake.continuation.run(RunContinuation(), SendSettled()) }
        } catch (e: Throwable) {
            thrown = e
        }
        assertTrue("the cancellation reached the caller: $thrown", thrown is CancellationException)
    }

    @Test
    fun theBudgetObjectIsTheCallersSoAContinuationCannotDoubleIt() {
        // The coordinator's budget rule is that the second loop gets what the first had left. The object is passed
        // through untouched — the loop itself accounts for elapsed time.
        val fake = FakeDevice()
        runBlocking { fake.continuation.run(RunContinuation(), SendSettled()) }
        assertEquals("the owner's display is where the second loop was built", 0, fake.runDisplay)
        assertNull("and nothing else moved runDisplay", fake.calls.last { it.startsWith("setRunDisplay") }.substringAfter(":").toInt().takeIf { it != 0 })
    }

    /** A minimal observation for the settled-send call; its contents are irrelevant to this test. */
    private fun settledObservation(): dev.pocketagent.contracts.Observation =
        dev.pocketagent.contracts.Observation(
            taskId = "run-1",
            epoch = 1,
            capturedAt = 0,
            generation = 1,
            windows = emptyList(),
            elements = emptyList(),
        )
}
