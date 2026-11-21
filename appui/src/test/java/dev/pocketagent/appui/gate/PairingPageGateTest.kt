package dev.pocketagent.appui.gate

import android.Manifest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.VdLink
import dev.pocketagent.m0c.display.FakeWirelessDebugging
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * VD-PROD: the pairing page is Shizuku's flow. The code is typed in our notification (leaving the system dialog
 * kills its pairing service), so the page has no code or port field, asks for notifications first, and one tap
 * both starts listening and opens Developer options.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class PairingPageGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun s(id: Int) = gate.context.getString(id)
    private fun button(id: Int) = compose.onNode(hasClickAction() and hasText(s(id)))
    private fun shows(id: Int) = compose.onAllNodesWithText(s(id)).fetchSemanticsNodes().isNotEmpty()
    private fun open() = gate.launch("skipWelcome" to true, "page" to "pairing")
    private fun allowNotifications() =
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    private fun developerOptions(on: Boolean) = android.provider.Settings.Global.putInt(
        ApplicationProvider.getApplicationContext<android.app.Application>().contentResolver,
        android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, if (on) 1 else 0,
    )

    @Test fun thereIsNoFieldForTheCodeOrThePort() {
        allowNotifications()
        open()
        assertTrue(compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
    }

    @Test fun withoutNotificationsTheOnlyActionIsToAllowThem() {
        open()
        assertTrue(shows(R.string.pair_allow_notify))
        assertFalse(shows(R.string.pair_start))
        button(R.string.pair_allow_notify).performClick()
        gate.settle(300)
        assertEquals("pairing must not start before the code has somewhere to go", 0, (VdLink.port as FakeWirelessDebugging).beganPairing)
    }

    /** Walkthrough 11-20: with developer options never turned on, starting pairing went nowhere. */
    @Test fun withDeveloperOptionsOffTheFirstStepIsTurningThemOn() {
        allowNotifications()
        developerOptions(false)
        open()
        assertTrue(shows(R.string.pair_step0))
        assertTrue("the heading counts the extra step", shows(R.string.pair_steps_four))
        assertFalse(shows(R.string.pair_start))
        button(R.string.pair_enable_dev).performClick()
        gate.settle(300)
        assertEquals("nothing listens for a code the owner cannot reach yet", 0, (VdLink.port as FakeWirelessDebugging).beganPairing)
        val started = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS, started?.action)
    }

    @Test fun startListensThenCancelStops() {
        allowNotifications()
        developerOptions(true)
        open()
        val port = VdLink.port as FakeWirelessDebugging
        button(R.string.pair_start).performClick()
        gate.settle(500)
        assertEquals(1, port.beganPairing)
                assertTrue("while waiting, the button reopens Developer options", shows(R.string.pair_open_dev))
        assertTrue(shows(R.string.pair_why_waiting))
        // Reopening Developer options must not start a second listener.
        button(R.string.pair_open_dev).performClick()
        gate.settle(300)
        assertEquals(1, port.beganPairing)
        button(R.string.pair_cancel).performClick()
        gate.settle(500)
        assertEquals(1, port.cancelled)
        assertTrue(shows(R.string.pair_start))
    }

    @Test fun pairAgainAsksBeforeDeletingTheKey() {
        allowNotifications()
        open()
        val port = VdLink.port as FakeWirelessDebugging
        port.show(dev.pocketagent.m0c.display.DebugConnectionState.Ready(dev.pocketagent.m0c.display.DebugConnectionId("t")))
        gate.settle(300)
        button(R.string.pair_forget).performClick()
        gate.settle(300)
        assertTrue("a tap must ask, not delete", shows(R.string.pair_forget_title))
        compose.onNode(hasClickAction() and hasText(s(R.string.pair_forget_keep))).performClick()
        gate.settle(300)
        assertTrue("keeping it leaves the pairing alone", port.state.value is dev.pocketagent.m0c.display.DebugConnectionState.Ready)
        button(R.string.pair_forget).performClick()
        gate.settle(300)
        compose.onNode(hasClickAction() and hasText(s(R.string.pair_forget_confirm))).performClick()
        gate.settle(500)
        assertEquals(dev.pocketagent.m0c.display.DebugConnectionState.Unpaired, port.state.value)
    }

    /** Walkthrough 11-21: the five-minute wait ran out and the page went back to "not paired" without saying why. */
    @Test fun aWaitThatRanOutSaysSoOnThePage() {
        allowNotifications()
        developerOptions(true)
        open()
        val port = VdLink.port as FakeWirelessDebugging
        button(R.string.pair_start).performClick()
        gate.settle(300)
        // The real link goes back to "not paired" and records why; the fake does the two halves separately.
        port.cancelPairing()
        port.end(dev.pocketagent.m0c.display.PairingNotice.WaitExpired)
        gate.settle(300)
        assertTrue(shows(R.string.pair_why_expired))
        assertTrue("and it can start again", shows(R.string.pair_start))
        // A new attempt clears the old reason.
        button(R.string.pair_start).performClick()
        gate.settle(300)
        assertFalse(shows(R.string.pair_why_expired))
    }
}
