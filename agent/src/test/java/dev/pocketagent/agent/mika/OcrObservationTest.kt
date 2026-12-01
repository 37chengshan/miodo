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

    @Test
    fun rightAlignedMultilineChineseBubbleClustersWithoutSpuriousSpaces() {
        val obs = OcrObservation.from(
            tree(),
            tree().windows.single(),
            listOf(
                line("妈妈", 80, 160, 300, 700),
                line("请帮我把明早九点的", 500, 550, 340, 1020),
                line("会议改到十点半谢谢", 565, 615, 340, 1020),
                line("好的", 630, 680, 340, 480),
                line("明天见", 2300, 2380, 100, 820),
            ),
        )
        val outBubbles = obs.elements.filter { it.chatEvidence?.startsWith("out:") == true }
        assertEquals(1, outBubbles.size)
        assertEquals("请帮我把明早九点的会议改到十点半谢谢好的", outBubbles.single().label)
        assertEquals(Bounds(340, 500, 1020, 680), outBubbles.single().bounds)
    }

    @Test
    fun twoSeparateShortOutgoingBubblesAreNotMergedAndChatTextCannotSpoofTitle() {
        // Screen lacks a top-bar title; chat bubble in middle must NOT become ocr:title.
        val noHeader = OcrObservation.from(
            tree(),
            tree().windows.single(),
            listOf(
                line("10:30", 30, 70, 20, 140),
                line("微信号：fake-id", 600, 650, 80, 520),
                line("在吗", 800, 850, 820, 1020),
                line("睡了吗", 900, 950, 780, 1020),
                line("以下为新消息", 1000, 1040, 380, 700),
                line("草稿输入", 2300, 2380, 100, 820),
            ),
        )
        assertTrue("mid-screen text must not become ocr:title", noHeader.elements.none { it.ref == "ocr:title" })
        val outBubbles = noHeader.elements.filter { it.chatEvidence?.startsWith("out:") == true }
        assertEquals(2, outBubbles.size)
        assertEquals(listOf("在吗", "睡了吗"), outBubbles.map { it.label })
    }

    @Test
    fun weakTreeAndNonOwnedFallbackWindowEnrichViaOcrMedia() = kotlinx.coroutines.runBlocking {
        val raw = tree().copy(
            elements = listOf(
                dev.pocketagent.contracts.Element(
                    ref = "decor",
                    role = ElementRole.IMAGE,
                    label = null,
                    pkg = pkg,
                    windowId = 10,
                    bounds = Bounds(0, 0, 50, 50),
                    displayId = 4,
                ),
            ),
        )
        val media = ScreenObservationMedia(
            captureFrame = { CapturedScreenFrame(ByteArray(4), windowWidth = 1080, windowHeight = 2400) },
            ocrRead = {
                listOf(
                    line("妈妈", 80, 160, 300, 700),
                    line("明天见", 2300, 2380, 100, 820),
                )
            },
        )
        val enriched = OcrObservation.enrich(raw, media)
        assertNotNull(enriched)
        assertEquals("ocr", enriched!!.channel)
        assertEquals("妈妈", enriched.elements.first { it.ref == "ocr:title" }.label)
    }

    @Test
    fun multilineChineseOcrInputJoinsWithoutSpacesAndAdjacentShortBubblesStaySeparate() {
        val obs = OcrObservation.from(
            tree(),
            tree().windows.single(),
            listOf(
                line("妈妈", 80, 160, 300, 700),
                line("好的没问题，马上", 500, 550, 640, 1020),
                line("好的", 570, 620, 880, 1020),
                line("今天开会吗", 700, 750, 720, 1020),
                line("下午1:24", 770, 810, 460, 620),
                line("上午10:30", 830, 870, 460, 620),
                line("11月30日 13:24", 890, 930, 410, 670),
                line("请帮我把明天上午九点的", 2240, 2290, 100, 820),
                line("会议改到十点半", 2300, 2350, 100, 600),
            ),
        )
        // C6a: multi-line Chinese ocrInput joins without spurious spaces.
        assertEquals("请帮我把明天上午九点的会议改到十点半", obs.ocrInput?.value)

        // C6c & C6d: distinct short bubbles (different left edges) stay separate, and centered Chinese timestamps
        // are excluded from outgoing bubbles.
        val outBubbles = obs.elements.filter { it.chatEvidence?.startsWith("out:") == true }
        assertEquals(listOf("好的没问题，马上", "好的", "今天开会吗"), outBubbles.map { it.label })
        assertTrue(obs.elements.none { it.label == "今天开会吗下午1:24" })
    }

    @Test
    fun centeredAfternoonTimestampIsExcludedEvenWhenNoLeftAlignedBubblesExist() {
        val obs = OcrObservation.from(
            tree(),
            tree().windows.single(),
            listOf(
                line("妈妈", 80, 160, 300, 700),
                line("今天开会吗", 600, 650, 720, 1020),
                line("下午1:24", 670, 710, 460, 620),
                line("好的", 730, 780, 860, 1020),
            ),
            inferInputFromText = false,
        )
        val outBubbles = obs.elements.filter { it.chatEvidence?.startsWith("out:") == true }
        assertEquals(listOf("今天开会吗", "好的"), outBubbles.map { it.label })
    }

    @Test
    fun offsetWindowUsesRelativeWidthForOutgoingBubbleClusteringAndDigestReflectsContent() {
        val window = Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)
        val raw = tree()
        val lines = listOf(
            line("妈妈", 80, 160, 700, 1100),
            line("这是右对齐的第一行很长的消息内容", 500, 550, 1020, 1460),
            line("第二行继续", 565, 615, 1020, 1260),
            line("对方消息", 700, 750, 420, 680),
        )
        val obs = OcrObservation.from(raw, window, lines, inferInputFromText = false)
        val outBubbles = obs.elements.filter { it.chatEvidence?.startsWith("out:") == true }
        assertEquals(listOf("这是右对齐的第一行很长的消息内容第二行继续"), outBubbles.map { it.label })
        val d1 = OcrObservation.frameDigest(lines, window, generation = 3L, contentVersion = 3L)
        val d2 = OcrObservation.frameDigest(lines.dropLast(1), window, generation = 3L, contentVersion = 3L)
        assertTrue(d1 != d2)
    }

    @Test
    fun chineseGeneralPunctuationJoinsWithoutSpuriousSpacesAcrossWrappedLines() {
        val obs = OcrObservation.from(
            tree(),
            tree().windows.single(),
            listOf(
                line("妈妈", 80, 160, 300, 700),
                line("请确认“", 480, 530, 320, 1020),
                line("明天见”", 545, 595, 320, 620),
                line("项目——", 640, 690, 320, 1020),
                line("评审开始", 705, 755, 320, 680),
                line("请准时…", 800, 850, 320, 1020),
                line("张三·李四", 865, 915, 320, 700),
                line("张三·", 2240, 2290, 100, 820),
                line("李四“明天见”", 2300, 2350, 100, 700),
            ),
        )
        assertEquals("张三·李四“明天见”", obs.ocrInput?.value)
        val outBubbles = obs.elements.filter { it.chatEvidence?.startsWith("out:") == true }.map { it.label }
        assertEquals(
            listOf("请确认“明天见”", "项目——评审开始", "请准时…张三·李四"),
            outBubbles,
        )
    }
}
