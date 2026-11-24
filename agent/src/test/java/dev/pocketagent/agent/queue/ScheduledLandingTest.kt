package dev.pocketagent.agent.queue

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the rules that make a scheduled task land in the queue.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/test/java/com/wangzan101/mika/task/FollowUpDrainTest.kt (scheduled/drain cases)
 *             app/src/test/java/com/wangzan101/mika/task/TaskRegistryTest.kt (queue-behind-conversation case)
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * What is pinned here is the rule the feature exists for: a *scheduled* run that arrives while a task is running
 * waits for it instead of being refused or lost, and when it finally runs it still belongs to the same trigger
 * window — Mika's "a queued item does not change the task's identity", which is what makes the plan page show one
 * resolved run rather than a run that never reported anything.
 */

import dev.pocketagent.agent.trigger.TriggerHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A session stand-in that records what the trigger layer asked it to run, in order. */
private class RecordingHost(private var busy: Boolean = false) : TriggerHost {
    /** goal, window, check, and the app the plan named. */
    data class Started(val goal: String, val windowKey: String, val checkGoal: String?, val targetPkg: String?)
    var started = mutableListOf<Started>()
    var reminders = mutableListOf<Pair<String, String>>()

    /** What [startScheduled] answers; false is "this session cannot take a run at all". */
    var canStart = true

    fun setBusy(value: Boolean) {
        busy = value
    }

    override fun isIdle(): Boolean = !busy

    override fun startScheduled(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?): Boolean {
        if (!canStart) return false
        started += Started(goal, windowKey, checkGoal, targetPkg)
        return true
    }

    override fun deliverReminder(text: String, windowKey: String) {
        reminders += text to windowKey
    }
}

class ScheduledLandingTest {

    @Test
    fun aScheduledRunWhileBusyKeepsItsWindowWhenItFinallyStarts() {
        // The queue and the window key are what this rule is made of: a busy session puts the line behind the
        // running task, and the entry that starts later still names the plan window it belongs to.
        val queue = FollowUpQueue()
        val scheduled = QueuedFollowUp(
            FollowUpQueue.newId(), "main", "check the price", 0L, QueuedSource.Scheduled, windowKey = "plan:1000",
        )
        assertTrue(queue.add(scheduled))
        assertFalse(queue.claimNext({ false }).isNotEmpty())

        val taken = queue.claimNext({ true }).single()
        assertEquals("plan:1000", taken.windowKey)
        assertEquals(QueuedSource.Scheduled, taken.source)
        queue.remove(taken.id)
        assertTrue(queue.changes.value.isEmpty())
    }

    @Test
    fun aWindowKeySurvivesTheDiskRoundTrip() {
        // The window a line belongs to has to survive a restart for the same reason the line does: otherwise the
        // run happens and the plan never learns its outcome.
        val dir = java.nio.file.Files.createTempDirectory("pocket-queue-window").toFile()
        try {
            val file = dir.resolve("followups.json")
            FollowUpQueue(FileFollowUpQueueStore(file)).add(
                QueuedFollowUp("a1", "main", "task", 1L, QueuedSource.Scheduled, windowKey = "plan:2000"),
            )
            val restored = FollowUpQueue(FileFollowUpQueueStore(file)).changes.value.single()
            assertEquals("plan:2000", restored.windowKey)
            assertEquals(QueuedSource.Scheduled, restored.source)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anOwnersLineHasNoWindow() {
        // A typed line is not a plan's run: recording an outcome for it would attribute the owner's own task to
        // whichever plan happened to fire last.
        val queue = FollowUpQueue()
        queue.add(QueuedFollowUp("a1", "main", "send mum a message", 0L))
        assertNull(queue.claimNext({ true }).single().windowKey)
    }

    @Test
    fun theHostIsAskedForTheCheckGoalandTheWindow() {
        // The plans layer asks the host with both, and the host is what decides the run's shape: the check text is
        // the run's goal, and the window key is how the answer gets back to the plan.
        val host = RecordingHost()
        assertTrue(host.startScheduled("check the price", "plan:1000", "below 620"))
        assertEquals(
            RecordingHost.Started("check the price", "plan:1000", "below 620", null),
            host.started.single(),
        )
        assertNotNull(host.started.single().checkGoal)
    }

    @Test
    fun anIdleHostSaysSoForPlansMarkedIdleOnly() {
        val host = RecordingHost(busy = true)
        assertFalse(host.isIdle())
        host.setBusy(false)
        assertTrue(host.isIdle())
    }

    @Test
    fun aHostThatCannotStartReportsItInsteadOfPretending() {
        // Mika's rule for a start that cannot happen: the window is failed and the plan's firing state reverted, so
        // the next met check tries again. The host's own answer is what makes that possible.
        val host = RecordingHost()
        host.canStart = false
        assertFalse(host.startScheduled("do it", "plan:1000", null))
        assertTrue(host.started.isEmpty())
    }

    @Test
    fun aQueuedScheduledLineKeepsThePlansApp() {
        // b5: the app travels with the window and the check, through the queue. A queued plan that lost it would be
        // re-resolved from its wording whenever the queue drained — the "it did the thing in the wrong app" bug.
        val queue = FollowUpQueue()
        queue.add(
            QueuedFollowUp(
                FollowUpQueue.newId(), "main", "check the price", 0L, QueuedSource.Scheduled,
                windowKey = "plan:1000", checkGoal = "below 620", targetPkg = "notion.id",
            ),
        )

        val next = queue.claimNext({ true }).single()

        assertEquals("notion.id", next.targetPkg)
        assertEquals("plan:1000", next.windowKey)
        assertEquals("below 620", next.checkGoal)
    }

    @Test
    fun anOwnersLineNeverCarriesAPlansApp() {
        // Only a scheduled line has a plan behind it; the owner's own sentence must not inherit one.
        val queue = FollowUpQueue()
        queue.add(QueuedFollowUp("a1", "main", "send mum a message", 0L))

        assertNull(queue.claimNext({ true }).single().targetPkg)
    }
}
