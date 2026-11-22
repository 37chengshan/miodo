package dev.pocketagent.agent.display.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

/** Mika 3f83a39b's case (Apache-2.0): plenty of named text, one unnamed control, no OCR. */
class TreeQualityTest {
    private fun screen(nodes: List<OcrNode>) = OcrScreen(nodes, width = 1080, height = 2400, hasWindow = true)

    @Test
    fun aRichNamedTreeIsNotDowngradedByAnUnlabeledControl() {
        // A product page: many named titles and prices, one unnamed clickable (an icon button).
        val rich = (1..65).map { i -> OcrNode(listOf(50, 100 + i * 30, 900, 120 + i * 30), text = "商品$i") }
        val unnamed = OcrNode(listOf(0, 0, 1080, 80), clickable = true)
        assertEquals(TreeCheck(TreeQuality.Adequate), TreeAdequacy.ofTree(screen(rich + unnamed)))
    }

    @Test
    fun aSparseTreeWithOnlyUnnamedControlsStillReadsTheScreen() {
        val few = (1..5).map { i -> OcrNode(listOf(50, 100 + i * 30, 900, 120 + i * 30), text = "行$i") }
        val unnamed = OcrNode(listOf(0, 0, 1080, 80), clickable = true)
        assertEquals(TreeCheck(TreeQuality.Partial, "unlabeled_controls"), TreeAdequacy.ofTree(screen(few + unnamed)))
    }
}
