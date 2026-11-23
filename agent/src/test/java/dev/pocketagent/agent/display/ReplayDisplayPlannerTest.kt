package dev.pocketagent.agent.display

import dev.pocketagent.agent.ReplayDisplayPlanner
import dev.pocketagent.contracts.ElementRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The harness planner has to be able to drive a page that has no accessibility tree.
 *
 * Without [TextScreenPlanner], a replay run on a `accessibilityDataSensitive` page stalls: every recorded step
 * names a label, the OCR view has no labels, and the planner falls back to `Wait` forever. That is exactly the
 * page the picture fallback exists for, so the planner that proves the wiring has to speak the same vocabulary.
 */
class ReplayDisplayPlannerTest {

    private fun lines(vararg texts: String) = texts.mapIndexed { i, text ->
        OcrLineView(text, 100, 100 + i * 120)
    }

    @Test
    fun `a pause is not a turn - it delays the answer after it`() {
        val planner = ReplayDisplayPlanner.parse("pause:40;done:ok")
        val started = System.nanoTime()
        val tool = runBlocking { planner.next("x", emptyList(), emptyList()) }
        assertEquals(DisplayTool.Done("ok"), tool)
        assertTrue("it waited", System.nanoTime() - started >= 40_000_000L)
    }

    @Test
    fun `a verify step hands a human check over, as need_verification does`() {
        val planner = ReplayDisplayPlanner.parse("verify:drag the slider")
        val tool = runBlocking { planner.next("x", emptyList(), emptyList()) }
        assertEquals(DisplayTool.AskUser("drag the slider", dev.pocketagent.obstacle.HumanReason.CAPTCHA), tool)
    }

    @Test
    fun `a tapText step presses the recognised line that contains it`() {
        val planner = ReplayDisplayPlanner.parse("tapText:AndroidWifi")
        val tool = runBlocking {
            planner.nextFromText("wifi", lines("Network & internet", "AndroidWifi", "Add network"), null, emptyList())
        }
        assertTrue(tool is DisplayTool.TapText)
        // The index is the line's, and the point is not the recording's: the step takes it from the view.
        assertEquals(1, (tool as DisplayTool.TapText).index)
    }

    @Test
    fun `a tap step written for a tree screen still matches a recognised line`() {
        // One script has to survive walking from a tree page onto a no-tree one; the route is written once.
        val planner = ReplayDisplayPlanner.parse("tap:Internet")
        val tool = runBlocking {
            planner.nextFromText("wifi", lines("Network & internet", "Internet"), null, emptyList())
        }
        assertEquals(1, (tool as DisplayTool.TapText).index)
    }

    @Test
    fun `a line that is not on the screen is a wait, never a tap somewhere else`() {
        val planner = ReplayDisplayPlanner.parse("tapText:Airplane mode")
        val tool = runBlocking {
            planner.nextFromText("wifi", lines("Network & internet", "Internet"), null, emptyList())
        }
        assertEquals(DisplayTool.Wait, tool)
    }

    @Test
    fun `done and back keep their meaning on a text screen`() {
        val back = ReplayDisplayPlanner.parse("back")
        assertEquals(DisplayTool.Back, runBlocking { back.nextFromText("x", lines("a"), null, emptyList()) })

        val done = ReplayDisplayPlanner.parse("done:it is AndroidWifi")
        val tool = runBlocking { done.nextFromText("x", lines("AndroidWifi"), null, emptyList()) }
        assertEquals(DisplayTool.Done("it is AndroidWifi"), tool)
    }

    @Test
    fun `each turn consumes one step, as it does on a tree screen`() {
        val planner = ReplayDisplayPlanner.parse("tapText:Internet;tapText:AndroidWifi")
        val first = runBlocking { planner.nextFromText("x", lines("Internet", "AndroidWifi"), null, emptyList()) }
        val second = runBlocking { planner.nextFromText("x", lines("Internet", "AndroidWifi"), null, emptyList()) }
        assertEquals(0, (first as DisplayTool.TapText).index)
        assertEquals(1, (second as DisplayTool.TapText).index)
    }

    @Test
    fun `a text-only recording still drives a tree screen without inventing a ref`() {
        // The same script on a tree page: the label matches nothing, so the planner waits rather than guessing.
        val planner = ReplayDisplayPlanner.parse("tapText:AndroidWifi")
        val nodes = listOf(PlanningNode("n0-1", ElementRole.BUTTON, "Internet"))
        assertEquals(DisplayTool.Wait, runBlocking { planner.next("x", nodes, emptyList()) })
    }
}
