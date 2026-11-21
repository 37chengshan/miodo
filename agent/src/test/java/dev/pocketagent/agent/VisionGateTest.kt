package dev.pocketagent.agent

import dev.pocketagent.agent.vision.VisionGate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W1e: when a screenshot may be sent to a vision model.
 *
 * Two things must hold, and both are cheaper to get wrong than right:
 *
 *  - **a protected screen is never sent**, whatever else is unknown about it — a missing tree is exactly what a
 *    protected screen looks like, so "the tree was empty" must never be the reason a password page is photographed;
 *  - **nothing is sent when a cheap channel could answer**, because a picture costs money and hands the owner's
 *    screen to a third party.
 */
class VisionGateTest {

    private fun facts(
        protected: Boolean = false,
        treeAdequate: Boolean = false,
        wanted: String? = "发送",
        ocr: List<String> = emptyList(),
        enabled: Boolean = true,
    ) = VisionGate.Facts(protected, treeAdequate, wanted, ocr, enabled)

    @Test
    fun aBlankTreeWithNoOcrAnswerIsWorthAPicture() {
        assertEquals(VisionGate.Verdict.Send, VisionGate.decide(facts()))
    }

    @Test
    fun aProtectedScreenIsNeverSentEvenWhenTheTreeIsEmpty() {
        // The case the whole rule exists for. A password page's tree is withheld, so it looks exactly like a screen
        // worth photographing; the privacy rule has to come before the usefulness rule.
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.PROTECTED),
            VisionGate.decide(facts(protected = true, treeAdequate = false)),
        )
        // Even with the owner's switch on and nothing else to go on.
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.PROTECTED),
            VisionGate.decide(facts(protected = true, treeAdequate = false, wanted = null, ocr = emptyList())),
        )
    }

    @Test
    fun aProtectedScreenIsNotSentEvenIfItWouldHaveHelped() {
        // "It would have helped" is not a reason to override the privacy rule.
        val v = VisionGate.decide(facts(protected = true, treeAdequate = false, wanted = "密码", ocr = listOf("别的")))
        assertEquals(VisionGate.Verdict.Skip(VisionGate.Reason.PROTECTED), v)
    }

    @Test
    fun aUsableTreeNeverSpendsAPicture() {
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.TREE_SUFFICIENT),
            VisionGate.decide(facts(treeAdequate = true)),
        )
    }

    @Test
    fun ocrThatAlreadyFoundTheTextNeverSpendsAPicture() {
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.OCR_SUFFICIENT),
            VisionGate.decide(facts(wanted = "发送", ocr = listOf("取消", "发送给妈妈"))),
        )
    }

    @Test
    fun ocrThatRanButDidNotAnswerIsNotSufficient() {
        // "OCR saw words" is not "OCR answered the question", and the difference is a screenshot.
        assertEquals(
            VisionGate.Verdict.Send,
            VisionGate.decide(facts(wanted = "发送", ocr = listOf("取消", "返回"))),
        )
    }

    @Test
    fun ocrWithoutAQuestionNeverCountsAsAnAnswer() {
        // A loop with no wanted text is exactly the case that needs a look; treating any OCR output as sufficient
        // would mean the picture is never sent when it is most needed.
        assertEquals(VisionGate.Verdict.Send, VisionGate.decide(facts(wanted = null, ocr = listOf("一些字"))))
        assertEquals(VisionGate.Verdict.Send, VisionGate.decide(facts(wanted = "  ", ocr = listOf("一些字"))))
    }

    @Test
    fun theSwitchOffMeansNothingIsEverSent() {
        // Checked before everything: the owner's setting is not a hint.
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.DISABLED),
            VisionGate.decide(facts(enabled = false)),
        )
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.DISABLED),
            VisionGate.decide(facts(enabled = false, protected = true)),
        )
    }

    @Test
    fun theAnswerIsCaseInsensitive() {
        assertEquals(
            VisionGate.Verdict.Skip(VisionGate.Reason.OCR_SUFFICIENT),
            VisionGate.decide(facts(wanted = "send", ocr = listOf("SEND"))),
        )
    }

    @Test
    fun everySkipCarriesAReasonSoNothingInventsItsOwnWording() {
        // The caller reports the existing handback word; a bare "skipped" would send the owner nowhere.
        val skips = listOf(
            VisionGate.decide(facts(enabled = false)),
            VisionGate.decide(facts(protected = true)),
            VisionGate.decide(facts(treeAdequate = true)),
            VisionGate.decide(facts(wanted = "x", ocr = listOf("x"))),
        )
        assertEquals(4, skips.filterIsInstance<VisionGate.Verdict.Skip>().size)
    }
}
