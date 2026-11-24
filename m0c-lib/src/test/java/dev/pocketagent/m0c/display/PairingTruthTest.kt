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
        // This fixture's "existing pairing" is a bare key with no proof marker — the legacy shape — so the link
        // reports "paired, not linked". A key minted by an unproven attempt says Unpaired instead; that distinction
        // is pinned by anIdentityMintedByAnAttemptNeverCountsAsPaired below.
        val subject = link(pairResult = Pairing.Result(false, "x", javax.crypto.AEADBadTagException()), keyOnDisk = true)
        subject.submitCode(41234, "111111".toCharArray())
        assertFalse("a failed pairing is never Ready", subject.state.value is DebugConnectionState.Ready)
        assertEquals(PairingFailure.WRONG_CODE, (subject.lastEnding.value as PairingNotice.Failed).reason)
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
        assertTrue("and that is said last, so the code's success does not stand as the end",
            notices.indexOf(PairingNotice.NotConnected) > notices.indexOf(PairingNotice.Paired))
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
        // This fixture has no pairing at all, so it stays Unpaired; with a real pairing the honest state is
        // "paired, not linked", which is what lastLinkedState names.
        val subject = link(armResult = false, keyOnDisk = false)
        subject.onDisconnected(DebugDisconnectReason.NETWORK_LOST)
        assertFalse(subject.state.value is DebugConnectionState.Ready)
        assertFalse(
            "an unpaired install does not suddenly report a dropped network",
            subject.state.value == DebugConnectionState.Disconnected(DebugDisconnectReason.NETWORK_LOST),
        )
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

    // ---- F10 end to end: the state machine, over a real directory -------------------------------------------

    /** A real directory: `hasPairingKey` is a question about files, so a fake would test nothing. */
    private fun realDir(): java.io.File = kotlin.io.path.createTempDirectory("pair-truth").toFile()

    private fun stateful(
        dir: java.io.File,
        pairResult: Pairing.Result,
        armResult: Boolean = true,
        clearProof: () -> Unit = {},
    ) = PairingWirelessDebugging(
        pairingDir = { dir.absolutePath },
        // The production pairer writes the identity before the handshake (Pairing.pair does); mimic that here so the
        // test covers the real ordering that made "a key exists" look like "paired".
        pairer = { _, _, _, storeDir ->
            java.io.File(storeDir ?: dir.absolutePath).apply { mkdirs() }
                .resolve("pair-key.pem").writeText("-----BEGIN PRIVATE KEY-----\nfake\n-----END PRIVATE KEY-----\n")
            if (storeDir == null) java.io.File(dir, "pair-key.pem").writeText("k")
            java.io.File(dir, "pair-unproven").writeText("1")
            pairResult
        },
        arm = { armResult },
        startPairingService = {},
        stopPairingService = {},
        cancelPrompt = {},
        background = { block -> block() },
        pairingKeyFile = { java.io.File(dir, "pair-key.pem").takeIf { it.isFile } },
        clearProof = clearProof,
    )

    @Test
    fun aFreshInstallWithAWrongCodeIsNotPaired() {
        // F10: the identity key is written before the handshake, so "the file exists" must not answer this.
        val dir = realDir()
        val subject = stateful(dir, Pairing.Result(false, "x", javax.crypto.AEADBadTagException()))
        subject.submitCode(41234, "000000".toCharArray())
        assertTrue("a key was written by the attempt", java.io.File(dir, "pair-key.pem").isFile)
        assertFalse("but nothing was paired", subject.hasPairingKey())
        assertEquals(DebugConnectionState.Unpaired, subject.state.value)
    }

    @Test
    fun aSuccessfulCodeIsPairedAndASubsequentWrongCodeDoesNotUndoIt() {
        val dir = realDir()
        val good = stateful(dir, Pairing.Result(true, "ok"))
        good.submitCode(41234, "123456".toCharArray())
        assertTrue("the handshake is the evidence", good.hasPairingKey())
        assertTrue(good.state.value is DebugConnectionState.Ready)

        // Same directory, a later attempt with a wrong code: the old pairing still stands, and the sentence is
        // "wrong code", never success.
        val bad = stateful(dir, Pairing.Result(false, "x", javax.crypto.AEADBadTagException()))
        bad.submitCode(41234, "999999".toCharArray())
        assertTrue("the old key is still the pairing", bad.hasPairingKey())
        assertEquals(PairingFailure.WRONG_CODE, (bad.lastEnding.value as PairingNotice.Failed).reason)
        assertFalse("and it is not Ready", bad.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun anIdentityMintedByAnAttemptNeverCountsAsPaired() {
        // The exact hole: an unproven identity exists but no handshake ran.
        val dir = realDir()
        java.io.File(dir, "pair-key.pem").writeText("k")
        java.io.File(dir, "pair-unproven").writeText("1")
        val subject = stateful(dir, Pairing.Result(false, "x"))
        assertFalse(subject.hasPairingKey())
    }

    @Test
    fun aLegacyPairingWithoutMarkersStillCounts() {
        // An owner who paired with an older build has a key and no markers; asking them to pair again would be a
        // regression, so the first successful arm writes the proof instead.
        val dir = realDir()
        java.io.File(dir, "pair-key.pem").writeText("k")
        val subject = stateful(dir, Pairing.Result(true, "ok"))
        assertTrue("a bare legacy key is a pairing", subject.hasPairingKey())
        subject.armAndPublish()
        assertTrue(
            "and a successful arm records it for the newer checks",
            java.io.File(dir, "pair-ok.txt").isFile,
        )
    }

    // ---- F10 / forget: no shell may outlive the pairing it was built on --------------------------------

    @Test
    fun forgetDropsTheProofAndThePairing() {
        val dir = realDir()
        var proofDropped = 0
        val subject = stateful(dir, Pairing.Result(true, "ok"), clearProof = { proofDropped++ })
        subject.submitCode(41234, "123456".toCharArray())
        assertTrue(subject.hasPairingKey())
        kotlinx.coroutines.runBlocking { subject.forget() }
        assertEquals("the proof was dropped", 1, proofDropped)
        assertFalse("no key", subject.hasPairingKey())
        assertFalse("no marker either", java.io.File(dir, "pair-ok.txt").exists())
        assertEquals(DebugConnectionState.Unpaired, subject.state.value)
    }

    @Test
    fun armAfterForgetDoesNotReuseTheOldShell() {
        // A forgot pairing's shell must not answer true: `arm` here is the service call, which is false once the
        // transport was cleared, and the link must say so rather than Ready.
        val dir = realDir()
        var shellInstalled = true
        val subject = PairingWirelessDebugging(
            pairingDir = { dir.absolutePath },
            pairer = { _, _, _, _ -> Pairing.Result(true, "ok") },
            arm = { shellInstalled },
            startPairingService = {},
            stopPairingService = {},
            cancelPrompt = {},
            background = { block -> block() },
            pairingKeyFile = { java.io.File(dir, "pair-key.pem").takeIf { it.isFile } },
            clearProof = { shellInstalled = false },
        )
        java.io.File(dir, "pair-key.pem").writeText("k")
        java.io.File(dir, "pair-ok.txt").writeText("ok")
        kotlinx.coroutines.runBlocking { subject.forget() }
        assertFalse("the shell went with the pairing", shellInstalled)
        subject.armAndPublish()
        assertFalse(subject.state.value is DebugConnectionState.Ready)
    }
}
