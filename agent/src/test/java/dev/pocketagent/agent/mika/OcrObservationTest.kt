package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.m0c.display.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The OCR observation shape: pixel lines become tappable elements, and the bottom line is the input. */
class OcrObservationTest {

    private val pkg = "com.tencent.mm"

    private fun tree() = Observation(
        taskId = "run-1", epoch = 1L, capturedAt = 1L, generation = 3, contentVersion = 3,
        incarnation = "inc", displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
        elements = emptyList(),
    )

    private fun line(text: String, top: Int, bottom: Int, left: Int = 100, right: Int = 900) =
        OcrLine(text = text, bounds = listOf(left, top, right, bottom))

    @Test
    fun everyLineBecomesAPixelElementAndTheBottomLineIsTheInput() {
        val obs = OcrObservation.from(tree(), tree().windows.single(), listOf(
            line("妈妈", 80, 160),
            line("明天见", 2300, 2380),
            line("发送", 2300, 2380, 960, 1060),
        ))
        assertEquals("ocr", obs.channel)
        assertEquals("三 lines are three elements", 3, obs.elements.size)
        assertTrue("all rows are tappable at their pixel bounds", obs.elements.all { it.actionable })
        assertEquals("the top line carries the fixed title ref", "ocr:title", obs.elements.first().ref)
        assertEquals("the draft is the input", "明天见", ObservationFacts.body(obs, pkg))
        assertNotNull("a point-based write has an editor element", obs.ocrInput)
        assertEquals("the input is below the title", true, obs.ocrInput!!.bounds.top > 2000)
        assertEquals(ElementRole.EDIT_TEXT, obs.ocrInput!!.role)
    }

    @Test
    fun anEmptyTreeWithNoOcrLinesHasNoObservation() {
        val obs = OcrObservation.from(tree(), tree().windows.single(), emptyList())
        assertTrue("no lines means no elements to tap", obs.elements.isEmpty())
        assertEquals("and no guessed input", null, obs.ocrInput)
    }

    @Test
    fun aPointTapOnTheOcrSendLineNeedsApproval() {
        val obs = OcrObservation.from(tree(), tree().windows.single(), listOf(
            line("妈妈", 80, 160),
            line("明天见", 2300, 2380),
            line("发送", 2300, 2380, 960, 1060),
        ))
        val send = obs.elements.single { it.label == "发送" }
        val request = ActionRequest(
            actionId = "a", toolCallId = "c", observationGeneration = obs.generation,
            target = ActionTarget(send.ref, pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, send.label, displayId = 4),
            params = ActionParams.TapAt(1000, 2340), deadline = 0L,
        )
        assertEquals(
            "a tap on the OCR send words is a send, not an unclassified point",
            SensitivityReason.TERM,
            SensitivityRules.classify(request, obs),
        )
    }

    @Test
    fun aPointWriteOnTheOcrInputDoesNotAskForAFieldTap() {
        val obs = OcrObservation.from(tree(), tree().windows.single(), listOf(
            line("妈妈", 80, 160),
            line("明天见", 2300, 2380),
        ))
        val input = obs.ocrInput!!
        val request = ActionRequest(
            actionId = "a", toolCallId = "c", observationGeneration = obs.generation,
            target = ActionTarget(input.ref, pkg, 10, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null, displayId = 4),
            params = ActionParams.SetTextAt(500, 2340, "新的草稿"), deadline = 0L,
        )
        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(request, obs))
        assertEquals("新的草稿", request.params.let { (it as ActionParams.SetTextAt).text })
    }

    @Test
    fun boundsStayInDisplayPixels() {
        val obs = OcrObservation.from(tree(), tree().windows.single(), listOf(line("发送", 2300, 2380)))
        assertEquals(Bounds(100, 2300, 900, 2380), obs.elements.single().bounds)
        assertEquals(4, obs.elements.single().displayId)
    }
}
