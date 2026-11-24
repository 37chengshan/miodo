package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A model that answers in words instead of calling a tool is not a plan, and a model that writes its tool call
 * into the message text is not an answer.
 *
 * Two failures we have seen with real providers, both from Mika's `agent/TurnPolicy.kt` and
 * `model/LeakedToolMarkup.kt`:
 *
 *  - **talk only.** The turn has text and no tool call. Our `parse` turned that into `Wait`, so the loop re-read
 *    the same screen and asked again — the run burned its budget on a model saying "now I will tap the Wi-Fi row"
 *    and never tapping it.
 *  - **leaked tool markup.** DeepSeek writes `<｜DSML｜invoke name="tap">…` into the *message*, Qwen writes
 *    `<tool_call>{…}</tool_call>`. Handed to the owner that is gibberish; handed to the loop it is a turn that did
 *    nothing. Mika repairs what it can and strips the rest.
 */
class ReplyFallbackTest {

    // ---- leaked tool markup ---------------------------------------------------------------------------------

    @Test
    fun `a DSML call written into the text is recovered as a call`() {
        // DeepSeek V3.2/V4's shape, bars can be full- or half-width and one or two of them.
        val text = """
            I will open the Wi-Fi page.
            <｜DSML｜function_calls>
            <｜DSML｜invoke name="tap">
            <｜DSML｜parameter name="ref" string="true">n0-1</｜DSML｜parameter>
            </｜DSML｜invoke>
            </｜DSML｜function_calls>
        """.trimIndent()
        val scan = LeakedToolMarkup.scan(text)
        assertEquals("the narration is kept", "I will open the Wi-Fi page.", scan.text.trim())
        assertEquals(1, scan.calls.size)
        assertEquals("tap", scan.calls[0].name)
        assertTrue("the ref survives", scan.calls[0].argsJson.contains("n0-1"))
    }

    @Test
    fun `a tool_call block written into the text is recovered as a call`() {
        val text = """Sure. <tool_call>{"name":"tap","arguments":{"ref":"n0-2"}}</tool_call>"""
        val scan = LeakedToolMarkup.scan(text)
        assertEquals("Sure.", scan.text.trim())
        assertEquals(1, scan.calls.size)
        assertEquals("tap", scan.calls[0].name)
        assertTrue(scan.calls[0].argsJson.contains("n0-2"))
    }

    @Test
    fun `a normal answer is left exactly as it is`() {
        val text = "你的 Wi-Fi 连着 AndroidWifi。"
        val scan = LeakedToolMarkup.scan(text)
        assertEquals(text, scan.text)
        assertTrue(scan.calls.isEmpty())
    }

    @Test
    fun `a broken DSML block is stripped, not shown to the owner`() {
        // The markup is there but the call cannot be rebuilt: keeping the tags would show gibberish, and treating
        // it as an answer would end the run on a sentence the model did not mean to say.
        val text = """<｜DSML｜invoke name="tap"><｜DSML｜parameter name="ref">n0-1"""
        val scan = LeakedToolMarkup.scan(text)
        assertFalse("no tag characters survive", scan.text.contains("DSML"))
        assertTrue("and nothing could be rebuilt", scan.calls.isEmpty())
    }

    // ---- talk only --------------------------------------------------------------------------------------------

    @Test
    fun `a turn with words and no call is a reminder, not a wait`() {
        // Mika's TurnPolicy.afterEmpty: the model said something and did nothing. Waiting would spend the turn on
        // the same screen; the reminder is what makes the next turn different.
        val verdict = ReplyFallback.judge(text = "Now I will tap the Wi-Fi row.", hasToolCall = false)
        assertEquals(ReplyVerdict.TalkOnly, verdict)
    }

    @Test
    fun `a turn with a call is not judged`() {
        assertEquals(ReplyVerdict.Fine, ReplyFallback.judge(text = "tapping", hasToolCall = true))
    }

    @Test
    fun `an empty turn is a reminder too`() {
        assertEquals(ReplyVerdict.Empty, ReplyFallback.judge(text = "   ", hasToolCall = false))
    }

    @Test
    fun `reminders are bounded and then the words stop counting as a plan`() {
        // Bounded, so the run cannot spin forever on "say something" -> "nothing" -> "say something".
        val policy = ReplyFallback()
        assertEquals(ReplyVerdict.TalkOnly, policy.judge(text = "I will do it.", hasToolCall = false))
        assertEquals(ReplyVerdict.TalkOnly, policy.judge(text = "I will really do it.", hasToolCall = false))
        assertEquals(ReplyVerdict.GiveUp, policy.judge(text = "Any moment now.", hasToolCall = false))
        assertNull("nothing to report when the model behaves", policy.judge(text = null, hasToolCall = true).let { null })
    }

    @Test
    fun `a model that talks, is reminded, and then calls a tool is fine`() {
        val policy = ReplyFallback()
        assertEquals(ReplyVerdict.TalkOnly, policy.judge(text = "let me look", hasToolCall = false))
        assertEquals(ReplyVerdict.Fine, policy.judge(text = "", hasToolCall = true))
    }
}
