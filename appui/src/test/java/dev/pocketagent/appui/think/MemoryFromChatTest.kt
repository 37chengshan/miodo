package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.PlannerUnavailable
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.memory.MemoryPort
import dev.pocketagent.memory.MemoryBlock
import dev.pocketagent.memory.MemoryEdit
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemorySource
import dev.pocketagent.memory.MemoryUndo
import dev.pocketagent.memory.Tokenize
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W4a: what a "记住…" does to a conversation.
 *
 * The rules under test are the ones the owner would notice: the answer says what was saved, nothing is planned or
 * opened, a credential is refused with a reason, "忘掉…" removes it, and the memory reaches the *next* plan.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemoryFromChatTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * A memory port that behaves like the real one for the rules the session depends on, minus the cipher.
     *
     * Deliberately not a mock of every call: the session's questions are "did it store", "what did it say" and "was
     * the stored text in the next plan's prompt", so those are what this answers.
     */
    private class FakeMemory : MemoryPort {
        /** The real store, with persistence in memory: the rules under test are the session's, not the file's. */
        private val store = dev.pocketagent.memory.MemoryStore(
            object : dev.pocketagent.memory.MemoryPersistence {
                private var list = emptyList<MemoryItem>()
                override fun load(): List<MemoryItem> = list
                override fun save(items: List<MemoryItem>) { list = items.toList() }
                override val brokenAside: String? = null
            },
        )
        var lastBlockGoal: String? = null
        /** Which thread the store was written on, and which built a plan's block; null until that call happened. */
        var writeOnMain: Boolean? = null
        var blockOnMain: Boolean? = null
        /** Holds the store's answer open, so a test can put another send in front of it. */
        var writeGate: java.util.concurrent.CountDownLatch? = null
        /** Counts down once a remembered item has been written, whatever happens to the answer row. */
        var writeDone: java.util.concurrent.CountDownLatch? = null
        private val _items = MutableStateFlow<List<MemoryItem>>(emptyList())
        override val items: StateFlow<List<MemoryItem>> = _items.asStateFlow()

        init { store.load() }

        val stored: List<MemoryItem> get() = items.value

        override fun byApp(): Map<String?, List<MemoryItem>> = items.value.groupBy { it.appPackage }

        override fun remember(content: String, quote: String, appPackage: String?): MemoryEdit {
            writeOnMain = android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
            writeGate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
            val edit = store.remember(content, quote, appPackage = appPackage)
            _items.value = store.all()
            writeDone?.countDown()
            return edit
        }

        override fun forget(text: String): MemoryEdit {
            val edit = store.forget(text)
            _items.value = store.all()
            return edit
        }

        override fun undo(undo: MemoryUndo): MemoryEdit {
            val edit = store.undo(undo)
            _items.value = store.all()
            return edit
        }

        override fun remove(id: String): Boolean = store.remove(id).also { _items.value = store.all() }

        override fun setPinned(id: String, pinned: Boolean): Boolean =
            store.setPinned(id, pinned).also { _items.value = store.all() }

        override fun clearAll(): Int = store.clearAll().also { _items.value = store.all() }

        override fun block(goal: String?, appPackage: String?): MemoryBlock {
            lastBlockGoal = goal
            blockOnMain = android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
            return dev.pocketagent.memory.MemoryContext.build(store.all(), goal, appPackage)
        }
    }

    /** A planner that records what it was asked and never plans anything: these cases are not about tasks. */
    private class Recorder : Planner {
        var calls = 0
        var memorySeen: String? = null
        override fun plan(userText: String, context: PlanContext): dev.pocketagent.agent.AgentPlan {
            calls++
            memorySeen = context.memory
            throw PlannerUnavailable("no model in this test")
        }
    }

    /** Drives the main looper until [condition] holds (or 5 s pass); the write being awaited runs off it. */
    private fun settleUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("$what did not happen; rows=${lastRows}")
    }

    private var lastRows: List<Row> = emptyList()

    /** The plan path: done when the thinking row is gone. */
    private fun settle(session: EngineSession) {
        lastRows = session.state.value.rows
        settleUntil("the plan ended") { !session.state.value.thinking }
    }

    /**
     * The answer to a memory command is a notice, not a chat row (review 8: `Row.Assistant` is model text only),
     * and it is written off the UI thread — so wait for the notice, not for a row count or a mood.
     */
    private fun awaitAnswer(session: EngineSession) {
        settleUntil("the memory receipt arrived") {
            session.notices.value.any { it.kind == dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT }
        }
    }

    /** The receipt's sentence: the one the app has to say about this command. */
    private fun lastReceipt(session: EngineSession): String? =
        session.notices.value.filter { it.kind == dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT }
            .lastOrNull()?.text

    private fun modelText(session: EngineSession): List<String> =
        session.state.value.rows.filterIsInstance<Row.Assistant>().map { it.text }

    private fun sessionWith(planner: Planner, memory: FakeMemory) = EngineSession(
        context, planner, clock = { 1_700_000_000_000L }, memory = memory,
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    )

    @Test
    fun rememberingSaysWhatWasSavedAndPlansNothing() {
        val planner = Recorder()
        val memory = FakeMemory()
        val session = sessionWith(planner, memory)

        session.send("记住我妈电话是 13812345678")
        awaitAnswer(session)

        assertEquals("no task row for a memory", 0, session.state.value.rows.count { it is Row.Task })
        assertEquals("and the model was not asked", 0, planner.calls)
        assertEquals(listOf("我妈电话是 13812345678"), memory.stored.map { it.content })
        assertEquals("the app did not speak in the model's place", emptyList<String>(), modelText(session))
        val reply = assertNotNull(lastReceipt(session))
        assertTrue("the receipt names what was saved: $reply", reply!!.contains("13812345678"))
        // The session here is built without injected copy, so it speaks FixedTexts' English; what matters is that
        // it says the thing *was saved* rather than dropping the news.
        assertTrue("and says it is saved: $reply", reply.contains("Saved"))
        session.close()
    }

    @Test
    fun aCredentialIsRefusedWithTheReasonAndNotStored() {
        val planner = Recorder()
        val memory = FakeMemory()
        val session = sessionWith(planner, memory)

        session.send("记住我的密码是 hunter2")
        awaitAnswer(session)

        assertTrue("nothing stored", memory.stored.isEmpty())
        assertEquals("and no task", 0, session.state.value.rows.count { it is Row.Task })
        assertEquals("and no model call", 0, planner.calls)
        assertEquals("and nothing in the model's voice", emptyList<String>(), modelText(session))
        val reply = assertNotNull(lastReceipt(session))
        assertTrue("the reply names the reason: $reply", reply!!.contains("密码") || reply.contains("password"))
        session.close()
    }

    @Test
    fun forgettingRemovesItAndSaysSo() {
        val memory = FakeMemory()
        memory.remember("我妈电话是 13812345678", "记住我妈电话是 13812345678", null)
        val session = sessionWith(Recorder(), memory)

        session.send("忘掉我妈电话")
        awaitAnswer(session)

        assertTrue(memory.stored.isEmpty())
        val reply = assertNotNull(lastReceipt(session))
        assertTrue("the reply names what was forgotten: $reply", reply!!.contains("13812345678"))
        session.close()
    }

    @Test
    fun undoIsBoundToTheForgetReceiptAndRestoresOnlyOnce() {
        val memory = FakeMemory()
        val note = "我的工位在十二楼"
        memory.remember(note, "记住$note", null)
        val session = sessionWith(Recorder(), memory)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate)
        try {
            session.send("忘掉我的工位")
            settleUntil("forget receipt has undo") { session.state.value.memoryUndoRowId != null }
            val receipt = checkNotNull(session.state.value.memoryUndoRowId)
            val stale = scope.async { session.undoMemory(receipt + 1) }
            settleUntil("stale click was rejected") { stale.isCompleted }
            assertFalse(kotlinx.coroutines.runBlocking { stale.await() })
            assertTrue(memory.stored.isEmpty())
            val valid = scope.async { session.undoMemory(receipt) }
            val duplicate = scope.async { session.undoMemory(receipt) }
            settleUntil("undo completed") { valid.isCompleted && duplicate.isCompleted }
            assertTrue(kotlinx.coroutines.runBlocking { valid.await() })
            assertFalse(kotlinx.coroutines.runBlocking { duplicate.await() })
            assertEquals(listOf(note), memory.stored.map { it.content })
            assertEquals(null, session.state.value.memoryUndoRowId)
        } finally {
            session.close()
        }
    }

    @Test
    fun aStoredMemoryReachesTheNextPlan() {
        // The end-to-end point of W4a: what was said is in the prompt of the task that follows.
        val planner = Recorder()
        val memory = FakeMemory()
        val session = sessionWith(planner, memory)

        session.send("记住以后点外卖默认不要辣")
        awaitAnswer(session)
        session.send("帮我点一份外卖")
        settle(session)

        assertEquals("the second sentence was planned", 1, planner.calls)
        val seen = assertNotNull(planner.memorySeen)
        assertTrue("the memory is in the plan's prompt: $seen", seen!!.contains("不要辣"))
        // And the block was built for that sentence, not for the one before it.
        assertEquals("帮我点一份外卖", memory.lastBlockGoal)
        session.close()
    }

    @Test
    fun anOrdinaryTaskStillReachesThePlanner() {
        // The control: a sentence the recogniser declines must behave exactly as it did before W4a.
        val planner = Recorder()
        val memory = FakeMemory()
        val session = sessionWith(planner, memory)

        session.send("打开设置看看 Wi-Fi")
        settle(session)

        assertEquals(1, planner.calls)
        assertTrue(memory.stored.isEmpty())
        session.close()
    }

    @Test
    fun anUnnamedForgetAsksWhichOneInsteadOfDeletingAnything() {
        val memory = FakeMemory()
        memory.remember("我妈电话是 13812345678", "记住", null)
        memory.remember("我爸电话是 13912345678", "记住", null)
        val session = sessionWith(Recorder(), memory)

        session.send("忘掉吧")
        awaitAnswer(session)

        assertEquals("nothing may be deleted at random", 2, memory.stored.size)
        val reply = assertNotNull(lastReceipt(session))
        assertFalse("and it does not claim to have forgotten anything: $reply", reply!!.contains("13812345678"))
        session.close()
    }

    @Test
    fun theStoreIsWrittenOffTheMainThread() {
        // A keystore encrypt plus an fsync: on the frame the owner is looking at, it is a visible stall.
        val memory = FakeMemory()
        val session = sessionWith(Recorder(), memory)

        session.send("记住我妈电话是 13812345678")
        awaitAnswer(session)

        assertEquals("the write ran off the UI thread", false, memory.writeOnMain)
        assertTrue("and it still stored", memory.stored.single().content == "我妈电话是 13812345678")
        session.close()
    }

    @Test
    fun thePlansMemoryBlockIsBuiltOffTheMainThread() {
        // Reading the memory file and scoring it against the sentence belongs to the same off-UI work.
        val memory = FakeMemory()
        val planner = Recorder()
        val session = sessionWith(planner, memory)

        session.send("打开设置看看 Wi-Fi")
        settle(session)

        assertEquals("the block ran off the UI thread", false, memory.blockOnMain)
        assertEquals(1, planner.calls)
        session.close()
    }

    @Test
    fun aLateAnswerStillLandsAndDoesNotDisturbTheLaterSend() {
        // The owner says two things while the first one's write is still open. The receipt is a notice, not a chat
        // row (review 8), so "where it reads" is no longer a position among rows: what must hold is that it still
        // lands, and that the sentence said afterwards is untouched by it.
        val memory = FakeMemory()
        val gate = java.util.concurrent.CountDownLatch(1)
        memory.writeGate = gate
        val session = sessionWith(Recorder(), memory)

        session.send("记住我妈电话是 13812345678")
        session.send("打开设置看看 Wi-Fi")
        settle(session)                       // the second sentence's plan has ended
        gate.countDown()                      // now the first one's answer lands
        settleUntil("the late receipt arrived") {
            session.notices.value.any { it.kind == dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT }
        }

        val receipt = checkNotNull(lastReceipt(session))
        assertTrue("the late receipt names what was saved: $receipt", receipt.contains("13812345678"))
        val rows = session.state.value.rows
        assertEquals("the app added no line of its own", emptyList<String>(), modelText(session))
        val said = rows.filterIsInstance<Row.User>().single()
        assertEquals("and the later sentence is intact", "打开设置看看 Wi-Fi", said.text)
        session.close()
    }

    @Test
    fun aNewConversationDropsAnAnswerStillInFlight() {
        // The owner opened a new chat while the write was open: the store still keeps what they asked to remember,
        // but an answer to the old conversation must not appear in the blank one.
        val memory = FakeMemory()
        val gate = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        memory.writeGate = gate
        memory.writeDone = done
        val session = sessionWith(Recorder(), memory)

        session.send("记住我妈电话是 13812345678")
        session.reset()
        gate.countDown()
        assertTrue("the write finished", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("the store kept it", memory.stored.single().content == "我妈电话是 13812345678")
        assertTrue("no row belongs to the new conversation: ${session.state.value.rows}", session.state.value.rows.isEmpty())
        session.close()
    }

    private fun <T> assertNotNull(value: T?): T? {
        org.junit.Assert.assertNotNull(value)
        return value
    }
}
