package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.memory.MemoryRuntime
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemoryPersistence
import dev.pocketagent.memory.MemorySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W4a: the memory file is read on the first use, not when the session is built.
 *
 * The session builds this on the way into the app, on the main thread. A keystore decrypt plus a file read there is
 * time taken off the first frame — but the read must still happen before anything answers from the store, or a
 * "记住…" said during that window would be written to an empty list and replace what the owner already had.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemoryRuntimeLazyLoadTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class CountingPersistence(val initial: List<MemoryItem>) : MemoryPersistence {
        var loads = 0
        var lastSaved: List<MemoryItem>? = null

        override fun load(): List<MemoryItem> {
            loads++
            return initial
        }

        override fun save(items: List<MemoryItem>) {
            lastSaved = items
        }

        override val brokenAside: String? = null
    }

    private val sample = MemoryItem(
        id = "m1",
        kind = MemoryKind.Fact,
        content = "我常点拿铁加燕麦奶",
        keywords = listOf("拿铁", "燕麦"),
        source = MemorySource(quote = "记住我常点拿铁加燕麦奶", conversationId = "main", atMs = 1_700_000_000_000L),
    )

    @Test
    fun constructionReadsNothingAndTheFirstBlockReadsOnce() {
        val persistence = CountingPersistence(listOf(sample))
        val runtime = MemoryRuntime(context, persistence)

        assertEquals("building the runtime must not read the file", 0, persistence.loads)
        val block = runtime.block("帮我点一杯拿铁", null)

        assertEquals("the first block reads it", 1, persistence.loads)
        assertTrue("and the stored memory is in the block: ${block.text}", block.text.orEmpty().contains("拿铁"))
    }

    @Test
    fun aWriteBeforeAnyReadStillSeesWhatWasStored() {
        val persistence = CountingPersistence(listOf(sample))
        val runtime = MemoryRuntime(context, persistence)

        val edit = runtime.remember("我妈电话是 13812345678", "记住我妈电话是 13812345678")

        assertEquals("the write read the file first", 1, persistence.loads)
        val saved = persistence.lastSaved
        assertEquals("the existing memory is not replaced by the write", 2, saved?.size)
        assertTrue("and both survived: ${saved?.map { it.content }}", saved!!.any { it.content == "我常点拿铁加燕麦奶" })
        assertTrue(edit is dev.pocketagent.memory.MemoryEdit.Stored)
    }

    @Test
    fun aSecondUseDoesNotReadAgain() {
        val persistence = CountingPersistence(listOf(sample))
        val runtime = MemoryRuntime(context, persistence)

        runtime.block("第一句", null)
        runtime.block("第二句", null)

        assertEquals("the file is read once per process", 1, persistence.loads)
    }
}
