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

    /**
     * F6a: with the owner's switch off (the default), a dropped link only opens the system switch page. The app must
     * not write a system setting on its own — that is the one rule this port keeps from Mika's version.
     */
    @Test fun aDroppedLinkOpensTheSwitchAndWritesNothingByDefault() {
        allowNotifications()
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        // The row is about the missing switch only when accessibility is bound; with the service off the row
        // (correctly) offers the service first, so this test says the service is on.
        enableAccessibility(app)
        dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs(app).allowed = false
        android.provider.Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
        open()
        (VdLink.port as FakeWirelessDebugging).show(
            dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.DEBUGGING_DISABLED),
        )
        gate.settle(300)
        button(R.string.pair_turn_on_wireless).performClick()
        gate.settle(400)
        assertEquals("the system page is the route", android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            shadowOf(app).nextStartedActivity?.action)
        // And the switch is still off: nothing was written through a shell that does not even exist here.
        assertEquals(0, android.provider.Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0))
        assertFalse(shows(R.string.setup_repair_on))
    }

    /**
     * With the switch on, a dropped link still ends in a route rather than a dead tap.
     *
     * The *result* of the attempt is not asserted here: the repair calls a shell this environment does not have and
     * reports asynchronously, which Robolectric cannot schedule faithfully. The mapping from every outcome to the
     * sentence the page shows is `SetupRepairCopyTest`; what this pins is that the tap is accepted, that the switch
     * page still opens, and that the page does not claim success.
     */
    @Test fun aRepairWithConsentDoesNotClaimSuccessWithoutAChannel() {
        allowNotifications()
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        enableAccessibility(app)
        val consent = dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs(app)
        consent.allowed = true
        android.provider.Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
        try {
            open()
            (VdLink.port as FakeWirelessDebugging).show(
                dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.DEBUGGING_DISABLED),
            )
            gate.settle(300)
            button(R.string.pair_turn_on_wireless).performClick()
            gate.settle(600)
            assertEquals("the switch page is still the first route", android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                shadowOf(app).nextStartedActivity?.action)
            assertFalse("nothing may claim the switch came back", shows(R.string.setup_repair_on))
        } finally {
            consent.allowed = false
            disableAccessibility(app)
        }
    }

    /** Lists this app's service as on, the way the owner would have: the page reads the secure setting. */
    private fun enableAccessibility(app: android.app.Application) {
        val component = "${app.packageName}/dev.pocketagent.m0c.M0cService"
        android.provider.Settings.Secure.putInt(app.contentResolver, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        android.provider.Settings.Secure.putString(app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, component)
        dev.pocketagent.appui.ui.Readiness.refresh()
    }

    private fun disableAccessibility(app: android.app.Application) {
        android.provider.Settings.Secure.putString(app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, null)
        dev.pocketagent.appui.ui.Readiness.refresh()
    }
}
