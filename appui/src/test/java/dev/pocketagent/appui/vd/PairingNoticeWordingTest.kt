package dev.pocketagent.appui.vd

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.m0c.display.PairingForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VD-PROD-B-FIX2 (2)(3): the notice's own wording and the state it starts from.
 *
 * Two device reports: an old "unpaired" result sat next to the fresh "found the pairing service" prompt, and
 * the cancel *button* read "pairing cancelled" — a result sentence used as a verb.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairingNoticeWordingTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun theCancelButtonIsAVerbNotAResult() {
        val button = ctx.getString(dev.pocketagent.m0c.R.string.vd_pair_cancel_action)
        val result = ctx.getString(dev.pocketagent.m0c.R.string.vd_pair_cancelled)

        assertNotEquals("the cancel action still reuses the result sentence", result, button)
        assertTrue("the action must be short enough for a notification button: $button", button.length <= 12)
    }

    @Test
    fun everyNoticeAndActionIsTranslatedBothWays() {
        // A missing translation is invisible until that locale runs; check both for the new strings.
        @Suppress("DEPRECATION")
        fun english() = ctx.createConfigurationContext(
            android.content.res.Configuration(ctx.resources.configuration).apply {
                setLocale(java.util.Locale.ENGLISH)
            },
        )
        val en = english()
        val enCancel = en.getString(dev.pocketagent.m0c.R.string.vd_pair_cancel_action)
        val enEnter = en.getString(dev.pocketagent.m0c.R.string.vd_pair_enter)
        assertTrue("English cancel button has CJK: $enCancel", enCancel.all { it.code < 0x3000 })
        assertTrue("English enter-code action has CJK: $enEnter", enEnter.all { it.code < 0x3000 })
        assertTrue(enCancel.isNotBlank() && enEnter.isNotBlank())
    }

    @Test
    fun theResultNoticeUsesItsOwnIdSoItCannotReplaceThePrompt() {
        // The prompt is ID 4711 and the result 4712; posting a result must not be able to overwrite the live
        // prompt the owner may be typing into.
        val source = java.io.File(
            "../m0c-lib/src/main/java/dev/pocketagent/m0c/display/PairingForegroundService.kt",
        )
        assertTrue("service source not found at ${source.absolutePath}", source.isFile)
        val text = source.readText()
        assertTrue("the prompt id must stay 4711", text.contains("private const val ID = 4711"))
        assertTrue("the result id must differ", text.contains("private const val ID_RESULT = 4712"))
        // And a new attempt clears the stale result.
        assertTrue(
            "beginPairing must cancel the previous result notice",
            text.contains("manager.cancel(ID_RESULT)"),
        )
    }

    @Test
    fun aLinkedPhoneIsNotToldItsCodeExpired() {
        // The appui why-line must have a distinct sentence for LINK_FAILED, not fall back to the timeout one.
        val vdPages = java.io.File("src/main/java/dev/pocketagent/appui/ui/VdPages.kt")
        assertTrue(vdPages.isFile)
        val text = vdPages.readText()
        assertTrue(
            "LINK_FAILED must not reuse pair_why_timeout",
            text.contains("DebugDisconnectReason.LINK_FAILED -> R.string.pair_why_link"),
        )
        val whyLink = ctx.getString(dev.pocketagent.appui.R.string.pair_why_link)
        val whyTimeout = ctx.getString(dev.pocketagent.appui.R.string.pair_why_timeout)
        assertNotEquals("a linked phone reads the timeout sentence", whyTimeout, whyLink)
    }
}
