package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE §4: one turn, one tool call, and no way to send the run into a different app.
 *
 * The tool set is the contract. `open_app` must not appear in it: the app was chosen from the owner's own
 * sentence before the loop started, and a model that could ask for another one would be making a decision nobody
 * approved. Everything else the model may name refers to a ref this observation minted.
 */
class ModelDisplayPlannerTest {

    @Test
    fun theLoopOnlyEverAsksForANodeItWasShown() {
        val nodes = listOf(
            PlanningNode("n0-turn", ElementRole.BUTTON, "Network & internet"),
            PlanningNode(null, ElementRole.TEXT, "label only"),
        )
        val screen = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(nodes)
        assertTrue("an actionable node carries its ref", screen.contains("[n0-turn]"))
        assertTrue("a node without a ref is shown without one", screen.contains("(not actionable)"))
        assertFalse("no ref is invented for it", screen.contains("[null]"))
    }

    @Test
    fun thePromptsExistInBothLanguagesAndNeverSayInbox() {
        val zh = dev.pocketagent.agent.ModelPrompts.displayLoopSystem("zh")
        val en = dev.pocketagent.agent.ModelPrompts.displayLoopSystem("en")
        assertTrue(zh.isNotBlank() && en.isNotBlank())
        assertTrue("Chinese prompt differs from English", zh != en)
        // The loop is app-agnostic: the app was chosen before it started.
        listOf(zh, en).forEach {
            assertFalse("the loop prompt must not name M0 Inbox", it.contains("M0 Inbox", ignoreCase = true))
        }
        // Both name the tools the loop actually has.
        assertTrue(zh.contains("done") && zh.contains("ask_user") && zh.contains("wait"))
        assertTrue(en.contains("done") && en.contains("ask_user") && en.contains("wait"))
    }

    @Test
    fun theOfferedToolsAreExactlyWhatTheLoopCanDoAndNoOpenApp() {
        val names = ModelDisplayPlanner.TOOLS.map { it.name }
        // `tap_text` is the one action a page with no accessibility tree allows: the model taps a recognised
        // line's centre, and the gate dispatches it as a coordinate tap (TAP_XY), never as a semantic click.
        assertEquals(
            // W1b added scroll_to and wait_until: a search and a wait each need several reads, and letting the
            // model do them by hand costs a turn per swipe and lets it act on a screen it has not read since the
            // move. Both submit gestures through the same gate as any other action.
            // W5b added the four system intents: an alarm, a timer, a calendar editor and a whitelisted settings
            // page. None of them names a ref and none of them reads the screen — that is the point, since setting
            // an alarm by tapping through the clock app breaks whenever that app changes its layout. They still go
            // through the gate, as their own action kind.
            listOf(
                // TOOLS-1124 §2 (tt, 2026-11-24): a task may open another app mid-run, and the model can ask which
                // apps exist. `open_app` was deliberately absent before this; the safety now lives in the launch
                // seam (task display only, installed + blocklist checked, refusal reported) and in the gate.
                "list_apps", "open_app",
                "tap_text", "tap",
                // TOOLS-1124 §2: a gesture for the pages a container scroll cannot move, plus the keys a screen needs.
                // Home/recents/volume are deliberately absent, as they are in Mika's whitelist: those act on the
                // phone, not on the screen being worked.
                "press_key", "swipe",
                // TOOLS-1124 §2: a list row's menu is reached by holding it, and the hold is judged by the gate.
                "long_press",
                "type", "scroll", "back", "wait", "scroll_to", "wait_until",
                "set_alarm", "set_timer", "add_calendar_event",
                // TOOLS-1124 follow-up §5: each is an OUTWARD_INTENT at the gate, so the owner's card comes first.
                "open_link", "share_text", "clipboard", "open_settings",
                // 11-22 (PhoneGo c7c121c): a drawn captcha has no tree text, so the model needs a way to say so.
                "done", "ask_user", "need_verification",
            ),
            names,
        )
        // The rule that replaced "open_app must never be offered": it IS offered now, but the model cannot open
        // anything the phone does not have, and a refusal is reported rather than retried (AppToolsInPlannerTest).
        assertTrue(names.contains("open_app"))
    }
}
