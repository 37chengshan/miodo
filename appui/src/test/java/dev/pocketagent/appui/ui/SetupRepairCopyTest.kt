package dev.pocketagent.appui.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import dev.pocketagent.m0c.care.RepairResult
import dev.pocketagent.m0c.care.SwitchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F6a / SET01: what the page says after trying to repair the phone itself.
 *
 * The five wireless-debugging outcomes and the three accessibility ones are different situations with different next
 * steps, so this pins that they do not collapse into one sentence — in particular that "the system turned it back off,
 * this Wi-Fi is not allowed yet" (Mika's own troubleshooting table) never reads as success.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SetupRepairCopyTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun everyWirelessOutcomeSaysSomethingDifferent() {
        val on = describe(ctx, SwitchResult.Done)
        val already = describe(ctx, SwitchResult.AlreadyOn)
        val back = describe(ctx, SwitchResult.TurnedBack("0"))
        val failed = describe(ctx, SwitchResult.Failed("settings put global adb_wifi_enabled 1: no status"))
        val none = describe(ctx, SwitchResult.NoChannel)

        // Done and AlreadyOn are both "it is on now", and saying so twice the same way is correct.
        assertEquals(on, already)
        assertEquals("the switch is on", ctx.getString(R.string.setup_repair_on), on)
        assertNotEquals(on, back)
        assertNotEquals(on, failed)
        assertNotEquals(on, none)
        assertNotEquals(back, failed)
        assertNotEquals(back, none)
        assertNotEquals(failed, none)
        for (text in listOf(on, back, failed, none)) assertTrue(text.isNotBlank())
    }

    /** The one case the owner has to act on differently: the network has not been allowed yet. */
    @Test
    fun turnedBackTellsTheOwnerToAllowThisNetwork() {
        val text = describe(ctx, SwitchResult.TurnedBack("0"))
        assertEquals(ctx.getString(R.string.setup_repair_turned_back), text)
        // The sentence names the action, not the mechanism: it has to be doable from the phone.
        assertTrue("says what to do: $text", text.contains("允许") || text.contains("always allow", ignoreCase = true))
    }

    @Test
    fun aFailureNamesWhatFailedWithoutAStackTrace() {
        val text = describe(ctx, SwitchResult.Failed("settings put global adb_wifi_enabled 1: no status"))
        assertTrue("carries the command: $text", text.contains("adb_wifi_enabled"))
        assertFalse("no frames", text.contains("at dev.pocketagent"))
    }

    @Test
    fun noChannelPointsAtPairingFirst() {
        val text = describe(ctx, SwitchResult.NoChannel)
        assertEquals(ctx.getString(R.string.setup_repair_no_channel), text)
        assertNotEquals(ctx.getString(R.string.setup_repair_on), text)
    }

    @Test
    fun everyAccessibilityOutcomeSaysSomethingDifferent() {
        val done = describe(ctx, RepairResult.Repaired)
        val none = describe(ctx, RepairResult.NoChannel)
        val failed = describe(ctx, RepairResult.Failed("settings put secure enabled_accessibility_services 'x': no status"))
        assertNotEquals(done, none)
        assertNotEquals(done, failed)
        assertNotEquals(none, failed)
        assertEquals("it names the rebind, which is what the owner will see", ctx.getString(R.string.setup_repair_access_done), done)
        assertTrue(failed.contains("enabled_accessibility_services"))
    }
}
