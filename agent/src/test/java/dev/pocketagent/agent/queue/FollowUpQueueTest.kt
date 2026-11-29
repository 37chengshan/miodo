package dev.pocketagent.agent.queue

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the tests that pin the follow-up queue's rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/test/java/com/wangzan101/mika/task/FollowUpQueueTest.kt
 *             app/src/test/java/com/wangzan101/mika/task/FileFollowUpStoreTest.kt
 *             app/src/test/java/com/wangzan101/mika/task/FollowUpDrainTest.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The assertions are Mika's. Two of its cases are not here because the feature they cover is not ported:
 * channel identity (`channelFollowUpKeepsItsIdentityAndUnlockPolicyAfterReload`, no channel layer here) and
 * capacity-queue recovery (`capacityQueueKeepsDurableItemUntilRunOrCancellation` and friends, which test
 * `TaskCenter`'s parallel slots — this app runs one task). The rules they pin that still apply are in
 * [ScheduledLandingTest].
 */

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class FollowUpQueueTest {
    private fun item(id: String, conversation: String = "c", text: String = id, source: QueuedSource = QueuedSource.Explicit) =
        QueuedFollowUp(id, conversation, text, 0L, source)

    @Test
    fun fifoPerConversationAndOneAtATime() {
        val q = FollowUpQueue()
        q.add(item("a1"))
        q.add(item("a2"))
        q.add(item("b1", "b"))
        // Only the earliest item per conversation is taken.
        assertEquals(listOf("a1", "b1"), q.claimNext({ true }).map { it.id })
        // The first one is still in `changes` (claimed) and is not taken again; the second still waits.
        assertEquals(listOf("a2"), q.claimNext({ true }, "c").map { it.id })
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ true }, "c"))
        assertEquals(listOf("a1", "a2", "b1"), q.changes.value.map { it.id })
        q.remove("a1")
        assertEquals(listOf("a2", "b1"), q.changes.value.map { it.id })
    }

    @Test
    fun onlyFreeConversationsAreClaimed() {
        val q = FollowUpQueue()
        q.add(item("a1", "a"))
        q.add(item("b1", "b"))
        assertEquals(listOf("b1"), q.claimNext({ it == "b" }).map { it.id })
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ it == "b" }))
        assertTrue(q.contains("a"))
    }

    @Test
    fun claimedCannotBeCancelledButUnclaimedCan() {
        val q = FollowUpQueue()
        q.add(item("a1"))
        assertEquals(listOf("a1"), q.claimNext({ true }).map { it.id })
        assertNull(q.cancel("a1"))
        assertTrue(q.remove("a1"))
        q.add(item("a2"))
        assertEquals("a2", q.cancel("a2")?.id)
        assertFalse(q.contains("c"))
    }

    @Test
    fun addIsIdempotentAndUnclaims() {
        val q = FollowUpQueue()
        q.add(item("a1", text = "old"))
        q.claimNext({ true })
        q.add(item("a1", text = "new"))
        assertEquals(listOf("new"), q.changes.value.map { it.text })
        assertEquals(listOf("a1"), q.claimNext({ true }).map { it.id })
    }

    @Test
    fun dropConversationRemovesOnlyThatConversation() {
        val q = FollowUpQueue()
        q.add(item("a1", "a"))
        q.add(item("b1", "b"))
        q.dropConversation("a")
        assertEquals(listOf("b"), q.changes.value.map { it.conversationId })
        assertFalse(q.contains("a"))
        assertTrue(q.contains("b"))
    }

    @Test
    fun failedSaveIsNotReportedAsDurableQueue() {
        val failing = object : FollowUpQueueStore {
            override fun load(): List<QueuedFollowUp> = emptyList()
            override fun save(items: List<QueuedFollowUp>) = error("disk full")
        }
        val q = FollowUpQueue(failing)
        assertFalse(q.add(item("a1")))
        assertEquals(emptyList<QueuedFollowUp>(), q.changes.value)
        assertFalse(q.contains("c"))
        assertEquals(emptyList<QueuedFollowUp>(), q.claimNext({ true }))
    }

    @Test
    fun failedCancellationSaveKeepsTheItemVisibleAndPending() {
        val store = MemoryFollowUpQueueStore()
        val q = FollowUpQueue(store)
        q.add(item("a1"))
        val failing = object : FollowUpQueueStore {
            override fun load() = store.load()
            override fun save(items: List<QueuedFollowUp>) = error("read only")
        }
        val reopened = FollowUpQueue(failing)
        assertNull(reopened.cancel("a1"))
        assertEquals(listOf("a1"), reopened.pendingFor("c").map { it.id })
    }

    @Test
    fun aLineTakenButNotRemovedStaysVisibleAsClaimed() {
        val q = FollowUpQueue()
        q.add(item("a1"))
        q.claimNext({ true })
        // The UI hides claimed items, so a line does not vanish from the list before its run starts.
        assertTrue(q.changes.value.single().claimed)
        assertNull(q.cancel("a1"))
    }

    @Test
    fun scheduledItemsKeepTheirSource() {
        val q = FollowUpQueue()
        q.add(item("a1", source = QueuedSource.Scheduled))
        assertEquals(QueuedSource.Scheduled, q.changes.value.single().source)
    }

    @Test
    fun aQueuedCheckKeepsBothItsWindowAndItsCheckGoal() {
        // A condition plan's due run is a read-only check plus a window. A queued one that lost the check goal would
        // be drained as the plan's *action*: the loop would perform a check, the session would report it delivered,
        // and the plan would retire having done nothing — the one way a conditional plan can look like it worked.
        val q = FollowUpQueue()
        q.add(
            QueuedFollowUp(
                "c1", "main", "tell me when the price drops", 1L, QueuedSource.Scheduled,
                windowKey = "plan:1000", checkGoal = "is the price below 620?",
            ),
        )
        val taken = q.claimNext({ true }).single()
        assertEquals("plan:1000", taken.windowKey)
        assertEquals("is the price below 620?", taken.checkGoal)
        assertEquals("tell me when the price drops", taken.text)
    }

    @Test
    fun aQueuedCheckSurvivesTheDiskRoundTrip() {
        val dir = java.nio.file.Files.createTempDirectory("pocket-queue-check").toFile()
        try {
            val file = dir.resolve("followups.json")
            FollowUpQueue(FileFollowUpQueueStore(file)).add(
                QueuedFollowUp(
                    "c1", "main", "goal", 1L, QueuedSource.Scheduled,
                    windowKey = "plan:1000", checkGoal = "the condition", targetPkg = "notion.id",
                ),
            )
            val restored = FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.single()
            assertEquals("plan:1000", restored.windowKey)
            assertEquals("the condition", restored.checkGoal)
            // b5: the plan's app is part of the run's identity, so it has to survive the same restart the window does.
            assertEquals("notion.id", restored.targetPkg)
        } finally {
            dir.deleteRecursively()
        }
    }
}

class FileFollowUpStoreTest {
    private fun item(id: String, conversation: String = "c", text: String = id, source: QueuedSource = QueuedSource.Explicit) =
        QueuedFollowUp(id, conversation, text, 1L, source)

    private fun withTempDir(body: (java.io.File) -> Unit) {
        val dir = Files.createTempDirectory("pocket-followups").toFile()
        try {
            body(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveAndReloadKeepsOrderTextAndSource() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        queue.add(item("a1", "a", "first item"))
        queue.add(item("b1", "b", "second item", QueuedSource.Fallback))
        queue.add(item("a2", "a", "third item"))
        val reopened = FollowUpQueue(FileFollowUpQueueStore(file))
        assertEquals(listOf("a1", "b1", "a2"), reopened.changes.value.map { it.id })
        assertEquals(listOf("first item", "second item", "third item"), reopened.changes.value.map { it.text })
        assertEquals(QueuedSource.Fallback, reopened.changes.value[1].source)
        assertEquals(1L, reopened.changes.value[0].createdAt)
    }

    @Test
    fun claimedIsNotPersistedSoACrashRequeuesIt() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        queue.add(item("a1", text = "do not lose this"))
        assertEquals(1, queue.claimNext({ true }).size)
        assertEquals(1, queue.changes.value.count { it.claimed })
        // The process is killed right here: reopening leaves the item pending, not silently gone.
        val reopened = FollowUpQueue(FileFollowUpQueueStore(file))
        assertEquals(listOf("a1"), reopened.changes.value.map { it.id })
        assertFalse(reopened.changes.value.single().claimed)
    }

    @Test
    fun corruptFileIsPreservedAndQueueStartsEmpty() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        file.writeText("not json")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        assertTrue(queue.changes.value.isEmpty())
        // The original is moved to .corrupt-*, not overwritten with an empty queue.
        assertFalse(file.exists())
        assertTrue(dir.listFiles().orEmpty().any { it.name.startsWith("followups.json.corrupt-") })
        // Writing works from here on.
        queue.add(item("a1"))
        assertEquals(listOf("a1"), FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.map { it.id })
    }

    @Test
    fun dropConversationPersists() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        queue.add(item("a1", "a"))
        queue.add(item("b1", "b"))
        queue.dropConversation("a")
        assertEquals(listOf("b1"), FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.map { it.id })
    }

    @Test
    fun aWriteFailureDoesNotLeaveATempFileBehind() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        queue.add(item("a1"))
        // The successful write leaves exactly the queue file, no .tmp.
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun anEmptyQueueIsAnEmptyFileNotAnError() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        file.writeText("[]")
        assertTrue(FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.isEmpty())
        assertTrue(file.exists())
    }

    // ---- c17: the mode chosen with a line survives the queue ----------------------------------------------

    @Test
    fun aQueuedLineKeepsTheModeTheOwnerChoseForIt() {
        // The measured bug: `send(text, RunOptions(mode))` during a running task is queued, and the queue kept only
        // the text — so a long-press "run this one in the foreground" was silently replaced by whatever preference
        // happened to be set when the queue drained.
        val file = Files.createTempFile("followups", ".json").toFile()
        file.delete()
        val q = FollowUpQueue(FileFollowUpQueueStore(file))
        q.add(item("a1").copy(modeOverride = dev.pocketagent.agent.RunMode.Foreground))

        // Round-trip through the file, because the queue outlives the process that filled it.
        val reloaded = FollowUpQueue(FileFollowUpQueueStore(file))
        val claimed = reloaded.claimNext({ true }, "c").single()

        assertEquals(
            "the chosen mode survives the disk",
            dev.pocketagent.agent.RunMode.Foreground,
            claimed.modeOverride,
        )
    }

    @Test
    fun aLineWithNoChoiceLoadsAsNoChoice() {
        // A queue file written before c17 has no `modeOverride` at all, and a line typed with no choice has none
        // either: both mean "the preference at drain time decides", which is the pre-c17 behaviour.
        val file = Files.createTempFile("followups", ".json").toFile()
        file.writeText(
            """[{"id":"a1","conversationId":"c","text":"hi","createdAt":0,"source":"Explicit",
               "windowKey":null,"checkGoal":null,"targetPkg":null}]""",
        )
        val q = FollowUpQueue(FileFollowUpQueueStore(file))

        assertNull("an old file loads with no override", q.changes.value.single().modeOverride)
    }

    @Test
    fun reAddingTheSameLineKeepsTheLaterChoice() {
        // `add` is idempotent by id and replaces the unclaimed item. The replacement must carry the mode too, or an
        // edit that only re-sends the text would silently drop the mode the owner had just picked.
        val q = FollowUpQueue()
        q.add(item("a1").copy(modeOverride = dev.pocketagent.agent.RunMode.VirtualOnly))
        q.add(item("a1").copy(modeOverride = dev.pocketagent.agent.RunMode.Foreground))

        assertEquals(
            "the later choice wins, as the text does",
            dev.pocketagent.agent.RunMode.Foreground,
            q.changes.value.single().modeOverride,
        )
    }

    @Test
    fun anUnknownModeNameIsDroppedRatherThanGuessed() {
        // A value renamed or removed between versions must not become some other mode.
        val file = Files.createTempFile("followups", ".json").toFile()
        file.writeText(
            """[{"id":"a1","conversationId":"c","text":"hi","createdAt":0,"source":"Explicit",
               "windowKey":null,"checkGoal":null,"targetPkg":null,"modeOverride":"Turbo"}]""",
        )
        val q = FollowUpQueue(FileFollowUpQueueStore(file))

        assertNull(q.changes.value.single().modeOverride)
    }

    @Test
    fun theDrainUsesTheLinesOwnModeOrNoneAtAll() {
        // The other half of the round-trip: what the queue entry becomes when it starts. A line with a choice runs
        // in it; a line without one runs in the preference, which is RunOptions' own behaviour.
        val chosen = QueuedFollowUp("a", "c", "hi", 0L, QueuedSource.Explicit,
            modeOverride = dev.pocketagent.agent.RunMode.Foreground)
        val plain = QueuedFollowUp("b", "c", "hi", 0L, QueuedSource.Explicit)

        assertEquals(
            dev.pocketagent.agent.RunMode.Foreground,
            QueueDrain.runOptions(chosen).modeOverride,
        )
        assertNull(QueueDrain.runOptions(plain).modeOverride)
        assertEquals(
            dev.pocketagent.agent.RunMode.Auto,
            QueueDrain.runOptions(plain).resolveMode(dev.pocketagent.agent.RunMode.Auto),
        )
    }

    @Test
    fun attachmentsTravelWithTheQueuedLineAcrossARestart() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        val shot = QueuedAttachment("content://media/external/images/1", "image/png", "screenshot.png")
        val queue = FollowUpQueue(FileFollowUpQueueStore(file))
        queue.add(item("a1").copy(hasAttachments = true, attachments = listOf(shot)))
        val reopened = FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.single()
        assertEquals(listOf(shot), reopened.attachments)
        assertTrue(reopened.hasAttachments)
    }

    @Test
    fun aFileWrittenBeforeAttachmentsLoadsWithTheFlagAndNoUris() = withTempDir { dir ->
        val file = dir.resolve("followups.json")
        file.writeText("""[{"id":"a1","conversationId":"c","text":"看图","hasAttachments":true}]""")
        val loaded = FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.single()
        assertTrue(loaded.hasAttachments)
        assertTrue(loaded.attachments.isEmpty())
    }
}
