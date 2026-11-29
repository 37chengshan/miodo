package dev.pocketagent.appui.ui

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.history.MemoryChatStorage
import dev.pocketagent.agent.history.StoredChat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The conversation list without Compose: persistence, real restore, and the rules that keep a
 * running task alive (B3, B9). The Compose screens only render what this class says.
 */
class ChatsTest {

    private open class Session(initial: AgentUiState = AgentUiState()) : AgentSession {
        private val mutable = MutableStateFlow(initial)
        override val state: StateFlow<AgentUiState> = mutable.asStateFlow()
        var resets = 0

        /** A row the session published (there is no `say` any more: assistant rows are model text, ENGINE-1124). */
        fun publish(vararg rows: Row) = mutable.update { it.copy(rows = it.rows + rows.toList()) }
        override fun send(text: String) = mutable.update { it.copy(rows = it.rows + Row.User(9, text)) }
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}

        override fun restore(rows: List<Row>): Boolean {
            if (state.value.busy) return false
            show(rows)
            return true
        }

        /** A session whose restore ignores "busy" — so the test sees Chats' own guard, not this one. */
        class Permissive(initial: AgentUiState = AgentUiState()) : Session(initial) {
            override fun restore(rows: List<Row>): Boolean {
                show(rows)
                return true
            }
        }

        protected fun show(rows: List<Row>) {
            mutable.value = AgentUiState(rows = rows)
        }

        override fun quoteLast(quote: dev.pocketagent.agent.Quote) = Unit

        override fun reset() {
            resets++
            mutable.value = AgentUiState()
        }

        override fun close() {}
    }

    private val running = Session.Permissive(AgentUiState(rows = listOf(Row.User(1, "task"), Row.Task(
        id = 2, title = "t", app = "a", pkg = "p", steps = listOf(dev.pocketagent.agent.Step("s", dev.pocketagent.agent.StepState.Current)),
        upcoming = emptyList(), state = dev.pocketagent.agent.TaskState.Running, startedAt = 1L,
    )), mood = Mood.Working))

    @Test
    fun aConversationIsSavedWhenAnotherStarts() {
        val storage = MemoryChatStorage()
        val chats = Chats(storage)
        val session = Session()
        session.send("给妈妈发消息")
        chats.startNew(session)
        chats.flushWrites()
        assertEquals(1, storage.stored.size)
        assertEquals("给妈妈发消息", storage.stored.single().title)
    }

    /** Emulator 11-28: the app now keeps on every settled turn and on leave; an unchanged chat must not jump to the top. */
    @Test
    fun keepingAnUnchangedChatLeavesItsTimeAndPlace() {
        var clock = 1_000L
        val storage = MemoryChatStorage()
        val chats = Chats(storage) { clock }
        val first = Session().also { it.send("first") }
        chats.keep(first)
        val firstAt = chats.list.single().at
        chats.startNew(first)
        val second = Session().also { it.send("second") }
        chats.keep(second)
        assertEquals(listOf("second", "first"), chats.list.map { it.title })
        val secondAt = chats.list.first().at
        Thread.sleep(5)
        chats.keep(second)
        assertEquals("unchanged: same time", secondAt, chats.list.first().at)
        second.publish(Row.Assistant(10, "reply"))
        chats.keep(second)
        assertEquals("a new row is saved", 2, chats.list.first().rows.size)
        assertTrue(chats.list.first().at >= secondAt)
        assertEquals(firstAt, chats.list.last().at)
        chats.flushWrites()
        assertEquals(2, storage.stored.first().rows.size)
    }

    /** Walkthrough 11-20: a conversation that is only our greeting was listed, titled with the greeting. */
    @Test
    fun aConversationWithOnlyOurGreetingIsNotListed() {
        val storage = MemoryChatStorage()
        val chats = Chats(storage)
        val session = Session()
        session.publish(Row.Assistant(1, "嗨，我是喵办 🐱 第一次见面，我该怎么称呼你？"))
        chats.startNew(session)
        chats.flushWrites()
        assertEquals(0, chats.list.size)
        assertEquals(0, storage.stored.size)
    }

    @Test
    fun aGreetingOnlyConversationSavedEarlierIsDroppedOnLoad() {
        val storage = MemoryChatStorage(
            listOf(
                StoredChat(3, "嗨，我是喵办", 3_000, listOf(Row.Assistant(1, "嗨，我是喵办"))),
                StoredChat(2, "real", 2_000, listOf(Row.User(1, "real"))),
            ),
        )
        val chats = Chats(storage)
        assertEquals(listOf("real"), chats.list.map { it.title })
        chats.startNew(Session().also { it.send("next") })
        assertTrue("ids keep counting past the dropped one", chats.current > 3)
    }

    @Test
    fun aNewListReadsTheSavedConversationsBack() {
        val storage = MemoryChatStorage(
            listOf(
                StoredChat(2, "newer", 2_000, listOf(Row.User(1, "newer"))),
                StoredChat(1, "older", 1_000, listOf(Row.User(1, "older"))),
            ),
        )
        val chats = Chats(storage)
        assertEquals(2, chats.list.size)
        assertEquals("nothing is open until the owner taps one", emptyList<Row>(), Session().rows)
        assertEquals("newer", chats.list.first().title)
    }

    @Test
    fun openingAChatRestoresItsRows() {
        val storage = MemoryChatStorage()
        val chats = Chats(storage)
        val session = Session()
        session.send("first")
        chats.startNew(session)
        // persist() is off the UI thread now: a restart is only observable once the write landed.
        chats.flushWrites()
        val saved = chats.list.single()

        // A fresh process: a new Chats over the same storage, a fresh session.
        val reopened = Chats(storage)
        val fresh = Session()
        assertEquals(ChatAction.Done, reopened.open(fresh, reopened.list.single()))
        assertEquals("first", (fresh.rows.single() as Row.User).text)
        assertEquals(saved.id, reopened.current)
    }

    @Test
    fun aSavedConversationOpensEvenWhenItsIdIsTheConstructionMillisecond() {
        // ChatsTest:139 under load: a fresh process starting in the same millisecond the conversation was saved
        // minted a `current` id equal to the stored one. `open` then read it as "already open", answered Done, and
        // the screen stayed empty. The clock is frozen here so that collision is met every run, not once in a while.
        val clock = 1_000L
        val storage = MemoryChatStorage()
        val chats = Chats(storage, now = { clock })
        val session = Session()
        session.send("first")
        chats.startNew(session)
        chats.flushWrites()
        val saved = chats.list.single()
        assertEquals("the conversation kept the id it was started with", 1_000L, saved.id)

        // A fresh process, still in that same millisecond.
        val reopened = Chats(storage, now = { clock })
        assertEquals("the fresh conversation must not wear a saved conversation's id", 1_001L, reopened.current)
        val fresh = Session()
        assertEquals(ChatAction.Done, reopened.open(fresh, reopened.list.single()))
        assertEquals("first", (fresh.rows.single() as Row.User).text)
        assertEquals(saved.id, reopened.current)
    }

    @Test
    fun openingAChatWhileATaskRunsIsRefused() {
        val saved = StoredChat(1, "saved", 1_000, listOf(Row.User(1, "saved")))
        val chats = Chats(MemoryChatStorage(listOf(saved)))
        assertEquals(ChatAction.RunningNeedsStop, chats.open(running, chats.list.single()))
        assertEquals("the task must be untouched", "task", (running.rows.first() as Row.User).text)
        assertEquals("the saved entry must not be overwritten by the running conversation", saved.rows, chats.list.single().rows)
    }

    @Test
    fun startingANewChatWhileATaskRunsIsRefusedUntilConfirmed() {
        val chats = Chats()
        assertEquals(ChatAction.RunningNeedsStop, chats.startNew(running))
        assertEquals(0, running.resets)
        assertEquals(ChatAction.Done, chats.startNew(running, confirmed = true))
        assertEquals(1, running.resets)
    }

    @Test
    fun deletingTheCurrentChatWhileATaskRunsIsRefusedUntilConfirmed() {
        val storage = MemoryChatStorage()
        val chats = Chats(storage)
        val session = Session()
        session.send("keep me")
        chats.startNew(session)
        val saved = chats.list.single()
        // startNew() keeps the conversation and opens a fresh, empty one: the two are distinct, so the test
        // reopens the saved chat to make it current (it used to match by accident, same-millisecond ids).
        assertEquals(ChatAction.Done, chats.open(Session(), saved))
        assertEquals("the reopened chat is the current one", saved.id, chats.current)

        assertEquals(ChatAction.RunningNeedsStop, chats.delete(running, saved))
        assertEquals("nothing was deleted", 1, chats.list.size)

        assertEquals(ChatAction.Done, chats.delete(running, saved, confirmed = true))
        assertTrue(chats.list.isEmpty())
    }

    @Test
    fun twoChatsStartedInTheSameMillisecondGetDifferentIds() {
        // The wall clock hands out the same millisecond twice under load (measured: a confirmed delete left the
        // list untouched because it matched the previous chat, which had the same id).
        val chats = Chats(MemoryChatStorage())
        val session = Session()
        chats.startNew(session)
        val first = chats.current
        chats.startNew(session)
        assertTrue("a new conversation gets its own id", chats.current != first)
        assertTrue("and a later one, whatever the clock did", chats.current > first)
    }

    @Test
    fun deletingAnOlderChatNeverTouchesARunningTask() {
        val storage = MemoryChatStorage(
            listOf(
                StoredChat(2, "open", 2_000, listOf(Row.User(1, "open"))),
                StoredChat(1, "old", 1_000, listOf(Row.User(1, "old"))),
            ),
        )
        val chats = Chats(storage)
        chats.keep(running)
        val old = chats.list.first { it.id == 1L }
        assertEquals(ChatAction.Done, chats.delete(running, old))
        assertEquals(0, running.resets)
    }

    @Test
    fun deletingDeletesFromTheStoreToo() {
        val storage = MemoryChatStorage(listOf(StoredChat(1, "only", 1_000, listOf(Row.User(1, "x")))))
        val chats = Chats(storage)
        chats.delete(Session(), chats.list.single(), confirmed = true)
        chats.flushWrites()
        assertTrue(storage.stored.isEmpty())
        assertTrue(Chats(storage).list.isEmpty())
    }

    @Test
    fun aFailedWriteNeverBreaksTheList() {
        val broken = object : dev.pocketagent.agent.history.ChatStorage {
            override fun load(): List<StoredChat> = throw IllegalStateException("unreadable")
            override fun save(chats: List<StoredChat>) = throw IllegalStateException("disk full")
        }
        val chats = Chats(broken)
        val session = Session()
        session.send("still fine")
        assertEquals(ChatAction.Done, chats.startNew(session))
        assertEquals(1, chats.list.size)
    }

    @Test
    fun anEmptySessionIsNotSaved() {
        val storage = MemoryChatStorage()
        val chats = Chats(storage)
        chats.startNew(Session())
        assertTrue("a conversation with nothing in it is not history", storage.stored.isEmpty())
    }
}
