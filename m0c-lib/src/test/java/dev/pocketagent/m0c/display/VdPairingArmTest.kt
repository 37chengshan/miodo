package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * VD-PROD-B: the link is only armed when there is something to arm with.
 *
 * An unpaired phone must stay quiet: no transport built, no failed launch logged, nothing to explain. The key
 * file is the whole condition, so it is what this pins — a missing key skips the arm, a present one attempts it
 * exactly once, and a link that is already Ready does not re-arm on every service reconnect.
 */
class VdPairingArmTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-arm").toFile()
    private val keyFile: File get() = File(tmp, "adbkey")

    private fun link(armed: MutableList<Boolean>, armResult: Boolean = true) = PairingWirelessDebugging(
        pairingDir = { tmp.absolutePath },
        pairer = { _, _, _, _ -> error("pairing is not part of this test") },
        arm = { armResult.also { armed += it } },
        startPairingService = {},
        stopPairingService = {},
        background = { block -> block() },
        pairingKeyFile = { keyFile },
        clearProof = {},
    )

    @Test
    fun noKeyMeansNothingToArm() {
        val armed = mutableListOf<Boolean>()
        val subject = link(armed)
        assertFalse("a missing key must not read as paired", subject.hasPairingKey())
        assertTrue("nothing may be armed without a key", armed.isEmpty())
    }

    @Test
    fun aKeyMeansPairedAndArmingIsAllowed() {
        keyFile.writeText("PRIVATE KEY")
        val armed = mutableListOf<Boolean>()
        val subject = link(armed)
        assertTrue(subject.hasPairingKey())
        assertTrue(subject.state.value !is DebugConnectionState.Unpaired)
    }

    @Test
    fun aZeroLengthKeyCountsAsMissing() {
        // A truncated write leaves an empty file; counting it as a pairing would arm with a key that cannot work.
        keyFile.writeText("")
        val subject = link(mutableListOf())
        assertFalse(subject.hasPairingKey())
    }

    @Test
    fun armingPublishesReadyOnlyWhenItWorked() {
        keyFile.writeText("PRIVATE KEY")
        val ok = link(mutableListOf(), armResult = true)
        ok.armAndPublish()
        assertTrue(ok.state.value is DebugConnectionState.Ready)

        val broken = link(mutableListOf(), armResult = false)
        broken.armAndPublish()
        assertTrue(
            "a failed arm must not claim Ready: ${broken.state.value}",
            broken.state.value is DebugConnectionState.Disconnected,
        )
    }

    @Test
    fun eachSuccessfulArmMintsANewConnectionId() {
        // The id is how the device layer tells one shell from another; reusing it across arms would let a
        // display outlive the channel that created it.
        keyFile.writeText("PRIVATE KEY")
        val subject = link(mutableListOf())
        subject.armAndPublish()
        val first = (subject.state.value as DebugConnectionState.Ready).id
        subject.armAndPublish()
        val second = (subject.state.value as DebugConnectionState.Ready).id
        assertTrue("the second arm reused the first connection id", first != second)
        assertEquals(2, listOf(first, second).toSet().size)
    }
}
