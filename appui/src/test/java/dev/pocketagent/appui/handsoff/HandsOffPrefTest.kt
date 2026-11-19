package dev.pocketagent.appui.handsoff

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.m0c.handsOffApproves
import dev.pocketagent.m0c.HandsOffPref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * HANDS-OFF: the switch that decides whether the engine approves a sensitive step itself.
 *
 * Two properties are pinned here, and both are load-bearing:
 *
 *  - it is **off by default** — nobody should get unattended sending because they installed an update;
 *  - it is **read live**. Switching it off must apply to the very next action, including one already queued
 *    behind a long task. A value captured at start-up (or at task start) would keep sending after the owner
 *    had stopped it, which is exactly the failure this test exists to prevent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandsOffPrefTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun itIsOffByDefault() {
        // A fresh install: nothing stored, so nothing is approved without the owner.
        assertFalse("hands-off must never default to on", HandsOffPref.get(context))
        assertFalse(handsOffApproves(HandsOffPref.get(context)))
    }

    @Test
    fun switchingItOnAndOffIsReadBackImmediately() {
        HandsOffPref.set(context, true)
        assertTrue(HandsOffPref.get(context))

        // The same read the authenticator performs per request: no restart, no task boundary.
        HandsOffPref.set(context, false)
        assertFalse("turning it off must apply at once", HandsOffPref.get(context))
    }

    @Test
    fun itSharesTheSettingsFileWithTheRunMode() {
        // One file ("app") for the owner's engine preferences, so a settings backup carries both.
        HandsOffPref.set(context, true)
        val app = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        assertTrue(app.contains("hands_off"))
        assertEquals(true, app.getBoolean("hands_off", false))
    }

    @Test
    fun theDecisionIsTheFlagAndNothingElse() {
        // Authentication is skipped only by this flag: no other state may turn hands-off on.
        assertFalse(handsOffApproves(false))
        assertTrue(handsOffApproves(true))
    }
}
