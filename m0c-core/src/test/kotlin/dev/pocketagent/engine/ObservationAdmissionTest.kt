package dev.pocketagent.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * When a captured screen may be handed to the loop, and with what.
 *
 * Device run (5560, 2026-11-21): the capture was finally right — `main-capture ... windows=com.android.settings/71:58*
 * chosen=com.android.settings/71` — and the observation built from it still came out
 * `active=null ... elements=0`, with the planning layer refusing `no_elements_for_window`. The elements were lost
 * between choosing the window and assembling the observation.
 *
 * The cause is older than the capture bug: the backend only admitted a screen whose package was the *target*
 * package, and "the target" is the bundled inbox — a concept from when this app could only drive one app. The
 * loop drives any installed app now, so on the owner's screen the admission rule rejected every screen that was
 * not the inbox, dropped the elements, and reported "I cannot read the screen".
 */
class ObservationAdmissionTest {

    @Test
    fun `a screen of the app the task is driving is admitted`() {
        // The ordinary case: the loop is working in settings, and settings is in front.
        val verdict = ObservationAdmission.judge(
            windowPkg = "com.android.settings",
            targetPkg = "com.android.settings",
            hasElements = true,
            waitForTarget = true,
        )
        assertEquals(ObservationAdmission.Verdict.ADMITTED, verdict)
    }

    @Test
    fun `a screen of a different app is admitted too, because the loop drives any app`() {
        // The bug: `targetPkg` is the inbox, the screen is settings, and the old rule refused it — leaving the
        // observation with no elements at all on a screen that was fully readable.
        val verdict = ObservationAdmission.judge(
            windowPkg = "com.android.settings",
            targetPkg = "dev.pocketagent.m0target",
            hasElements = true,
            waitForTarget = true,
        )
        assertEquals(ObservationAdmission.Verdict.ADMITTED_OTHER_APP, verdict)
    }

    @Test
    fun `a page with no elements yet is waited on, not refused`() {
        // A page that has drawn no nodes is loading. The caller keeps asking (that is what `waitForTarget` is
        // for); the difference from the bug is that this verdict is decided by *content*, not by package name.
        val verdict = ObservationAdmission.judge(
            windowPkg = "com.android.settings",
            targetPkg = "com.android.settings",
            hasElements = false,
            waitForTarget = true,
        )
        assertEquals(ObservationAdmission.Verdict.WAIT, verdict)
    }

    @Test
    fun `a screen with content is never dropped just because it is not the target`() {
        // The one rule this file exists to state: content decides. A package-name check may only ever *prefer*,
        // never discard, because discarding is what produced `elements=0` on a readable screen.
        val verdict = ObservationAdmission.judge(
            windowPkg = "com.anything.else",
            targetPkg = "dev.pocketagent.m0target",
            hasElements = true,
            waitForTarget = true,
        )
        assertFalse(verdict == ObservationAdmission.Verdict.WAIT)
        assertTrue(verdict != ObservationAdmission.Verdict.NONE)
    }

    @Test
    fun `nothing captured at all is none`() {
        val verdict = ObservationAdmission.judge(
            windowPkg = null,
            targetPkg = "dev.pocketagent.m0target",
            hasElements = false,
            waitForTarget = true,
        )
        assertEquals(ObservationAdmission.Verdict.NONE, verdict)
    }

    @Test
    fun `a caller that does not wait takes whatever is there`() {
        // The debug observation path: read once, report what is on the phone, do not wait for a target.
        val verdict = ObservationAdmission.judge(
            windowPkg = "com.android.settings",
            targetPkg = "dev.pocketagent.m0target",
            hasElements = true,
            waitForTarget = false,
        )
        assertEquals(ObservationAdmission.Verdict.ADMITTED_OTHER_APP, verdict)
    }
}
