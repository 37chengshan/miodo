package dev.pocketagent.agent.memory

import dev.pocketagent.memory.MemoryContext
import dev.pocketagent.memory.MemoryEdit
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryPersistence
import dev.pocketagent.memory.MemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M09: what the owner says in chat is what the next plan sees — and what was forgotten is not.
 *
 * The block is the only channel a memory has to a plan ([MemoryContext.build] text goes into the planner request),
 * so these tests read that block rather than the store's list: a memory still in the file but missing from the
 * request is the same bug as one that was never forgotten, from the owner's point of view.
 */
class MemoryFromChatTest {

    private class Memory : MemoryPersistence {
        var items: List<MemoryItem> = emptyList()
        override fun load(): List<MemoryItem> = items
        override fun save(items: List<MemoryItem>) {
            this.items = items
        }

        override val brokenAside: String? = null
    }

    private fun store(persistence: Memory = Memory()): MemoryStore =
        MemoryStore(persistence, clock = { NOW }).also { it.load() }

    @Test
    fun forgottenFactNotInNextRequest() {
        val store = store()
        val command = MemoryCommands.parse("记住我的工位在 12 楼 B 区")
        assertTrue("the sentence is a memory request", command is MemoryCommand.Remember)
        command as MemoryCommand.Remember
        assertTrue("it is stored", store.remember(command.content, command.quote) is MemoryEdit.Stored)

        // The next plan sees it.
        assertTrue(MemoryContext.build(store.all(), goal = "我的工位在哪里").text.orEmpty().contains("12 楼"))

        // 忘掉… and the next plan does not.
        val forgot = store.forget("工位")
        assertTrue("something was forgotten", forgot is MemoryEdit.Forgotten)
        forgot as MemoryEdit.Forgotten
        assertFalse(
            "a forgotten fact must not reach the next plan",
            MemoryContext.build(store.all(), goal = "我的工位在哪里").text.orEmpty().contains("12 楼"),
        )
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun undoRestoresForgottenFact() {
        val store = store()
        store.remember("我的工位在 12 楼 B 区", quote = "记住我的工位在 12 楼 B 区")
        val forgot = store.forget("工位")
        assertTrue("something was forgotten", forgot is MemoryEdit.Forgotten)
        forgot as MemoryEdit.Forgotten

        assertFalse(MemoryContext.build(store.all(), goal = "我的工位在哪里").text.orEmpty().contains("12 楼"))

        val back = store.undo(forgot.undo)
        assertTrue("undo restored it", back is MemoryEdit.Stored)
        assertTrue(
            "undo puts it back in the next plan",
            MemoryContext.build(store.all(), goal = "我的工位在哪里").text.orEmpty().contains("12 楼"),
        )
    }

    @Test
    fun secretLookingSentenceIsNotRemembered() {
        val store = store()
        // The owner may say this; the store must refuse it, and the refusal has its own sentence (a password
        // refusal, not a generic "no").
        val command = MemoryCommands.parse("记住我的密码是 hunter2-blue")
        assertTrue("the sentence is a memory request", command is MemoryCommand.Remember)
        command as MemoryCommand.Remember
        val edit = store.remember(command.content, command.quote)

        assertTrue("a password is refused, not stored", edit is MemoryEdit.RefusedSensitive)
        val refused = edit as MemoryEdit.RefusedSensitive
        assertEquals(
            "a password-shaped memory is refused as a password, so the owner is told which one",
            dev.pocketagent.memory.SensitiveKind.PASSWORD,
            refused.sensitivity.kind,
        )
        assertTrue(
            "the refused text must not reach a plan",
            MemoryContext.build(store.all(), goal = "我的密码是什么").text.orEmpty().isEmpty(),
        )
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun aCardNumberAndACodeAreRefusedToo() {
        // The other two shapes the gate owns, pinned here because they are the ones a model would happily store.
        val store = store()
        listOf(
            "记住我的卡号是 4111 1111 1111 1111",
            "记住登录验证码是 8891",
        ).forEach { sentence ->
            val command = MemoryCommands.parse(sentence)
            assertTrue(sentence, command is MemoryCommand.Remember)
            command as MemoryCommand.Remember
            val edit = store.remember(command.content, command.quote)
            assertTrue(sentence, edit is MemoryEdit.RefusedSensitive)
        }
        assertTrue(store.all().isEmpty())
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
