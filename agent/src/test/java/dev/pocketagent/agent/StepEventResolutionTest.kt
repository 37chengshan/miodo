package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A step the loop inserts reaches the card in the owner's language.
 *
 * The loop names a copy key and its argument — it has no business holding a sentence, which is what
 * `NoHardCodedCopyTest` exists to keep out — and the session turns that into words. Without this the popup step
 * showed "closed a popup: 跳过" on a Chinese task card.
 */
class StepEventResolutionTest {

    @Test
    fun `an inserted step is rendered from its key and argument`() {
        val event = StepEvent.Inserted(
            runId = "r1",
            text = "closed a popup: 跳过",   // the log line; never what the owner reads
            key = TextKey.PopupClosed,
            keyArg = "跳过",
        )
        val resolved = event.resolved(FixedTexts)
        val inserted = resolved as StepEvent.Inserted
        assertTrue("the button's own text is kept: ${inserted.text}", inserted.text.contains("跳过"))
        assertTrue("and the sentence around it is translated: ${inserted.text}", inserted.text.contains("Closed a popup"))
        // What the owner reads is the rendered line, not the loop's English literal.
        assertTrue("the literal is gone: ${inserted.text}", !inserted.text.startsWith("closed a popup:"))
    }

    @Test
    fun `an inserted step with no key keeps the line it was given`() {
        // Some insertions are already words (a route step, an interruption the loop described): nothing to resolve.
        val event = StepEvent.Inserted(runId = "r1", text = "a dialog is in the way")
        assertEquals("a dialog is in the way", (event.resolved(FixedTexts) as StepEvent.Inserted).text)
    }

    @Test
    fun `appended and planned events are untouched`() {
        val appended = StepEvent.Appended("r1", "Tapped “Internet”")
        assertEquals(appended, appended.resolved(FixedTexts))
        val planned = StepEvent.Planned("r1", listOf("打开设置"))
        assertEquals(planned, planned.resolved(FixedTexts))
    }

    @Test
    fun `the next app's line closes the one under way`() {
        val opening = listOf(Step("Open Clock", StepState.Current), Step("Open Settings", StepState.Waiting))
        val entered = StepEvent.Entered("r1", "Open Settings").applyTo(opening)
        assertEquals(
            listOf(Step("Open Clock", StepState.Done), Step("Open Settings", StepState.Current)), entered,
        )
        // Continued on another screen, it enters again: one line, not two.
        assertEquals(entered, StepEvent.Entered("r1", "Open Settings").applyTo(entered))
        // What it then does closes it like any step under way.
        assertEquals(
            listOf(StepState.Done, StepState.Done, StepState.Done),
            StepEvent.Appended("r1", "Tapped About").applyTo(entered).map { it.state },
        )
    }
}
