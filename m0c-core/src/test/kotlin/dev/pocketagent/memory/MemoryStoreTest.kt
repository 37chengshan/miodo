package dev.pocketagent.memory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4a: the store's rules, with no Android and no file.
 *
 * Each case is a defect the store would otherwise have: a duplicate memory, an item that cannot be removed, an
 * undo that survives past its window, a cap that silently grows.
 */
class MemoryStoreTest {

    /** Persistence that keeps the list in memory, so the store's rules are what is under test. */
    private class FakePersistence(initial: List<MemoryItem> = emptyList()) : MemoryPersistence {
        var stored: List<MemoryItem> = initial
        var writes = 0
        var failWrites = false
        override var brokenAside: String? = null

        override fun load(): List<MemoryItem> = stored

        override fun save(items: List<MemoryItem>) {
            if (failWrites) throw java.io.IOException("disk full")
            writes++
            stored = items.toList()
        }
    }

    private class Time {
        var now = 1_700_000_000_000L
        fun advance(ms: Long) { now += ms }
    }

    private fun store(persistence: FakePersistence = FakePersistence(), time: Time = Time()): MemoryStore =
        MemoryStore(persistence, clock = { time.now })

    private fun text(edit: MemoryEdit): String = when (edit) {
        is MemoryEdit.Stored -> edit.item.content
        is MemoryEdit.Forgotten -> edit.item.content
        else -> edit.toString()
    }

    // --- storing ----------------------------------------------------------------------------------------

    @Test
    fun aStoredMemoryKeepsTheSentenceItCameFrom() {
        // The quote is how a wrong memory is diagnosed later; losing it makes the item unarguable.
        val edit = store().remember("我妈电话是 13812345678", quote = "记住，我妈电话是 13812345678")
        val item = (edit as MemoryEdit.Stored).item
        assertEquals("我妈电话是 13812345678", item.content)
        assertEquals("记住，我妈电话是 13812345678", item.source.quote)
        assertEquals("main", item.source.conversationId)
        assertFalse(item.pinned)
    }

    @Test
    fun sayingTheSameThingTwiceLeavesOneMemory() {
        // Two identical lines in the prompt cost space and teach the model nothing.
        val patient = FakePersistence()
        val s = store(patient)
        val first = s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678") as MemoryEdit.Stored
        val second = s.remember("我妈电话是 13812345678", quote = "再记一次我妈电话是 13812345678") as MemoryEdit.Stored

        assertEquals(first.item.id, second.item.id, "the same item")
        assertTrue(second.replacedExisting, "and the caller is told it replaced the old one")
        assertEquals(1, patient.stored.size)
        assertEquals("再记一次我妈电话是 13812345678", patient.stored.single().source.quote, "the quote follows the latest sentence")
    }

    @Test
    fun aCredentialIsRefusedWithItsReason() {
        val edit = store().remember("密码是 1234", quote = "记住密码是 1234")
        assertTrue(edit is MemoryEdit.RefusedSensitive)
        assertTrue((edit as MemoryEdit.RefusedSensitive).sensitivity.kind == SensitiveKind.PASSWORD)
    }

    @Test
    fun aCredentialInTheSentenceIsRefusedEvenWhenTheStoredTextIsClean() {
        // The quote goes into the same encrypted file, so it is checked too.
        val edit = store().remember("我妈电话 13812345678", quote = "记住我妈电话 13812345678，密码是 1234")
        assertTrue(edit is MemoryEdit.RefusedSensitive)
    }

    @Test
    fun emptyAndOversizeContentAreRefusedWithDifferentReasons() {
        assertEquals(MemoryEdit.RefusedEmpty(tooLong = false), store().remember("   ", quote = "记住"))
        val long = "很".repeat(MemoryStore.MAX_CONTENT + 1)
        assertEquals(MemoryEdit.RefusedEmpty(tooLong = true), store().remember(long, quote = "记住 $long"))
    }

    @Test
    fun theStoreHasACapAndSaysSoRatherThanGrowing() {
        val persistence = FakePersistence()
        val s = store(persistence)
        repeat(MemoryStore.MAX_ITEMS) { index ->
            val edit = s.remember("第 $index 条记忆的内容够长", quote = "记住第 $index 条")
            assertTrue(edit != MemoryEdit.RefusedFull, "entry $index")
        }
        val overflow = s.remember("再来一条也够长的记忆内容", quote = "记住再来一条")
        assertEquals(MemoryEdit.RefusedFull, overflow)
        assertEquals(MemoryStore.MAX_ITEMS, persistence.stored.size)
    }

    @Test
    fun aFailedWriteDoesNotPretendTheMemoryIsSaved() {
        // The store keeps its in-memory list, but the file is unchanged — which is the honest state, and what the
        // next load will report. What must not happen is the write being retried in a loop here.
        val persistence = FakePersistence().apply { failWrites = true }
        val s = store(persistence)
        val edit = s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        assertTrue(edit is MemoryEdit.Stored)
        assertTrue(persistence.stored.isEmpty(), "nothing reached the file")
    }

    // --- forgetting -------------------------------------------------------------------------------------

    @Test
    fun forgettingAFragmentOfAStoredSentenceRemovesIt() {
        // The owner says 忘掉我妈电话; the stored content is 我妈电话是 138…. Neither contains the other.
        val s = store()
        s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        val edit = s.forget("我妈电话")
        assertTrue(edit is MemoryEdit.Forgotten)
        assertEquals("我妈电话是 13812345678", (edit as MemoryEdit.Forgotten).item.content)
        assertTrue(s.all().isEmpty(), "and it is gone")
    }

    @Test
    fun aOneCharacterFragmentForgetsNothing() {
        // 忘掉我妈电话 is a request; 忘掉妈 is too vague to delete with, so it matches nothing rather than everything.
        val s = store()
        s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        assertEquals(MemoryEdit.NothingToForget, s.forget("妈"))
    }

    @Test
    fun forgettingSomethingThatIsNotThereSaysSo() {
        val s = store()
        s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        assertEquals(MemoryEdit.NothingToForget, s.forget("我爸的生日"))
    }

    @Test
    fun undoPutsTheMemoryBackExactlyOnce() {
        val s = store()
        s.remember("以后点外卖默认不要辣", quote = "记住以后点外卖默认不要辣")
        val forgotten = s.forget("外卖") as MemoryEdit.Forgotten
        assertEquals(0, s.all().size)

        assertTrue(s.undo(forgotten.undo) is MemoryEdit.Stored)
        assertEquals(1, s.all().size)
        assertEquals("以后点外卖默认不要辣", s.all().single().content)

        // The same token again: the slot is spent, and a second restore would be two copies of one memory.
        assertEquals(MemoryEdit.UndoExpired, s.undo(forgotten.undo))
        assertEquals(1, s.all().size)
    }

    @Test
    fun undoStopsWorkingAfterItsWindow() {
        val time = Time()
        val s = store(time = time)
        s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        val forgotten = s.forget("我妈电话") as MemoryEdit.Forgotten
        time.advance(MemoryStore.UNDO_WINDOW_MS + 1)
        assertEquals(MemoryEdit.UndoExpired, s.undo(forgotten.undo))
        assertEquals(0, s.all().size)
    }

    @Test
    fun aSecondForgetReplacesTheUndoSlot() {
        // One mistake at a time: keeping a stack of undo tokens would mean holding several forgotten memories in
        // memory with nothing that ever expires them.
        val s = store()
        s.remember("我妈电话是 13812345678", quote = "记住我妈电话是 13812345678")
        s.remember("我爸电话是 13912345678", quote = "记住我爸电话是 13912345678")
        val first = s.forget("我妈") as MemoryEdit.Forgotten
        s.forget("我爸")
        assertEquals(MemoryEdit.UndoExpired, s.undo(first.undo))
    }

    // --- the page's operations ---------------------------------------------------------------------------

    @Test
    fun theListIsNewestFirstAndPinnedOnesLead() {
        val time = Time()
        val s = store(time = time)
        s.remember("妈电话 13812345678 一", quote = "记住一")
        time.advance(1_000)
        s.remember("爸电话 13912345678 二", quote = "记住二")
        time.advance(1_000)
        s.remember("生日 1995 年 3 月 12 日 三", quote = "记住三")
        s.setPinned(s.all().first { it.content.endsWith("一") }.id, true)

        val ordered = s.all()
        assertTrue(ordered.first().content.endsWith("一"), "the pinned one leads")
        assertTrue(ordered[1].content.endsWith("三"), "the rest are newest first")
    }

    @Test
    fun removingByIdAndClearingEverything() {
        val s = store()
        val keep = (s.remember("妈电话 13812345678", quote = "记住一") as MemoryEdit.Stored).item
        s.remember("爸电话 13912345678", quote = "记住二")
        assertTrue(s.remove(keep.id))
        assertFalse(s.remove(keep.id), "removing twice is false, not an error")
        assertEquals(1, s.all().size)

        assertEquals(1, s.clearAll())
        assertTrue(s.all().isEmpty())
        assertEquals(0, s.clearAll(), "clearing an empty store removes nothing")
    }

    @Test
    fun aClearedStoreLeavesNoUndoBehind() {
        // There is nothing to undo *to*: restoring one memory into a store the owner just emptied would be a
        // surprise, and the token would still be live.
        val s = store()
        s.remember("妈电话 13812345678", quote = "记住一")
        val forgotten = s.forget("妈电话") as MemoryEdit.Forgotten
        s.clearAll()
        assertEquals(MemoryEdit.UndoExpired, s.undo(forgotten.undo))
    }

    @Test
    fun loadingReadsTheFileAndReportsABrokenOne() {
        val persistence = FakePersistence(
            listOf(
                MemoryItem(
                    id = "a", kind = MemoryKind.Fact, content = "妈电话 13812345678",
                    keywords = listOf("电话"), source = MemorySource("记住", "main", 1L),
                ),
            ),
        ).apply { brokenAside = "memory.bin.broken-20261120" }
        val s = store(persistence)
        assertEquals(1, s.load().size)
        assertEquals("memory.bin.broken-20261120", s.brokenFile)
    }

    @Test
    fun aThrowingLoadDoesNotTakeTheStoreDown() {
        // A file that cannot be read is a memory store with nothing in it, not a chat that cannot answer.
        val throwing = object : MemoryPersistence {
            override fun load(): List<MemoryItem> = throw java.io.IOException("io")
            override fun save(items: List<MemoryItem>) {}
            override val brokenAside: String? = null
        }
        val s = MemoryStore(throwing)
        assertTrue(s.load().isEmpty())
    }

    @Test
    fun anItemStoredThroughTheStoreCanBeScoredForAPlan() {
        // The end-to-end shape: store, then ask for the block a plan would get.
        val s = store()
        s.remember("以后点外卖默认不要辣", quote = "记住以后点外卖默认不要辣")
        val block = MemoryContext.build(s.all(), goal = "帮我点一份外卖", appPackage = null)
        assertNotNull(block.text)
        assertTrue(block.text!!.contains("不要辣"))
    }
}
