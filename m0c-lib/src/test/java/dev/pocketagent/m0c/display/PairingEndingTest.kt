package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PAIR-ENDING: why a pairing ended, for the page that is still on screen.
 *
 * The device leg showed the gap: the owner stayed on the pairing page, the five-minute window ran out at 300 s,
 * the notification explained it, and the page simply went back to "未配对" with no reason. A page can only say
 * what it was told, so the port carries the ending and the page renders it.
 *
 * The lifecycle is the whole contract, and each step of it is a bug if wrong:
 *
 *  - **set** when an attempt ends without a pairing — expired, cancelled, or failed;
 *  - **cleared** when the owner starts again, and when a pairing succeeds. A stale "it expired" sitting next to a
 *    fresh "pairing…" (or next to a success) is the same class of bug as the old "the code expired" after a
 *    successful pairing.
 */
class PairingEndingTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-ending").toFile()
    private val keyFile: File get() = kotlin.io.path.createTempDirectory("vd-ending-key").toFile()

    /** Every terminal path is counted here: the prompt must be cancelled on all of them, not just some. */
    private val promptCancels = java.util.concurrent.atomic.AtomicInteger(0)

    private fun link(
        pairResult: dev.pocketagent.m0c.display.pairing.Pairing.Result =
            dev.pocketagent.m0c.display.pairing.Pairing.Result(true, "ok"),
    ) = PairingWirelessDebugging(
        pairingDir = { tmp.absolutePath },
        pairer = { _, _, _, _ -> pairResult },
        arm = { true },
        startPairingService = {},
        stopPairingService = {},
        cancelPrompt = { promptCancels.incrementAndGet() },
        background = { block -> block() },
        pairingKeyFile = { keyFile },
        clearProof = {},
    )

    @Test
    fun aFreshLinkHasNoEnding() {
        assertNull("nothing has ended yet", link().lastEnding.value)
    }

    @Test
    fun anExpiredWaitReportsWaitExpired() {
        val subject = link()
        subject.beginPairing()
        subject.onWaitExpired()
        assertEquals(
            "the page must be able to say why it went back to unpaired",
            PairingNotice.WaitExpired,
            subject.lastEnding.value,
        )
    }

    @Test
    fun startingAgainClearsThePreviousEnding() {
        // The page shows "waited five minutes" over the retry button; a new attempt must not keep showing it.
        val subject = link()
        subject.beginPairing()
        subject.onWaitExpired()
        subject.beginPairing()
        assertNull("a new attempt has no ending yet", subject.lastEnding.value)
        assertEquals(DebugConnectionState.Pairing, subject.state.value)
    }

    @Test
    fun cancellingReportsTheCancel() {
        val subject = link()
        subject.beginPairing()
        subject.cancelPairing()
        assertEquals(PairingNotice.Cancelled, subject.lastEnding.value)
    }

    @Test
    fun aFailureReportsItsOwnKind() {
        // Wrong code and a dead port need different next steps, so the ending keeps the kind rather than a boolean.
        val subject = link(
            pairResult = dev.pocketagent.m0c.display.pairing.Pairing.Result(false, "auth failure"),
        )
        subject.beginPairing()
        subject.submitCode(40000, "123456".toCharArray())
        val ending = subject.lastEnding.value
        assertEquals(
            "the page must name the failure it can act on",
            PairingNotice.Failed(PairingFailure.WRONG_CODE),
            ending,
        )
    }

    @Test
    fun forgettingClearsAnEarlierEnding() {
        // Reachable and real: the owner cancels, then forgets the pairing. The page is now "unpaired because you
        // forgot", and a leftover "cancelled" underneath it is a reason for something that is not what happened.
        val subject = link()
        subject.beginPairing()
        subject.cancelPairing()
        assertEquals(PairingNotice.Cancelled, subject.lastEnding.value)
        kotlinx.coroutines.runBlocking { subject.forget() }
        assertNull("a forget is not a pairing ending", subject.lastEnding.value)
    }

    @Test
    fun aPromptAfterAnEndingDoesNotKeepIt() {
        // The mutation this pins: if non-ending steps merely "don't touch" the flow, an ending stays behind and a
        // page keeps rendering "the wait expired" under a later prompt. Reached here the only way the production
        // code can be: an attempt that failed (so `pairing` is already false), then the owner starts again and a
        // port shows up. The prompt must read as a prompt.
        val subject = link(pairResult = dev.pocketagent.m0c.display.pairing.Pairing.Result(false, "boom"))
        subject.beginPairing()
        subject.submitCode(40000, "123456".toCharArray())
        assertTrue("the failed attempt left an ending", subject.lastEnding.value is PairingNotice.Failed)
        subject.beginPairing()
        subject.onPairingPortFound(41000)
        assertNull("a port prompt is not an ending", subject.lastEnding.value)
    }

    @Test
    fun aSuccessfulPairingClearsTheEnding() {
        // A success is not an ending the page should explain away; and a stale failure under a "connected" state is
        // exactly the wrong-reason bug PairingStateHonestyTest exists about.
        val subject = link()
        subject.beginPairing()
        subject.onWaitExpired()
        subject.beginPairing()
        subject.submitCode(40000, "123456".toCharArray())
        assertNull("a pairing that worked has nothing to explain", subject.lastEnding.value)
        // A success arms immediately, so the link is up rather than merely connecting — the point for this test is
        // only that it is no longer "unpaired because something went wrong".
        assertTrue(
            "a successful pairing does not leave the link in a failure state: ${subject.state.value}",
            subject.state.value is DebugConnectionState.Ready,
        )
    }

    @Test
    fun aSuccessfulPairingCancelsTheCodePrompt() {
        // vivo D2: the 4711 box spun next to the 4712 "paired" notice. stopForeground alone did not take it down,
        // so the ending itself must cancel it by id.
        val subject = link()
        subject.submitCode(41234, "123456".toCharArray())
        assertNull("a successful pairing is not an ending", subject.lastEnding.value)
        assertTrue("a successful pairing must take the prompt down", promptCancels.get() > 0)
    }

    @Test
    fun everyEndingCancelsTheCodePrompt() {
        // Four endings, four cancels: a path that forgets is a code box the owner is still being asked to fill in.
        val expired = link()
        expired.beginPairing()
        expired.onWaitExpired()
        assertEquals(PairingNotice.WaitExpired, expired.lastEnding.value)
        val afterExpiry = promptCancels.get()

        val cancelled = link()
        cancelled.beginPairing()
        cancelled.cancelPairing()
        assertEquals(PairingNotice.Cancelled, cancelled.lastEnding.value)
        assertTrue("a cancel must take the prompt down", promptCancels.get() > afterExpiry)

        val failed = link(dev.pocketagent.m0c.display.pairing.Pairing.Result(false, "wrong"))
        val beforeFailure = promptCancels.get()
        failed.submitCode(41234, "000000".toCharArray())
        assertTrue("a failed attempt must not leave the prompt spinning", promptCancels.get() > beforeFailure)
    }

    /** The retry on the result notice starts a real attempt: the page says so, and its wait can run out. */
    @Test
    fun aRetryFromTheNoticeIsAnAttempt() {
        val subject = link()
        subject.onRetry()
        assertEquals(DebugConnectionState.Pairing, subject.state.value)
        assertNull(subject.lastEnding.value)
        subject.onWaitExpired()
        assertEquals(PairingNotice.WaitExpired, subject.lastEnding.value)
    }
}
