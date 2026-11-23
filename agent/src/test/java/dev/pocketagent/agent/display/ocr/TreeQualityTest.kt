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
        assertEquals(TreeQuality.Adequate, TreeAdequacy.ofTree(screen(rich + unnamed)).quality)
    }

    @Test
    fun manyUnnamedControlsBesideRichTextAreStillMissingAPiece() {
        // 11-22 (OCR): the exemption is for a few unnamed controls, not thirty.
        val rich = (1..20).map { i -> OcrNode(listOf(50, 100 + i * 30, 900, 120 + i * 30), text = "商品$i") }
        val unnamed = (1..30).map { i -> OcrNode(listOf(i * 30, 2000, i * 30 + 20, 2020), clickable = true) }
        assertEquals(TreeQuality.Partial, TreeAdequacy.ofTree(screen(rich + unnamed)).quality)
    }

    @Test
    fun textOcrFindsOutsideAnExemptedTreeOverturnsIt() {
        val rich = (1..20).map { i -> OcrNode(listOf(50, 100 + i * 30, 900, 120 + i * 30), text = "商品$i") }
        val tree = TreeAdequacy.ofTree(screen(rich + OcrNode(listOf(0, 0, 1080, 80), clickable = true)))
        val missing = (1..3).map { VisibleTextLine("缺$it", listOf(0, 2100 + it * 40, 300, 2130 + it * 40)) }
        assertEquals(TreeCheck(TreeQuality.Partial, "text_outside_tree"), TreeAdequacy.withText(tree, missing))
        assertEquals("fewer lines leave it adequate", TreeQuality.Adequate, TreeAdequacy.withText(tree, missing.take(2)).quality)
    }

    @Test
    fun aSparseTreeWithOnlyUnnamedControlsStillReadsTheScreen() {
        val few = (1..5).map { i -> OcrNode(listOf(50, 100 + i * 30, 900, 120 + i * 30), text = "行$i") }
        val unnamed = OcrNode(listOf(0, 0, 1080, 80), clickable = true)
        assertEquals(TreeCheck(TreeQuality.Partial, "unlabeled_controls"), TreeAdequacy.ofTree(screen(few + unnamed)))
    }
}
