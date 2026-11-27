package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.ContextKind
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Part
import dev.pocketagent.memory.MemoryEdit
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemoryPersistence
import dev.pocketagent.memory.MemorySource
import dev.pocketagent.memory.MemoryStore
import dev.pocketagent.memory.MemoryBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6b / MEM01: memory as material for the current goal, through the loop's own context layer.
 *
 * The three sentences this pins, in the order the acceptance names them:
 *  1. a memory the owner asked for is in the **memory** context the loop sends, next to the goal, not in a second
 *     channel the loop would have to know about;
 *  2. after 忘掉, the next request does not contain it — and this is checked against a block that was rendered *before*
 *     the forget, which is the case a cached string gets wrong;
 *  3. 撤销 puts it back, and the next request has it again.
 *
 * The store is the real `MemoryStore` over an in-memory persistence: what is under test is the memory path, not the
 * cipher (`EncryptedMemoryFileTest` owns that).
 */
class MikaMemoryPinningTest {

    private class File : MemoryPersistence {
        var items: List<MemoryItem> = emptyList()
        override fun load(): List<MemoryItem> = items
        override fun save(items: List<MemoryItem>) { this.items = items }
        override val brokenAside: String? = null
    }

    private var now = 1_000L
    private val persistence = File()
    private val store = MemoryStore(persistence, clock = { now++ }).also { it.load() }

    private fun goal(owner: String = "在京东查一下 m6mini 的价格", title: String = "查 m6mini 在京东的价格") =
        MikaGoalPinning.Goal(
            title = title,
            app = "京东",
            pkg = "com.jingdong.app.mall",
            steps = listOf("搜索 m6mini", "看价格"),
            owner = owner,
        )

    private fun remember(content: String, app: String? = null) {
        val edit = store.remember(content, quote = "记住$content", kind = MemoryKind.Fact, appPackage = app)
        assertTrue("stored: $edit", edit is MemoryEdit.Stored)
    }

    // --- the layer ---------------------------------------------------------------------------------------------

    /** MEM01: the block travels as `ContextKind.Memory`, the kind upstream pins and never clips. */
    @Test
    fun memoryGoesInAsTheLoopsOwnMemoryLayer() {
        remember("查京东价格时先看商品详情页顶部")
        val block = MikaMemoryPinning.block({ store.all() }, MikaMemoryPinning.goalText(goal()))
        assertNotNull(block.text)
        val message = MikaMemoryPinning.message(block)
        assertNotNull(message)
        message!!
        assertEquals("a context message is Mika's, not the owner's", Author.Mika, message.author)
        assertEquals(ContextKind.Memory, ContextBuilder.kindOf(message))
        // And the body is the memory itself, not a re-render of it.
        assertTrue(ContextBuilder.bodyOf(message).orEmpty().contains("商品详情页顶部"))
    }

    /** A task with no memories produces no message at all, rather than an empty envelope on every turn. */
    @Test
    fun noMemoriesMeansNoMessage() {
        val block = MikaMemoryPinning.block({ store.all() }, MikaMemoryPinning.goalText(goal()))
        assertNull(block.text)
        assertNull(MikaMemoryPinning.message(block))
    }

    /** The block is the same text `PlanContext.memory` already carried, so the two paths cannot drift. */
    @Test
    fun theLoopAndThePlannerSeeTheSameSentence() {
        remember("外卖默认不要辣")
        val text = MikaMemoryPinning.goalText(goal())
        val forLoop = MikaMemoryPinning.block({ store.all() }, text).text
        val forPlanner = MikaMemoryForPlanner.forPlanner({ store.all() }, text)
        assertEquals(forPlanner, forLoop)
    }

    /** The goal, not the last sentence: a bare "m6mini" would not match the note about where prices are. */
    @Test
    fun theQueryIsTheResolvedGoalNotTheLastSentence() {
        remember("京东的价格在商品详情页顶部")
        val full = MikaMemoryPinning.goalText(goal())
        assertTrue("the goal text carries the app: $full", full.contains("京东"))
        assertTrue("and the item: $full", full.contains("m6mini"))
        val block = MikaMemoryPinning.block({ store.all() }, full)
        assertTrue("the note is found through the goal", block.text.orEmpty().contains("商品详情页顶部"))
        // The bare sentence alone (the JD01 defect) does not carry enough to match.
        val bare = MikaMemoryPinning.block({ store.all() }, "m6mini")
        assertFalse("a bare noun must not be what retrieval runs on", bare.text.orEmpty().contains("商品详情页顶部"))
    }

    // --- forget ------------------------------------------------------------------------------------------------

    /** MEM01: 忘记以后，下一轮绝不能再召回. Checked against a block rendered before the forget. */
    @Test
    fun aForgottenMemoryIsNotInTheBlockRenderedBeforeTheForget() {
        remember("我的工位在 12 楼 B 区")
        val text = MikaMemoryPinning.goalText(goal(owner = "我的工位在哪", title = "找工作位"))
        val stale = MikaMemoryPinning.block({ store.all() }, text)
        assertTrue("held before the forget", stale.text.orEmpty().contains("12 楼"))

        val forgotten = store.forget("工位")
        assertTrue("the forget matched", forgotten is MemoryEdit.Forgotten)
        val item = (forgotten as MemoryEdit.Forgotten).item

        // The stale block no longer describes the store: this is what a caller must check before sending one.
        assertFalse(
            "a block whose memory was forgotten is not fresh",
            MikaMemoryPinning.fresh(stale, store.all()),
        )
        // And re-rendering the same request finds nothing.
        val next = MikaMemoryPinning.block({ store.all() }, text)
        assertFalse("the next request must not contain it", next.text.orEmpty().contains(MikaMemoryPinning.mustNotRecur(item)))
    }

    @Test
    fun aBlockWithNothingToSayIsAlwaysFresh() {
        val empty = MikaMemoryPinning.block({ store.all() }, "anything")
        assertNull(empty.text)
        assertTrue(MikaMemoryPinning.fresh(empty, store.all()))
    }

    /** A hand-built block that skipped the store read cannot be checked, so it is refused rather than sent. */
    @Test
    fun aBlockWithTextButNoIdsIsNotFresh() {
        assertFalse(MikaMemoryPinning.fresh(MemoryBlock("1. something", emptyList()), store.all()))
    }

    @Test
    fun aBlockIsFreshWhileEveryMemoryItUsedIsStillThere() {
        remember("外卖默认不要辣")
        val block = MikaMemoryPinning.block({ store.all() }, "点外卖")
        assertTrue(block.usedIds.isNotEmpty())
        assertTrue(MikaMemoryPinning.fresh(block, store.all()))
        // Removing something it did not use leaves it fresh.
        remember("我妈的电话是 138 0000 0000")
        assertTrue("a new memory does not invalidate an old block", MikaMemoryPinning.fresh(block, store.all()))
    }

    // --- undo --------------------------------------------------------------------------------------------------

    /** MEM01: 撤销能恢复 —— and the restored memory is in the next request. */
    @Test
    fun undoBringsItBackAndTheNextRequestHasIt() {
        remember("我的工位在 12 楼 B 区")
        val text = MikaMemoryPinning.goalText(goal(owner = "我的工位在哪", title = "找工作位"))
        val forgotten = store.forget("工位") as MemoryEdit.Forgotten
        assertFalse(MikaMemoryPinning.block({ store.all() }, text).text.orEmpty().contains("12 楼"))

        val undone = store.undo(forgotten.undo)
        assertTrue("the undo restored it: $undone", undone is MemoryEdit.Stored)
        assertTrue(
            "and the next request has it again",
            MikaMemoryPinning.block({ store.all() }, text).text.orEmpty().contains("12 楼"),
        )
    }

    /** An expired token restores nothing, and the next request stays clean. */
    @Test
    fun anExpiredUndoRestoresNothing() {
        remember("我的工位在 12 楼 B 区")
        val forgotten = store.forget("工位") as MemoryEdit.Forgotten
        // The window is real time read through the injected clock: move past it.
        now += MemoryStore.UNDO_WINDOW_MS + 1
        val late = store.undo(forgotten.undo)
        assertFalse("an expired undo is refused: $late", late is MemoryEdit.Stored)
        assertFalse(MikaMemoryPinning.block({ store.all() }, "工位").text.orEmpty().contains("12 楼"))
    }

    // --- the existing constraints are untouched ----------------------------------------------------------------

    /** A memory is matched to the task's app first: the same words about two apps pick the right one. */
    @Test
    fun aMemoryAboutTheTasksAppIsPreferred() {
        // Same words, two apps: the task's own app must win the slot, because that is the one the screen will show.
        remember("付款默认用货到付款", app = "com.jingdong.app.mall")
        remember("付款默认用余额", app = "com.taobao.taobao")
        val block = MikaMemoryPinning.block({ store.all() }, "下单付款", appPackage = "com.jingdong.app.mall")
        val text = block.text.orEmpty()
        val jd = text.indexOf("货到付款")
        val tb = text.indexOf("余额")
        assertTrue("the task's own app is in the block: $text", jd >= 0)
        assertTrue("and comes first ($jd vs $tb): $text", tb < 0 || jd < tb)
    }

    /** The trace line names ids and lengths, never the sentence: the trace is a file this app writes. */
    @Test
    fun theTraceLineCarriesNoMemoryText() {
        remember("我妈的电话是 138 0000 0000")
        store.setPinned(store.all().first().id, true)
        val block = MikaMemoryPinning.block({ store.all() }, "我妈电话")
        val line = MikaMemoryForPlanner.traceLine(block)
        assertNotNull(line)
        assertFalse("no content in the trace: $line", line!!.contains("138"))
        assertTrue("it still says the block went", line.contains("ids="))
    }

    @Test
    fun anEmptyBlockHasNoTraceLine() {
        assertNull(MikaMemoryForPlanner.traceLine(MikaMemoryPinning.block({ store.all() }, "anything")))
    }

    /** The reader is called per build: a memory stored between two builds is visible to the second. */
    @Test
    fun theReaderIsCalledOnEveryBuild() {
        var calls = 0
        MikaMemoryPinning.block({ calls++; store.all() }, "x")
        MikaMemoryPinning.block({ calls++; store.all() }, "x")
        assertEquals(2, calls)
    }
}
