package dev.pocketagent.m0c

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.m0c.display.PairingFailure
import dev.pocketagent.m0c.display.PairingForegroundService
import dev.pocketagent.m0c.display.PairingNotice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VD-PROD-B: what the owner reads, and in which language.
 *
 * The three pairing failures exist because they need three different next actions, so this pins that they do
 * not collapse into one sentence — a wrong code and a dead port read differently in both languages, and every
 * line comes from `res/values` (a Chinese sentence in an English build is invisible until that path runs).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairingNoticeTextTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun title(notice: PairingNotice) = PairingForegroundService.titleFor(ctx, notice)

    @Test
    fun theThreeFailuresReadDifferently() {
        val wrongCode = title(PairingNotice.Failed(PairingFailure.WRONG_CODE))
        val noPort = title(PairingNotice.Failed(PairingFailure.NO_PORT))
        val other = title(PairingNotice.Failed(PairingFailure.OTHER))

        assertFalse("a wrong code and a dead port must not say the same thing", wrongCode == noPort)
        assertFalse("a wrong code and 'something else' must not say the same thing", wrongCode == other)
        assertFalse("a dead port and 'something else' must not say the same thing", noPort == other)
    }

    @Test
    fun everyNoticeHasText() {
        val all = listOf(
            PairingNotice.Working,
            PairingNotice.PortFound(37000),
            PairingNotice.Paired,
            PairingNotice.NotConnected,
            PairingNotice.Forgotten,
            PairingNotice.Cancelled,
            // PAIR-FGS: the wait ending without a code has its own sentence, so it can never read as a failure.
            PairingNotice.WaitExpired,
            PairingNotice.Failed(PairingFailure.WRONG_CODE),
            PairingNotice.Failed(PairingFailure.NO_PORT),
            PairingNotice.Failed(PairingFailure.OTHER),
            PairingNotice.Failed(PairingFailure.DEBUGGING_OFF),
        )
        all.forEach { notice ->
            val text = title(notice)
            assertTrue("no text for $notice", text.isNotBlank())
            // A raw format token means the string was written for arguments that are never passed.
            assertFalse("unfilled token in $notice: $text", text.contains("%"))
        }
    }

    @Test
    fun theEnglishBuildDoesNotSpeakChinese() {
        // The test config resolves values/ (Chinese). Asking for an English locale directly is what catches a
        // string that only exists in one file.
        @Suppress("DEPRECATION")
        val en = android.content.res.Configuration(ctx.resources.configuration).apply {
            setLocale(java.util.Locale.ENGLISH)
        }
        val english = ctx.createConfigurationContext(en)
        val englishTitle = PairingForegroundService.titleFor(english, PairingNotice.Paired)
        assertTrue("English build produced non-ASCII: $englishTitle", englishTitle.all { it.code < 0x3000 })
    }
}
