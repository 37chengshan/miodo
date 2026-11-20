package dev.pocketagent.resume

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Portions derived from Poki (AGPL-3.0, native/ios-app/Poki/Sessions/SessionStore.swift — `ChatContinuation`)
 * and wangzan101/Mika (Apache-2.0, task/RunRecovery.kt). See the sources' headers and NOTICE.
 */

class ContinuationResolverTest {
    private fun run(id: String, goal: String, stoppedAt: Long, done: Int = 0, timeBound: Boolean = false) =
        InterruptedRun(id, goal, startedAtMs = stoppedAt - 60_000, stoppedAtMs = stoppedAt, doneCount = done, timeBound = timeBound)

    private val bookRoom = run("r1", "订明天的会议室", stoppedAt = 1_000, done = 3)
    private val sendMum = run("r2", "给妈妈发消息", stoppedAt = 2_000, done = 1)

    @Test
    fun anOrdinaryMessageIsANewTask() {
        assertEquals(Continuation.NewTask, ContinuationResolver.resolve("给妈妈发消息", listOf(bookRoom)))
        assertEquals(Continuation.NewTask, ContinuationResolver.resolve("", listOf(bookRoom)))
    }

    @Test
    fun aBareContinueWithOneCandidateResumesIt() {
        val resolved = ContinuationResolver.resolve("继续", listOf(bookRoom))
        assertEquals(Continuation.Resume(bookRoom), resolved)
        assertEquals(Continuation.Resume(bookRoom), ContinuationResolver.resolve("continue", listOf(bookRoom)))
        assertEquals(Continuation.Resume(bookRoom), ContinuationResolver.resolve("继续。", listOf(bookRoom)))
    }

    @Test
    fun severalCandidatesNeedAQuestionRatherThanAGuess() {
        // Never pick between two runs: resuming the wrong one is worse than asking.
        val resolved = ContinuationResolver.resolve("继续", listOf(bookRoom, sendMum))
        assertTrue(resolved is Continuation.Clarify)
        assertEquals(listOf("r2", "r1"), (resolved as Continuation.Clarify).choices.map { it.id }, "newest first")
    }

    @Test
    fun aNamingContinueResumesTheOneItNames() {
        assertEquals(Continuation.Resume(sendMum), ContinuationResolver.resolve("继续 给妈妈发消息", listOf(bookRoom, sendMum)))
    }

    @Test
    fun anOrdinalOrDigitAnswersTheOfferedList() {
        val choices = listOf(sendMum, bookRoom)
        assertEquals(Continuation.Resume(sendMum), ContinuationResolver.resolve("1", emptyList(), choices))
        assertEquals(Continuation.Resume(bookRoom), ContinuationResolver.resolve("第二个", emptyList(), choices))
        assertEquals(Continuation.Resume(bookRoom), ContinuationResolver.resolve("the second one", emptyList(), choices))
        // Out of range re-offers rather than guessing.
        assertTrue(ContinuationResolver.resolve("7", emptyList(), choices) is Continuation.Clarify)
    }

    @Test
    fun nothingToContinueIsANewTaskNotAnError() {
        assertEquals(Continuation.NewTask, ContinuationResolver.resolve("继续", emptyList()))
    }

    @Test
    fun onlyTheBeginningOfAMessageCountsAsARequest() {
        assertTrue(ContinuationResolver.isRequest("继续做"))
        assertTrue(ContinuationResolver.isRequest("Continue the task"))
        assertFalse(ContinuationResolver.isRequest("我不继续了"))
        assertFalse(ContinuationResolver.isRequest("可以继续吗"))
    }

    @Test
    fun aStaleTimeBoundRunNeedsAConfirmation() {
        // "3 点前下单" resumed four hours later is about a moment that has passed: ask before spending a run.
        val timed = run("r3", "3 点前下单", stoppedAt = 0, timeBound = true)
        assertFalse(ContinuationResolver.resumeNeedsConfirmation(timed, nowMs = 10 * 60_000))
        assertTrue(ContinuationResolver.resumeNeedsConfirmation(timed, nowMs = ContinuationResolver.STALE_MS + 1))
        assertFalse(
            ContinuationResolver.resumeNeedsConfirmation(timed.copy(timeBound = false), nowMs = 10 * ContinuationResolver.STALE_MS),
            "a goal with no deadline does not go stale",
        )
    }
}

class CheckpointLedgerTest {
    private var now = 1_000L
    private fun ledger(store: CheckpointStore = MemoryCheckpointStore()) = CheckpointLedger(store, now = { now })

    private fun checkpoint(id: String = "r1", done: List<String> = emptyList()) = RunCheckpoint(
        runId = id,
        goal = "订会议室",
        app = "Settings",
        pkg = "com.android.settings",
        startedAtMs = 100,
        updatedAtMs = now,
        done = done,
    )

    @Test
    fun writingReplacesTheRunsOwnCheckpoint() {
        val l = ledger()
        l.write(checkpoint(done = listOf("tap:Search")))
        now = 2_000
        l.write(checkpoint(done = listOf("tap:Search", "type:room")))
        assertEquals(1, l.resumable().size, "one run, one checkpoint")
        assertEquals(listOf("tap:Search", "type:room"), l.get("r1")!!.done)
    }

    @Test
    fun aNewProcessMarksOpenRunsInterrupted() {
        // The process died while the run was going: it must not be left looking alive, and it must be resumable.
        val l = ledger()
        l.write(checkpoint())
        assertEquals(1, l.markInterrupted())
        assertEquals(CheckpointLedger.INTERRUPTED, l.get("r1")!!.endReason)
        assertTrue(l.get("r1")!!.interrupted)
        assertEquals(listOf("r1"), l.resumable().map { it.runId })
        assertEquals(0, l.markInterrupted(), "a second pass has nothing to mark")
    }

    @Test
    fun aFinishedRunIsNotOfferedForContinuation() {
        val l = ledger()
        l.write(checkpoint())
        l.finish("r1", "done", answer = "订好了")
        assertFalse(l.get("r1")!!.interrupted)
        assertTrue(l.resumable().isEmpty(), "there is nothing to continue in a task that finished")
        assertEquals("订好了", l.get("r1")!!.answer)
    }

    @Test
    fun aStoppedRunIsNotOfferedButAFailedOneIs() {
        val l = ledger()
        l.write(checkpoint("stopped"))
        l.finish("stopped", "stopped")
        l.write(checkpoint("failed"))
        l.finish("failed", "failed")
        l.write(checkpoint("timeout"))
        l.finish("timeout", "time")
        assertEquals(setOf("failed", "timeout"), l.resumable().map { it.runId }.toSet())
    }

    @Test
    fun onlyTheNewestCheckpointsAreKept() {
        val l = CheckpointLedger(MemoryCheckpointStore(), keep = 3, now = { now })
        repeat(6) { i ->
            now = 1_000L + i
            l.write(checkpoint("r$i"))
        }
        val kept = l.resumable().map { it.runId }
        assertEquals(listOf("r5", "r4", "r3"), kept)
    }

    @Test
    fun theCandidatesCarryWhatTheOwnerWillSee() {
        val l = ledger()
        l.write(checkpoint("r1", done = listOf("a", "b", "c")))
        l.markInterrupted()
        val candidates = l.resumableRuns { it.goal.contains("3 点") }
        assertEquals(1, candidates.size)
        val candidate = candidates.single()
        assertEquals("订会议室", candidate.goal)
        assertEquals(3, candidate.doneCount)
        assertEquals(now, candidate.stoppedAtMs)
        assertFalse(candidate.timeBound)
    }

    @Test
    fun theFileKeepsTheCheckpoints() {
        val dir = java.nio.file.Files.createTempDirectory("pocket-checkpoints").toFile()
        try {
            val file = dir.resolve("checkpoints.json")
            val first = CheckpointLedger(FileCheckpointStore(file), now = { now })
            first.write(checkpoint(done = listOf("tap:Search")))
            first.finish("r1", CheckpointLedger.INTERRUPTED)
            val second = CheckpointLedger(FileCheckpointStore(file), now = { now })
            assertEquals(listOf("tap:Search"), second.get("r1")!!.done)
            assertEquals(CheckpointLedger.INTERRUPTED, second.get("r1")!!.endReason)
            assertEquals(listOf("r1"), second.resumable().map { it.runId })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aCorruptFileIsSetAside() {
        val dir = java.nio.file.Files.createTempDirectory("pocket-checkpoints").toFile()
        try {
            val file = dir.resolve("checkpoints.json")
            file.writeText("not json")
            val l = CheckpointLedger(FileCheckpointStore(file), now = { now })
            assertNull(l.get("r1"))
            assertTrue(dir.listFiles().orEmpty().any { it.name.endsWith(".corrupt") })
            // And it still writes from here on.
            l.write(checkpoint())
            assertEquals(listOf("r1"), l.resumable().map { it.runId } + listOf("r1").take(0))
        } finally {
            dir.deleteRecursively()
        }
    }
}
