package dev.pocketagent.memory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4a: what one plan gets told about the owner.
 *
 * Two things are under test and both are about *not* paying for a cleverer answer: the block is capped (so a store of
 * hundreds cannot crowd out the screen and the request), and it is stable (so the same request against the same store
 * produces the same bytes, which is what a provider's prefix cache hits on).
 */
class MemoryContextTest {

    private fun item(
        id: String,
        content: String,
        kind: MemoryKind = MemoryKind.Fact,
        appPackage: String? = null,
        pinned: Boolean = false,
        updatedAt: Long = 1_700_000_000_000L,
    ) = MemoryItem(
        id = id,
        kind = kind,
        content = content,
        keywords = Tokenize.keywords(content),
        source = MemorySource(quote = "记住$content", conversationId = "main", atMs = updatedAt),
        appPackage = appPackage,
        pinned = pinned,
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test
    fun anEmptyStoreProducesNoBlockAtAll() {
        // Not an empty string: a blank line is still a byte that changes when a store happens to be empty, and that
        // byte sits in the middle of the prompt's cached prefix.
        assertTrue(MemoryContext.build(emptyList(), "点外卖").isEmpty)
        assertNull(MemoryContext.build(emptyList(), "点外卖").text)
    }

    @Test
    fun aRelevantMemoryIsIncludedWithTheHeaderThatSaysItMayBeStale() {
        val block = MemoryContext.build(listOf(item("a", "以后点外卖默认不要辣")), goal = "帮我点一份外卖")
        val text = assertNotNull(block.text)
        assertTrue(text!!.contains("asked you to remember"), "the model is told where these come from: $text")
        assertTrue(text.contains("may be out of date"), "and that the owner's words win: $text")
        assertTrue(text.contains("不要辣"))
        assertEquals(listOf("a"), block.usedIds)
    }

    @Test
    fun anUnrelatedMemoryIsNotInjected() {
        // A blocking rule: injecting a marginally-related memory costs prompt space and can mislead the model.
        val block = MemoryContext.build(
            listOf(item("a", "以后点外卖默认不要辣"), item("b", "我生日是三月十二号")),
            goal = "打开设置看看 Wi-Fi",
        )
        assertTrue(block.isEmpty, "nothing relevant: ${block.text}")
    }

    @Test
    fun pinnedMemoriesAreInjectedWhateverTheRequestSays() {
        // That is what pinning means, and what the memory page's switch promises.
        val block = MemoryContext.build(
            listOf(item("a", "我对花生过敏", pinned = true), item("b", "我生日是三月十二号")),
            goal = "打开设置看看 Wi-Fi",
        )
        assertNotNull(block.text)
        assertTrue(block.text!!.contains("花生过敏"))
    }

    @Test
    fun aMemoryAboutTheTaskAppComesFirst() {
        // Both overlap the request; the one about the app being driven is the one that is likely to matter.
        val block = MemoryContext.build(
            listOf(
                item("other", "抖音默认静音提交评论", appPackage = "com.ss.android.ugc.aweme"),
                item("this", "饿了么默认不要辣", appPackage = "me.ele"),
            ),
            goal = "提交评论",
            appPackage = "me.ele",
        )
        val lines = assertNotNull(block.text)!!.lines()
        val thisAt = lines.indexOfFirst { it.contains("饿了么") }
        val otherAt = lines.indexOfFirst { it.contains("抖音") }
        assertTrue(thisAt >= 0, "the app's own memory is in the block: ${block.text}")
        if (otherAt >= 0) assertTrue(thisAt < otherAt, "and it comes first: ${block.text}")
    }

    @Test
    fun theSameRequestAgainstTheSameStoreProducesTheSameBytes() {
        // Prefix caching: a block that reordered itself between two identical calls would invalidate everything
        // after it in the prompt.
        val items = listOf(
            item("a", "以后点外卖默认不要辣", updatedAt = 3L),
            item("b", "点外卖不要香菜", updatedAt = 2L),
            item("c", "外卖到楼下放前台", updatedAt = 1L),
        )
        val first = MemoryContext.build(items, "帮我点一份外卖").text
        val second = MemoryContext.build(items.shuffled(), "帮我点一份外卖").text
        assertEquals(first, second, "the order does not depend on the input order")
    }

    @Test
    fun theBlockCarriesAtMostTheCap() {
        val items = (1..40).map { item("m$it", "外卖备注第 $it 条：不要辣，多放醋，餐具一份") }
        val block = MemoryContext.build(items, "帮我点外卖")
        val lines = assertNotNull(block.text)!!.lines().filter { it.matches(Regex("""\d+\. .*""")) }
        assertTrue(lines.size <= MemoryContext.MAX_ITEMS, "at most ${MemoryContext.MAX_ITEMS}: ${lines.size}")
    }

    @Test
    fun theBlockFitsTheCharacterBudget() {
        // Ten long memories would be far past the budget; the tail is dropped rather than the prompt being blown.
        val items = (1..10).map { item("m$it", "外卖备注：".padEnd(2) + "不要辣".repeat(40) + " #$it") }
        val block = MemoryContext.build(items, "帮我点外卖")
        val text = assertNotNull(block.text)
        assertTrue(text!!.length <= MemoryContext.MAX_CHARS, "budget: ${text.length}")
        assertTrue(text.lines().size > 1, "but something survives")
    }

    @Test
    fun aMemoryTooLongToFitAnyBlockIsSimplyNotInjected() {
        val huge = item("huge", "很".repeat(MemoryContext.MAX_CHARS + 10))
        assertTrue(MemoryContext.build(listOf(huge), "随便").isEmpty)
    }

    @Test
    fun preferenceAndFactBothAppearBecauseTheModelReadsThemAlike() {
        // The two kinds exist for the page's grouping, not for the prompt: a separate header would cost bytes for
        // no behavioural difference, since the owner said both.
        val block = MemoryContext.build(
            listOf(
                item("p", "以后点外卖默认不要辣", kind = MemoryKind.Preference),
                item("f", "我妈电话是 13812345678", kind = MemoryKind.Fact),
            ),
            goal = "帮我点外卖，顺便记一下电话",
        )
        val text = assertNotNull(block.text)!!
        assertFalse(text.contains("Preferences"), "no second header: $text")
        assertTrue(text.contains("不要辣"))
    }

    @Test
    fun aBlankGoalStillInjectsPinnedMemoriesOnly() {
        // A caller with no goal (a scheduled run before its first sentence) still gets what the owner pinned; the
        // scored part has nothing to score against.
        val block = MemoryContext.build(
            listOf(item("a", "我对花生过敏", pinned = true), item("b", "我妈电话是 13812345678")),
            goal = "",
        )
        val text = assertNotNull(block.text)!!
        assertTrue(text.contains("花生过敏"))
        assertFalse(text.contains("13812345678"), "nothing is scored against an empty goal: $text")
    }

    private fun <T> assertNotNull(value: T?): T? {
        org.junit.jupiter.api.Assertions.assertNotNull(value)
        return value
    }
}
