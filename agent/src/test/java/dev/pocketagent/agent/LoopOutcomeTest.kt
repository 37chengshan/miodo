package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE §8: every way a run can end becomes one line the owner can read.
 *
 * The loop's own words (TURNS, STRANDED, UNCERTAIN) never reach the screen: they say what happened to the
 * machine, not to the task. Each ending must still produce *something*, because a run that stops silently is
 * indistinguishable from one still working.
 */
class LoopOutcomeTest {

    @Test
    fun everyHandbackHasItsOwnKeyAndBilingualText() {
        val keys = LoopHandback.entries.map { LoopOutcome.reasonKey(it) }
        assertEquals("one key per reason, no sharing", LoopHandback.entries.size, keys.toSet().size)
        LoopHandback.entries.forEach { handback ->
            val key = LoopOutcome.reasonKey(handback)
            // English exists in code; the Chinese side is asserted against values/strings.xml by the copy test.
            val en = FixedTexts.text(key, *LoopOutcome.reasonArgs(handback, "pkg").toTypedArray())
            assertTrue("$key must have an English sentence", en.isNotBlank())
            assertTrue("$key must not show its own name", !en.contains(key.name))
        }
    }

    /** The chat is the model's: the app's own sentences are on the card or a notice. */
    @Test
    fun onlyTheModelsOwnAnswerIsAMessage() {
        assertEquals("wifi is home", LoopOutcome.modelWords(LoopResult.Done("wifi is home")))
        listOf(
            LoopResult.Done("Sent to Alice", receipt = true), LoopResult.Done("ok", ownerFinished = true),
            LoopResult.Done(dev.pocketagent.agent.display.CALENDAR_HANDED_OVER), LoopResult.Done(" "),
            LoopResult.Ask("which account?"), LoopResult.HandedBack(LoopHandback.TIME),
        ).forEach { assertEquals("$it", null, LoopOutcome.modelWords(it)) }
    }

    @Test
    fun doneAskAndHandedBackEachPickTheirOwnLine() {
        val done = LoopOutcome.line(LoopResult.Done("wifi is home"), "pkg")
        val ask = LoopOutcome.line(LoopResult.Ask("which account?"), "pkg")
        val back = LoopOutcome.line(LoopResult.HandedBack(LoopHandback.TIME), "pkg")
        assertTrue(setOf(done, ask, back).size == 3)
        assertTrue(done != back)
    }

    @Test
    fun theArgumentIsTheAnswerTheQuestionOrTheReason() {
        assertTrue(LoopOutcome.arg(LoopResult.Done("wifi is home"), "pkg") == "wifi is home")
        assertTrue(LoopOutcome.arg(LoopResult.Ask("which account?"), "pkg") == "which account?")
        // A handback's reason is its own sentence (reasonKey), not an argument to the headline.
        assertEquals("", LoopOutcome.arg(LoopResult.HandedBack(LoopHandback.STRANDED), "pkg"))
        assertTrue(FixedTexts.text(LoopOutcome.reasonKey(LoopHandback.STRANDED)).isNotBlank())
    }

    @Test
    fun aMergedRowLabelShowsOnlyItsTitleOnTheCard() {
        assertEquals("Network & internet…", LoopOutcome.shortLabel("Network & internet Mobile, Wi-Fi, hotspot"))
        assertEquals("网络和互联网…", LoopOutcome.shortLabel("网络和互联网 移动网络、WLAN、热点、流量"))
        assertEquals("短标签不动", LoopOutcome.shortLabel("短标签不动"))
        // No space inside the limit: cut at the limit, never inside a surrogate pair.
        val emoji = "😀".repeat(30)
        val cut = LoopOutcome.shortLabel(emoji)
        assertEquals(18, cut.removeSuffix("…").codePointCount(0, cut.length - 1))
    }

    @Test
    fun everyLaunchRefusalHasItsOwnBilingualSentence() {
        val keys = LaunchTarget.Refusal.entries.map { LoopOutcome.refusalKey(it) }
        assertEquals(LaunchTarget.Refusal.entries.size, keys.toSet().size)
        LaunchTarget.Refusal.entries.forEach { refusal ->
            assertTrue(FixedTexts.text(LoopOutcome.refusalKey(refusal)).isNotBlank())
        }
    }

}
