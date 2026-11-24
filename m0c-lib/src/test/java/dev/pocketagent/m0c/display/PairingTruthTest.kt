package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.Pairing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F10/F14: "paired" must be something the app proved, not something it assumed.
 *
 * The device report: a wrong pairing code was typed, the app showed success, and the status bar showed it was not
 * paired. The causes are covered one per test — a dead transport answering "yes" because its object was non-null, a
 * failure classified by words instead of by exception type, and a disconnect that left a stale state in place.
 */
class PairingTruthTest {

    private fun link(
        armResult: Boolean = true,
        keyOnDisk: Boolean = true,
        pairResult: Pairing.Result = Pairing.Result(true, "ok"),
        armCalls: MutableList<Boolean> = mutableListOf(),
    ) = PairingWirelessDebugging(
        pairingDir = { null },
        pairer = { _, _, _, _ -> pairResult },
        arm = { armCalls += armResult; armResult },
        startPairingService = {},
        stopPairingService = {},
        cancelPrompt = {},
        background = { block -> block() },
        pairingKeyFile = { if (keyOnDisk) java.io.File.createTempFile("pair", ".pem").apply { writeText("k") } else null },
        clearProof = {},
    )

    @Test
    fun aWrongCodeIsClassifiedByItsExceptionTypeNotByItsWords() {
        // F14: `AEADBadTagException` is the encrypted peer-info step rejecting the key the code produced. Its message
        // is "null" on Android, so a text rule had nothing to read; the type carries the meaning.
        val result = Pairing.Result(
            ok = false,
            detail = "AEADBadTagException: null",
            failure = javax.crypto.AEADBadTagException(),
        )
        assertEquals("paired state helper", PairingFailure.WRONG_CODE, classify(result))
    }

    @Test
    fun aWrappedAuthenticationFailureIsStillAWrongCode() {
        // SSL layers wrap their causes; the type that matters can be one level down.
        val wrapped = java.io.IOException("handshake", javax.crypto.AEADBadTagException())
        assertEquals(
            PairingFailure.WRONG_CODE,
            classify(Pairing.Result(false, "IOException: handshake", wrapped)),
        )
    }

    @Test
    fun anUnreachablePortIsNotAWrongCode() {
        assertEquals(
            PairingFailure.NO_PORT,
            classify(Pairing.Result(false, "ConnectException: refused", java.net.ConnectException("refused"))),
        )
        assertEquals(
            PairingFailure.NO_PORT,
            classify(Pairing.Result(false, "SocketTimeoutException: timeout", java.net.SocketTimeoutException())),
        )
    }

    @Test
    fun anUnrelatedFailureIsOther() {
        assertEquals(
            PairingFailure.OTHER,
            classify(Pairing.Result(false, "IllegalStateException: no identity", IllegalStateException("no"))),
        )
    }

    @Test
    fun aStringOnlyResultStillClassifies() {
        // The handshake reports some reasons as a bare string (no exception to inspect); that path must not regress.
        assertEquals(
            PairingFailure.WRONG_CODE,
            classify(Pairing.Result(false, "配对码被拒绝")),
        )
        assertEquals(PairingFailure.NO_PORT, classify(Pairing.Result(false, "ConnectException: refused")))
    }

    @Test
    fun theSharedClassifierIsTheOneTheStateMachineUses() {
        // The test above drives an internal function; this asserts the public path reaches the same verdict, so a
        // future change cannot keep the helper green while the product classifies differently.
        val subject = link(pairResult = Pairing.Result(false, "x", javax.crypto.AEADBadTagException()))
        subject.submitCode(41234, "000000".toCharArray())
        assertEquals(
            PairingFailure.WRONG_CODE,
            (subject.lastEnding.value as PairingNotice.Failed).reason,
        )
        assertTrue("a failed attempt must not leave the link Ready", subject.state.value !is DebugConnectionState.Ready)
    }

    @Test
    fun aWrongCodeWithNoPairingEverEndsUnpaired() {
        // F14: never paired, wrong code -> Unpaired, not a "failed attempt" state that looks like a link.
        val subject = link(pairResult = Pairing.Result(false, "x", javax.crypto.AEADBadTagException()), keyOnDisk = false)
        subject.submitCode(41234, "111111".toCharArray())
        assertEquals(DebugConnectionState.Unpaired, subject.state.value)
    }

    @Test
    fun aWrongCodeWithAnExistingPairingKeepsTheLastTruthWithoutClaimingReady() {
        val subject = link(pairResult = Pairing.Result(false, "x", javax.crypto.AEADBadTagException()), keyOnDisk = true)
        subject.submitCode(41234, "111111".toCharArray())
        assertFalse("a failed pairing is never Ready", subject.state.value is DebugConnectionState.Ready)
        assertTrue(
            "and it says paired-but-not-linked rather than inventing a failure",
            subject.state.value is DebugConnectionState.Disconnected,
        )
    }

    @Test
    fun aSuccessfulHandshakeSaysPairedAndOnlyASuccessfulArmSaysConnected() {
        // F10: two notices, in that order. SPAKE2 success is the code being accepted; the arm proves the shell.
        val armCalls = mutableListOf<Boolean>()
        val subject = link(armResult = true, armCalls = armCalls)
        val notices = mutableListOf<PairingNotice>()
        subject.onNotice { notices += it }
        subject.submitCode(41234, "123456".toCharArray()) // the injected background runs inline
        val pairedAt = notices.indexOf(PairingNotice.Paired)
        val connectedAt = notices.indexOf(PairingNotice.Connected)
        assertTrue("the handshake result is announced: $notices", pairedAt >= 0)
        assertTrue("the link is announced only after an arm: $notices", connectedAt > pairedAt)
        assertTrue("and the arm really ran", armCalls.isNotEmpty())
        assertTrue(subject.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun aFailedArmNeverSaysConnected() {
        // The pairing stands, the shell does not: the owner must not read "connected" for a link that does not answer.
        val subject = link(armResult = false)
        val notices = mutableListOf<PairingNotice>()
        subject.onNotice { notices += it }
        subject.submitCode(41234, "123456".toCharArray())
        assertTrue("the code was accepted", notices.contains(PairingNotice.Paired))
        assertFalse("but nothing answered", notices.contains(PairingNotice.Connected))
        assertTrue(subject.state.value is DebugConnectionState.Disconnected)
    }

    @Test
    fun forgetNeverLeavesAReadyState() {
        val subject = link(armResult = true)
        val notices = mutableListOf<PairingNotice>()
        subject.onNotice { notices += it }
        subject.armAndPublish()
        assertTrue(subject.state.value is DebugConnectionState.Ready)
        kotlinx.coroutines.runBlocking { subject.forget() }
        assertEquals(DebugConnectionState.Unpaired, subject.state.value)
        // Forgotten is not an "ending" (nothing failed or expired), so it is asserted where it is published.
        assertTrue("the forget was announced", notices.contains(PairingNotice.Forgotten))
    }

    @Test
    fun losingTheNetworkMovesALinkedStateToDisconnected() {
        // F10 review: "断 WLAN 后状态变 Disconnected". A link that was up has lost something; the page must say so.
        val subject = link(armResult = true)
        subject.armAndPublish()
        subject.onDisconnected(DebugDisconnectReason.NETWORK_LOST)
        assertEquals(
            DebugDisconnectReason.NETWORK_LOST,
            (subject.state.value as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun aLinkThatWasNeverUpDoesNotInventADisconnect() {
        // ... while a pairing that never linked has lost nothing, and saying "the network dropped" would be a lie.
        val subject = link(armResult = false)
        subject.onDisconnected(DebugDisconnectReason.NETWORK_LOST)
        assertFalse(subject.state.value is DebugConnectionState.Ready)
        assertTrue(subject.state.value is DebugConnectionState.Disconnected)
    }

    /** `classify` is internal to the module; the tests live beside it and call it through this alias. */
    private fun classify(result: Pairing.Result): PairingFailure = subjectForClassify().classify(result)

    /** A link with nothing that needs a device, used only to reach the classifier. */
    private fun subjectForClassify(): PairingWirelessDebugging = link()

    /** The link's notice sink, which `PairingWirelessDebugging` exposes for the service. */
    private fun PairingWirelessDebugging.onNotice(collect: (PairingNotice) -> Unit) {
        // The state machine already reports through `notice`; the service that receives it is what the production
        // wiring binds. The test can read the same stream through this seam, which the class documents as its one
        // reporting point.
        observeNotices(collect)
    }
}
