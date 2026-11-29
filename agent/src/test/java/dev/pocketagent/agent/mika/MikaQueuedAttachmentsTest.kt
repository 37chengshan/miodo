package dev.pocketagent.agent.mika

import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.mika.capabilities.MikaQueuedAttachments
import dev.pocketagent.agent.mika.capabilities.QueuedAttachmentLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Lane C4: a queued line's attachments must survive a process restart, and must not be handed to another
 * conversation.
 *
 * The old session keeps queued attachment bytes in a process-local map and persists only a `hasAttachments` boolean
 * in the queue file; after a restart the line is still there but its file is not, and the owner is asked to send
 * it again. This store writes the bytes with the conversation id, atomically, and distinguishes missing, corrupt and
 * wrong-conversation outcomes.
 */
class MikaQueuedAttachmentsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun attachment() = OutgoingAttachment("shot.png", "image/png", byteArrayOf(1, 2, 3, 4))

    @Test
    fun queuedAttachmentsSurviveARestartInTheSameConversation() {
        val dir = temp.newFolder("queue")
        val first = MikaQueuedAttachments(dir, conversationId = "conv-a")
        assertTrue("the write says it succeeded", first.put("queue-item-1", listOf(attachment())))

        val restarted = MikaQueuedAttachments(dir, conversationId = "conv-a")
        val found = restarted.take("queue-item-1") as QueuedAttachmentLookup.Found
        assertEquals(1, found.attachments.size)
        assertEquals("shot.png", found.attachments.single().name)
        assertEquals("image/png", found.attachments.single().mime)
        assertTrue("the bytes are the same", found.attachments.single().bytes.contentEquals(byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun anotherConversationCannotTakeTheQueuedFile() {
        val dir = temp.newFolder("queue")
        MikaQueuedAttachments(dir, conversationId = "conv-a").put("item", listOf(attachment()))
        val other = MikaQueuedAttachments(dir, conversationId = "conv-b").take("item")
        assertTrue(other is QueuedAttachmentLookup.Missing)
        assertEquals("wrong_conversation", (other as QueuedAttachmentLookup.Missing).code)
    }

    @Test
    fun aCorruptQueuedFileIsNamedAndNotDecoded() {
        val dir = temp.newFolder("queue")
        val store = MikaQueuedAttachments(dir, conversationId = "conv-a")
        store.put("item", listOf(attachment()))
        dir.listFiles()!!.filter { it.name.endsWith(".queued-attachment") }.forEach { it.writeText("not a queue file") }
        val lookup = store.take("item")
        assertTrue(lookup is QueuedAttachmentLookup.Missing)
        assertEquals("corrupt", (lookup as QueuedAttachmentLookup.Missing).code)
    }

    @Test
    fun removeAndClearReallyRemoveTheQueuedFiles() {
        val dir = temp.newFolder("queue")
        val store = MikaQueuedAttachments(dir, conversationId = "conv-a")
        store.put("one", listOf(attachment()))
        store.put("two", listOf(attachment()))
        store.remove("one")
        assertEquals("missing", (store.take("one") as QueuedAttachmentLookup.Missing).code)
        store.clear()
        assertEquals("missing", (store.take("two") as QueuedAttachmentLookup.Missing).code)
        assertTrue("no queued file is left", dir.listFiles()!!.none { it.name.endsWith(".queued-attachment") })
    }

    @Test
    fun anOverLimitQueueFileIsRefusedBeforeWriting() {
        val dir = temp.newFolder("queue")
        val store = MikaQueuedAttachments(dir, conversationId = "conv-a", maxTotalBytes = 2)
        assertTrue("the caller learns the write did not happen", !store.put("item", listOf(attachment())))
        assertEquals("missing", (store.take("item") as QueuedAttachmentLookup.Missing).code)
        assertEquals("no file was created", 0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun theFileNameIsTheHashNotTheQueueId() {
        val dir = temp.newFolder("queue")
        val store = MikaQueuedAttachments(dir, conversationId = "conv-a")
        store.put("../../item", listOf(attachment()))
        val file = dir.listFiles()!!.single { it.name.endsWith(".queued-attachment") }
        assertTrue("no traversal in the file name", '/' !in file.name && '\\' !in file.name)
        assertEquals("still retrievable by the original id", 1, (store.take("../../item") as QueuedAttachmentLookup.Found).attachments.size)
    }
}
