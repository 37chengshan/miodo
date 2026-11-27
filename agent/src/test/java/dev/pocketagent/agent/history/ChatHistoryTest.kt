package dev.pocketagent.agent.history

import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.StepKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** The conversation file: every row type survives a round trip, and a broken file reads as empty (B3). */
class ChatHistoryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val rows = listOf(
        Row.User(1, "给妈妈发一条消息", at = 1_000L),
        Row.Assistant(2, "好的，我来发。"),
        Row.Task(
            id = 3,
            title = "给妈妈发消息",
            app = "M0 Inbox",
            pkg = "dev.pocketagent.m0target",
            steps = listOf(Step("打开 M0 Inbox", StepState.Done), Step("填写正文", StepState.Waiting)),
            upcoming = listOf("发送"),
            state = TaskState.NeedsYou,
            startedAt = 2_000L,
            endedAt = 3_000L,
        ),
        Row.User(4, "第二条"),
        Row.Assistant(5, "嗯。"),
    )

    @Test
    fun aBrokenMainFileIsReadBackFromTheLastGoodCopy() {
        val f = File(temp.root, "chats.json")
        val storage = FileChatStorage(f)
        val first = listOf(StoredChat(1L, "一", 1L, rows))
        val second = first + StoredChat(2L, "二", 2L, rows)
        storage.save(first)
        storage.save(second)
        f.writeText("{\"version\":") // a write cut off half way
        // 11-22 (OCR): the backup is the last save itself, written atomically after the main file.
        assertEquals("the backup is the last save", listOf(1L, 2L), storage.load().map { it.id })
        f.delete()
        assertEquals("a missing main file too", listOf(1L, 2L), storage.load().map { it.id })
    }

    @Test
    fun anEmptiedHistoryIsNotMistakenForABrokenOne() {
        val f = File(temp.root, "chats.json")
        val storage = FileChatStorage(f)
        storage.save(listOf(StoredChat(1L, "一", 1L, rows)))
        storage.save(emptyList())
        assertTrue("the owner deleted everything: no resurrection from .bak", storage.load().isEmpty())
    }

    @Test
    fun aValidEmptyDocumentDoesNotResurrectTheBackupWhenFormattingChanges() {
        val file = File(temp.root, "chats.json")
        val store = FileChatStorage(file)
        store.save(listOf(StoredChat(1, "Synthetic", 1, rows)))
        file.writeText("""{ "chats": [ ], "version": 1 }""")
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun anEmptyDocumentWithGarbageAfterItIsCorruptNotADeletion() {
        // 5f9282f0 review P2-4: JSONObject(String) stops at the first value.
        assertEquals(null, ChatCodec.decodeStored("""{"version":1,"chats":[]} trailing"""))
        assertEquals(emptyList<StoredChat>(), ChatCodec.decodeStored("""{"version":1,"chats":[]}  """))
        // 05caeebb review P2-5: the tokener reports end of input as NUL, so a real NUL must not pass as the end.
        assertEquals(null, ChatCodec.decodeStored("""{"version":1,"chats":[]}""" + 0.toChar() + "garbage"))
    }

    @Test
    fun aBrokenFileNeverOverwritesTheGoodBackup() {
        val f = File(temp.root, "chats.json")
        val storage = FileChatStorage(f)
        storage.save(listOf(StoredChat(1L, "一", 1L, rows)))
        storage.save(listOf(StoredChat(2L, "二", 2L, rows)))
        f.writeText("garbage")
        storage.save(listOf(StoredChat(3L, "三", 3L, rows)))
        f.writeText("garbage")
        // A damaged main file never reaches the backup: the backup is written from the save's own bytes.
        assertEquals(listOf(3L), storage.load().map { it.id })
    }

    @Test
    fun aDeletedChatDoesNotComeBackWhenTheMainFileBreaks() {
        // 11-22 (OCR): a previous-version backup held the chat the owner had just deleted.
        val f = File(temp.root, "chats.json")
        val storage = FileChatStorage(f)
        storage.save(listOf(StoredChat(1L, "一", 1L, rows), StoredChat(2L, "二", 2L, rows)))
        storage.save(listOf(StoredChat(2L, "二", 2L, rows)))
        f.writeText("{\"version\":")
        assertEquals(listOf(2L), storage.load().map { it.id })
    }

    @Test
    fun aFailedTasksReasonAndActionSurviveARestore() {
        // A reason is only useful if it is still there when the owner opens the conversation later; the
        // card also needs the suggestion, or the "check your key" line loses its one tap.
        val failed = Row.Task(
            id = 7, title = "open settings", app = "Settings", pkg = "com.android.settings",
            steps = listOf(Step("opened", StepState.Done)), upcoming = emptyList(),
            state = dev.pocketagent.agent.TaskState.Failed, startedAt = 1_000L, endedAt = 2_000L,
            reason = "the model service rejected the key. Check it under Model & key",
            suggestion = dev.pocketagent.agent.ModelSuggestion.ModelAndKey,
        )
        val text = ChatCodec.encode(listOf(StoredChat(id = 1, title = "t", at = 1_000L, rows = listOf(failed))))
        val back = ChatCodec.decode(text).single().rows.single() as Row.Task
        assertEquals(failed.reason, back.reason)
        assertEquals(dev.pocketagent.agent.ModelSuggestion.ModelAndKey, back.suggestion)
    }

    @Test
    fun stoppedCardKeepsItsReasonAndDistinguishesDetoursWhenReopened() {
        val task = Row.Task(9, "Read status", "Settings", "example.settings",
            listOf(Step("Closed a prompt", StepState.Done, StepKind.Inserted), Step("Read status", StepState.Current)),
            emptyList(), TaskState.Stopped, 100, 200, reason = "Not allowed")
        val chat = StoredChat(1, "Status", 200, listOf(task))
        assertEquals(task, ChatCodec.decode(ChatCodec.encode(listOf(chat))).single().rows.single())
        val old = """{"version":1,"chats":[{"id":1,"rows":[{"k":"task","id":9,"state":"Stopped","steps":[{"text":"Opened","state":"Done"}]}]}]}"""
        assertEquals(StepKind.Normal, (ChatCodec.decode(old).single().rows.single() as Row.Task).steps.single().kind)
    }

    @Test
    fun everyRowTypeSurvivesARoundTrip() {
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(7L, "给妈妈发消息", 3_000L, rows))))
        assertEquals(1, decoded.size)
        val chat = decoded.single()
        assertEquals(7L, chat.id)
        assertEquals("给妈妈发消息", chat.title)
        assertEquals(3_000L, chat.at)
        assertEquals(rows, chat.rows)
    }

    @Test
    fun anEmptyOrBrokenFileReadsAsNoHistory() {
        assertTrue(ChatCodec.decode(null).isEmpty())
        assertTrue(ChatCodec.decode("").isEmpty())
        assertTrue("truncated JSON must not throw", ChatCodec.decode("""{"version":1,"chats":[""".trimIndent()).isEmpty())
        assertTrue("another format is not ours", ChatCodec.decode("""{"version":99,"chats":[]}""").isEmpty())
        assertTrue(ChatCodec.decode("not json at all").isEmpty())
    }

    @Test
    fun anUnknownRowIsSkippedAndTheRestStillLoads() {
        val text = """{"version":1,"chats":[{"id":1,"title":"t","at":1,"rows":[
            {"k":"user","id":1,"text":"hi","at":1},
            {"k":"hologram","id":2},
            {"k":"assistant","id":3,"text":"yo"}]}]}"""
        val chat = ChatCodec.decode(text).single()
        assertEquals(2, chat.rows.size)
        assertEquals("hi", (chat.rows[0] as Row.User).text)
        assertEquals("yo", (chat.rows[1] as Row.Assistant).text)
    }

    @Test
    fun aChatWithNoReadableRowsIsDropped() {
        val text = """{"version":1,"chats":[{"id":1,"title":"t","at":1,"rows":[{"k":"task","id":2,"state":"EXPLODED"}]}]}"""
        assertTrue(ChatCodec.decode(text).isEmpty())
    }

    @Test
    fun limitsKeepTheFileBounded() {
        val many = (1..(ChatCodec.MAX_ROWS_PER_CHAT + 40)).map { Row.User(it.toLong(), "line $it") }
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(1, "t", 1, many))))
        assertEquals(ChatCodec.MAX_ROWS_PER_CHAT, decoded.single().rows.size)
        assertEquals("the newest rows are the ones kept", many.last().id, decoded.single().rows.last().id)

        val chats = (1..(ChatCodec.MAX_CHATS + 10)).map { StoredChat(it.toLong(), "c$it", it.toLong(), listOf(Row.User(1, "x"))) }
        assertEquals(ChatCodec.MAX_CHATS, ChatCodec.decode(ChatCodec.encode(chats)).size)
    }

    @Test
    fun theFileIsWrittenAtomicallyAndReadsBack() {
        val file = File(temp.root, "chats.json")
        val storage = FileChatStorage(file)
        storage.save(listOf(StoredChat(1, "t", 5, listOf(Row.User(1, "hello")))))

        assertTrue(file.isFile)
        assertFalse("no temp file is left behind", File(temp.root, "chats.json.tmp").exists())
        assertEquals("hello", (storage.load().single().rows.single() as Row.User).text)

        storage.save(listOf(StoredChat(2, "t2", 6, listOf(Row.User(1, "second")))))
        assertEquals("the second save replaces the first", 1, storage.load().size)
        assertEquals(2L, storage.load().single().id)
    }

    @Test
    fun aMissingFileIsEmptyHistory() {
        val storage = FileChatStorage(File(temp.root, "does-not-exist.json"))
        assertTrue(storage.load().isEmpty())
    }

    @Test
    fun theHistoryCarriesNoKeyLikeText() {
        // A regression guard for the "no secrets in this file" rule: nothing here is a key store.
        val encoded = ChatCodec.encode(listOf(StoredChat(1, "t", 1, listOf(Row.User(1, "hi")))))
        assertFalse(encoded.contains("sk-"))
        assertFalse(encoded.contains("api_key"))
    }
}
