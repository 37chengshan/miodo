package dev.pocketagent.appui.f1

import android.content.Context
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.markdown.MarkdownModel
import dev.pocketagent.appui.markdown.MdBlock
import dev.pocketagent.appui.ui.BubbleActions
import dev.pocketagent.appui.ui.BubbleMenu
import dev.pocketagent.appui.ui.accessibilityActions
import dev.pocketagent.appui.ui.bubbleMenuItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F1MarkdownAndBubbleTest {

    @Test
    fun markdownParsesGfmTaskListsAndRendersPlainTextCheckboxes() {
        val md = """
            - [ ] 待办事项
            - [x] 已完成 **加粗**
            - [X] 大写勾选
        """.trimIndent()
        val blocks = MarkdownModel.parse(md)
        val list = blocks.single() as MdBlock.ListBlock
        assertEquals(listOf(false, true, true), list.checked)
        assertEquals(3, list.items.size)
        val firstPara = list.items[0].single() as MdBlock.Para
        assertEquals("待办事项", firstPara.spans.single().text)
        val secondPara = list.items[1].single() as MdBlock.Para
        assertEquals("已完成 ", secondPara.spans[0].text)
        assertTrue(secondPara.spans[1].bold)
        assertEquals("加粗", secondPara.spans[1].text)

        val plain = MarkdownModel.toPlainText(md)
        assertTrue(plain.contains("• [ ] 待办事项"))
        assertTrue(plain.contains("• [x] 已完成 加粗"))
        assertTrue(plain.contains("• [x] 大写勾选"))
    }

    @Test
    fun ordinaryListsLeaveCheckedEmptyWithoutFalsePositive() {
        val md = """
            - 普通条目
            - 第二条
        """.trimIndent()
        val list = MarkdownModel.parse(md).single() as MdBlock.ListBlock
        assertTrue(list.checked.isEmpty())
        assertFalse(MarkdownModel.toPlainText(md).contains("[ ]"))
    }

    @Test
    fun bubbleMenuUsesDistinctGlyphsAndLocalizedAccessibilityActions() {
        val actions = BubbleActions(
            reply = {},
            copy = {},
            selectText = {},
            editAndResend = {},
            askAgain = {},
            readAloud = {},
            speak = {},
            saveAsShortcut = {},
            share = {},
        )
        val items = bubbleMenuItems(actions)
        assertEquals(9, items.size)
        assertEquals(9, items.map { it.second }.distinct().size)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val a11yLabels = accessibilityActions(actions, context = ctx).map { it.label }
        assertEquals(9, a11yLabels.size)
        assertTrue(a11yLabels.all { it.isNotBlank() })
        assertTrue(a11yLabels.none { it.contains("React", ignoreCase = true) })
        assertNull(accessibilityActions(BubbleActions()).firstOrNull())
    }

    @Test
    fun sampleHoleBoundsReadsLatestCoordinatesLazily() {
        var box = IntRect(10, 200, 310, 280)
        val fn = { box }
        assertEquals(200, BubbleMenu.sampleHoleBounds(fn)?.top)
        box = IntRect(10, 90, 310, 170)
        assertEquals(90, BubbleMenu.sampleHoleBounds(fn)?.top)
    }
}
