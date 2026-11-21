package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PAIR-FGS: a wait that ends without a code is not a failure, and it is retryable.
 *
 * The device symptom was an ANR; the state-machine half of the fix is what the owner actually reads. When our own
 * window runs out (or the system stops the service before they finish typing), the honest report is:
 *
 *  - **no pairing in flight any more**, so the page offers "start pairing" again instead of a button that does
 *    nothing;
 *  - **Unpaired** (when there is no key) — a state they can retry from, not a `Failed`;
 *  - **a sentence about the wait**, not about a code they never typed.
 *
 * And when a key *is* on disk, the same ending must not claim the link is gone: an expired pairing attempt says
 * nothing about an existing link.
 */
class PairingWaitExpiryTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-wait").toFile()
    private val keyFile: File get() = File(tmp, "pair-key.pem")

    private class Recorder {
        val notices = mutableListOf<PairingNotice>()
        var stops = 0
    }

    private fun link(r: Recorder, keyOnDisk: Boolean = false): PairingWirelessDebugging {
        if (keyOnDisk) keyFile.writeText("PRIVATE KEY")
        return PairingWirelessDebugging(
            pairingDir = { tmp.absolutePath },
            pairer = { _, _, _, _ -> error("no code is typed in these cases") },
            arm = { true },
            startPairingService = {},
            stopPairingService = { r.stops++ },
            background = { block -> block() },
            pairingKeyFile = { keyFile },
            clearProof = {},
            notice = { r.notices += it },
        )
    }

    @Test
    fun anExpiredWaitGoesBackToUnpairedAndSaysWhy() {
        val r = Recorder()
        val subject = link(r)
        subject.beginPairing()
        assertEquals(DebugConnectionState.Pairing, subject.state.value)

        subject.onWaitExpired()

        assertEquals(
            "an expired wait is a state the owner can retry from",
            DebugConnectionState.Unpaired,
            subject.state.value,
        )
        assertEquals("the service must be told to stop", 1, r.stops)
        assertTrue(
            "and the sentence is about the wait, not about a code: ${r.notices}",
            r.notices.contains(PairingNotice.WaitExpired),
        )
        assertFalse(
            "an expired wait must not be reported as a wrong code or a dead port",
            r.notices.any { it is PairingNotice.Failed },
        )
    }

    @Test
    fun anExpiredWaitWithAKeyOnDiskDoesNotClaimTheLinkIsGone() {
        // Nothing was attempted, so the existing pairing is exactly as it was: Disconnected(LINK_FAILED) is that
        // truth, Unpaired would be a lie that makes the page show the wrong button.
        val r = Recorder()
        val subject = link(r, keyOnDisk = true)
        subject.beginPairing()
        subject.onWaitExpired()
        assertEquals(
            DebugDisconnectReason.LINK_FAILED,
            (subject.state.value as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun expiringAnAttemptThatIsNotRunningIsANoOp() {
        // The timer and the code reply can race; a late expiry must not knock a live attempt out of Pairing.
        val r = Recorder()
        val subject = link(r)
        subject.onWaitExpired()
        assertTrue("nothing was in flight", r.notices.isEmpty())
        assertEquals("and nothing was stopped", 0, r.stops)
    }

    @Test
    fun expiringAfterASuccessfulPairingLeavesItAlone() {
        // The device's own class of bug (PairingStateHonestyTest): a late signal must not overwrite a good outcome
        // with a failure sentence.
        val r = Recorder()
        val subject = link(r, keyOnDisk = true)
        subject.beginPairing()
        subject.finishPairing(40000, dev.pocketagent.m0c.display.pairing.Pairing.Result(true, "ok"))
        val afterSuccess = subject.state.value
        subject.onWaitExpired()
        assertEquals("a finished pairing is not expired afterwards", afterSuccess, subject.state.value)
    }

    @Test
    fun anExpiredWaitCanBeStartedAgain() {
        // The bug this pins: `beginPairing()` bails out when a pairing is already in flight, so a wait that
        // expired without clearing that flag leaves the page showing "pairing…" over a button that does nothing
        // for ever — the same dead end as the ANR, only quieter. Expiring must leave the state startable.
        val r = Recorder()
        val subject = link(r)
        subject.beginPairing()
        subject.onWaitExpired()
        subject.beginPairing()
        assertEquals("a second attempt must actually start", DebugConnectionState.Pairing, subject.state.value)
    }

    @Test
    fun cancelAndExpiryReadDifferently() {
        // Both end the wait; only one is the owner's own doing, and the sentences must differ or the owner cannot
        // tell whether they did something wrong.
        val cancelled = Recorder()
        link(cancelled).apply { beginPairing(); cancelPairing() }
        val expired = Recorder()
        link(expired).apply { beginPairing(); onWaitExpired() }
        assertTrue(cancelled.notices.contains(PairingNotice.Cancelled))
        assertTrue(expired.notices.contains(PairingNotice.WaitExpired))
        assertTrue(
            "the two endings must not share a notice",
            cancelled.notices.filterIsInstance<PairingNotice.WaitExpired>().isEmpty() &&
                expired.notices.filterIsInstance<PairingNotice.Cancelled>().isEmpty(),
        )
    }
}
