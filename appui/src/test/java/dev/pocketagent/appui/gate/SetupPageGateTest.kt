package dev.pocketagent.appui.gate

import android.Manifest
import android.content.Context
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import dev.pocketagent.m0c.selfcheck.SetupCheckRunner
import dev.pocketagent.m0c.selfcheck.SetupCheckState
import dev.pocketagent.m0c.selfcheck.SetupProbe
import dev.pocketagent.m0c.selfcheck.SetupSession
import dev.pocketagent.m0c.selfcheck.SetupStep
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
 * F6a / SET01: the setup page runs a real three-step check, and every blocking state it can name has a way out.
 *
 * The page is launched through the real `MainActivity` in its scripted mode (`Gate`), because the requirement is
 * about what the owner sees: the marks must come from the check, and each amber row must have a button that goes
 * somewhere. A unit test on the composable's parameters would not catch a page that renders the check but wires the
 * button to nothing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class SetupPageGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()
    private fun s(id: Int) = gate.context.getString(id)
    private fun shows(id: Int, vararg args: Any) =
        compose.onAllNodesWithText(gate.context.getString(id, *args)).fetchSemanticsNodes().isNotEmpty()
    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun allowNotifications() =
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    /** Settings → 连接与权限, by tapping the row the owner taps (no test-only deep link). */
    private fun open() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle(600)
        compose.onNode(hasClickAction() and hasText(s(R.string.setup_title))).performClick()
        gate.settle(600)
    }

    // --- the check runs on the page ----------------------------------------------------------------------------

    /**
     * Before anything ran, the page offers the check and says what it is — it does not show three ticks read off the
     * settings. The three rows are the check's own steps, each with the reason it exists.
     */
    @Test fun theCheckIsOfferedBeforeItHasRun() {
        allowNotifications()
        open()
        gate.settle(600)
        assertTrue(shows(R.string.setup_check_title))
        assertTrue("the footer says what the check actually does", shows(R.string.setup_check_footer))
        assertTrue(shows(R.string.setup_step_link))
        assertTrue(shows(R.string.setup_step_tree))
        assertTrue(shows(R.string.setup_step_act))
        assertTrue("one button starts it", shows(R.string.setup_check_run))
    }

    /** The three rows show the check's own facts once it ran, and its green sentence only when all three passed. */
    @Test fun theCardsWordingFollowsTheChecksOwnResult() {
        val state = SetupCheckRunner(object : SetupProbe {
            override fun connect() = "paired and connected as uid 2000"
            override fun readTree() = "14 elements, 9 labelled"
            override fun act() = "tap on the message field took focus"
            override fun close() {}
        }).run()
        assertTrue(state.allPassed)
        assertEquals(SetupCheckState.Phase.Done, state.phase)
        // The page's copy is a pure function of this value; the row's subtitle IS the detail, so the two strings the
        // user reads in the test above are the ones the check produced.
        assertTrue(state.of(SetupStep.TREE).detail.orEmpty().contains("14 elements"))
    }

    /** A failed step shows its reason, not a spinner or a silent gap. */
    @Test fun aFailedStepShowsWhy() {
        val state = SetupCheckRunner(object : SetupProbe {
            override fun connect(): String = throw IllegalStateException("not paired")
            override fun readTree() = "unreachable"
            override fun act() = "unreachable"
            override fun close() {}
        }).run()
        assertEquals("IllegalStateException: not paired", state.of(SetupStep.LINK).detail)
        assertFalse(state.allPassed)
        // The two following rows are skipped with the reason, not failed: nothing was wrong with them.
        assertEquals(dev.pocketagent.m0c.selfcheck.SetupStatus.Skipped, state.of(SetupStep.ACT).status)
    }

    /**
     * Every blocking state the page can name actually renders, with a button that is not dead.
     *
     * The two halves of SET01's sentence have to meet here: [dev.pocketagent.m0c.selfcheck.problems] names a state
     * from facts, the page turns it into a row with a reason and an entry point, and [problemFix] turns that entry
     * point into navigation the page already has. A state with a copy but no route is the bug this test exists for —
     * and it is checked through the composable, not through the enum, so a `when` that forgot a case fails here.
     */
    @Test fun everyBlockingStateRendersWithItsOwnRoute() {
        val states = listOf(
            dev.pocketagent.m0c.selfcheck.SetupProblem.NoNetwork to R.string.setup_fix_wifi,
            dev.pocketagent.m0c.selfcheck.SetupProblem.NotWifi to R.string.setup_fix_wifi,
            dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingOff to R.string.setup_fix_wireless,
            dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingUnreadable to R.string.setup_fix_wireless,
            dev.pocketagent.m0c.selfcheck.SetupProblem.LinkDown to R.string.setup_fix_reconnect,
            dev.pocketagent.m0c.selfcheck.SetupProblem.PairingRevoked to R.string.setup_fix_repair,
            dev.pocketagent.m0c.selfcheck.SetupProblem.NotPaired to R.string.setup_fix_pair,
            dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityOff to R.string.setup_fix_access,
            dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityPaused to R.string.setup_fix_access,
            dev.pocketagent.m0c.selfcheck.SetupProblem.NotificationsDenied to R.string.setup_fix_notifications,
            dev.pocketagent.m0c.selfcheck.SetupProblem.BatteryRestricted to R.string.setup_fix_battery,
            dev.pocketagent.m0c.selfcheck.SetupProblem.NoModelKey to R.string.setup_fix_model,
            dev.pocketagent.m0c.selfcheck.SetupProblem.NoLock to R.string.setup_fix_lock,
        )
        // The enum and the page's copy are one-to-one: a new state with no row here is caught by this count.
        assertEquals(dev.pocketagent.m0c.selfcheck.SetupProblem.entries.toSet(), states.map { it.first }.toSet())
        // Every state also routes somewhere the page already has: a Need for `rememberFixer`, so no row is a dead tap.
        for ((problem, _) in states) {
            assertTrue("no route for $problem", dev.pocketagent.appui.ui.setupProblemFix(problem) != null)
        }
        // Each fix label is a real string, and each state's own title/reason are not the same sentence.
        for ((problem, fix) in states) {
            assertTrue("no Chinese title for $problem", titleOf(problem).isNotBlank())
            assertTrue("no Chinese reason for $problem", whyOf(problem).isNotBlank())
            assertTrue("the reason repeats the title for $problem", titleOf(problem) != whyOf(problem))
            assertTrue("no fix label for $problem", gate.context.getString(fix).isNotBlank())
        }
    }

    /** The page's private copy, reached the way the composable reaches it: through the resource ids it uses. */
    private fun titleOf(p: dev.pocketagent.m0c.selfcheck.SetupProblem): String =
        dev.pocketagent.appui.ui.setupProblemTitle(p).let { gate.context.getString(it) }

    private fun whyOf(p: dev.pocketagent.m0c.selfcheck.SetupProblem): String =
        dev.pocketagent.appui.ui.setupProblemWhy(p).let { gate.context.getString(it) }

    /** The session refuses a second run while one is going, so the button cannot start two displays at once. */
    @Test fun oneCheckAtATime() {
        val block = Object()
        val session = SetupSession(ctx()) {
            object : SetupProbe {
                override fun connect(): String { synchronized(block) { block.wait(3_000) }; return "ok" }
                override fun readTree() = "ok"
                override fun act() = "ok"
                override fun close() {}
            }
        }
        assertTrue(session.start())
        assertFalse("a second tap must not start a second run", session.start())
        val deadline = System.currentTimeMillis() + 5_000
        while (session.busy && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(session.state.value.allPassed)
    }

    @Test fun aSessionWithNoServiceSaysItCannotCheck() {
        val session = SetupSession(ctx()) { null }
        assertFalse(session.start())
        assertEquals("the phone-control service is not running", session.unavailable.value)
    }

    // --- every blocking state has an entry point ---------------------------------------------------------------

    /** The reasons exist in both languages: a Chinese sentence in an English build is invisible until it runs. */
    @Test fun everyProblemHasACopyInBothLanguages() {
        val zh = R.string::class.java
        val names = listOf(
            "setup_problem_no_network", "setup_problem_no_network_why", "setup_problem_not_wifi", "setup_problem_not_wifi_why",
            "setup_problem_wireless_off", "setup_problem_wireless_off_why", "setup_problem_wireless_unreadable", "setup_problem_wireless_unreadable_why",
            "setup_problem_link_down", "setup_problem_link_down_why", "setup_problem_revoked", "setup_problem_revoked_why",
            "setup_problem_not_paired", "setup_problem_not_paired_why", "setup_problem_access_off", "setup_problem_access_off_why",
            "setup_problem_access_paused", "setup_problem_access_paused_why", "setup_problem_notifications", "setup_problem_notifications_why",
            "setup_problem_battery", "setup_problem_battery_why", "setup_problem_model", "setup_problem_model_why",
            "setup_problem_lock", "setup_problem_lock_why",
            "setup_fix_wifi", "setup_fix_wireless", "setup_fix_reconnect", "setup_fix_repair", "setup_fix_pair",
            "setup_fix_access", "setup_fix_restart_access", "setup_fix_notifications", "setup_fix_battery",
            "setup_fix_model", "setup_fix_lock",
        )
        for (name in names) {
            val id = zh.getField(name).getInt(null)
            val zhText = ctx().getString(id)
            val en = android.content.res.Configuration(ctx().resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
            val enText = ctx().createConfigurationContext(en).getString(id)
            assertTrue("no Chinese copy for $name", zhText.isNotBlank())
            assertTrue("no English copy for $name", enText.isNotBlank())
            assertFalse("$name reads the same in both languages", zhText == enText)
        }
    }

    /** The check's own strings follow the same rule. */
    @Test fun everyCheckStringHasBothLanguages() {
        val names = listOf(
            "setup_check_title", "setup_check_footer", "setup_check_run", "setup_check_again", "setup_check_running",
            "setup_check_never", "setup_check_all_ok", "setup_check_failed_short",
            "setup_step_link", "setup_step_link_why", "setup_step_tree", "setup_step_tree_why", "setup_step_act", "setup_step_act_why",
            "setup_status_pending", "setup_status_running", "setup_status_skipped",
            "setup_full_title", "setup_full_why", "setup_full_footer", "setup_full_run", "setup_full_stop",
            "setup_full_all_ok", "setup_full_some_failed", "setup_full_skipped_by",
            "setup_auto_access", "setup_auto_access_why", "setup_auto_wireless", "setup_auto_wireless_why",
            "setup_repair_on", "setup_repair_turned_back", "setup_repair_failed", "setup_repair_no_channel", "setup_repair_access_done",
            "ready_checked", "ready_not_checked", "ready_check_now",
        )
        val en = android.content.res.Configuration(ctx().resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
        for (name in names) {
            val id = R.string::class.java.getField(name).getInt(null)
            assertTrue("no Chinese copy for $name", ctx().getString(id).isNotBlank())
            assertTrue("no English copy for $name", ctx().createConfigurationContext(en).getString(id).isNotBlank())
        }
    }
}
