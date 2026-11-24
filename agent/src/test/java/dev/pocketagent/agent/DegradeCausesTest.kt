package dev.pocketagent.agent

import dev.pocketagent.m0c.display.TaskDisplayRefusal
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F13 (VIVO-FINDINGS-1123PM): a dropped link is not a pairing that never happened.
 *
 * The device card said "the hidden screen was disconnected" for a phone that had simply turned Wi-Fi off — and the
 * owner's next step for the two is different. Every pair of (refusal, live connection state) is pinned here, because
 * the mapping is the whole bug.
 */
class DegradeCausesTest {

    @Test
    fun noTransportWithNoPairingIsAPairingProblem() {
        assertEquals(
            DegradeCause.NOT_PAIRED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.NO_TRANSPORT, ScreenReadiness.NotPaired),
        )
    }

    @Test
    fun noTransportOnAPairedPhoneIsADroppedLink() {
        // The measured symptom: Wi-Fi off, transport says DISCONNECTED, the card said "not paired".
        assertEquals(
            DegradeCause.DISCONNECTED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.NO_TRANSPORT, ScreenReadiness.Disconnected),
        )
        // An attempt in flight and a failed channel are the same answer: there is a pairing, the shell is not here.
        assertEquals(
            DegradeCause.DISCONNECTED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.NO_TRANSPORT, ScreenReadiness.Ready),
        )
        assertEquals(
            DegradeCause.DISCONNECTED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.NO_TRANSPORT, ScreenReadiness.Failed),
        )
    }

    @Test
    fun aDisplayThatFailedBehindAWorkingShellIsNeverAPairingProblem() {
        // Even on a phone that is not paired, "the shell worked and the display did not" is a creation failure.
        assertEquals(
            DegradeCause.CREATE_FAILED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.DISPLAY_FAILED, ScreenReadiness.Ready),
        )
        assertEquals(
            DegradeCause.CREATE_FAILED,
            DegradeCauses.forRefusal(TaskDisplayRefusal.DISPLAY_FAILED, ScreenReadiness.NotPaired),
        )
    }

    @Test
    fun onlyNotPairedReadsAsNotPaired() {
        // Exhaustive over both refusals × every readiness value: exactly one combination means "pair it".
        val notPaired = ScreenReadiness.entries.flatMap { readiness ->
            TaskDisplayRefusal.entries.map { refusal -> refusal to readiness }
        }.filter { (refusal, readiness) ->
            DegradeCauses.forRefusal(refusal, readiness) == DegradeCause.NOT_PAIRED
        }
        assertEquals(
            listOf(TaskDisplayRefusal.NO_TRANSPORT to ScreenReadiness.NotPaired),
            notPaired,
        )
    }
}
