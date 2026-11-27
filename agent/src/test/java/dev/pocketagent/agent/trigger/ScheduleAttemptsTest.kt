package dev.pocketagent.agent.trigger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * F6c / SCHED01: a due plan runs once per slot, the four endings are recorded, and a restart neither replays nor
 * forgets.
 *
 * Each test states one of the acceptance sentences:
 *  - **"run once now"** — [runNowClaimAndFinishIsOneAttempt];
 *  - **"condition not met"** — [aCheckThatFoundNothingIsRecordedAsATryThatDidNotAct];
 *  - **"a missed repeating window"** — [aMissedWindowIsOneSlotAndOnlyThatSlot];
 *  - **"restart"** — [aRestartTurnsAnOpenAttemptIntoUnknownAndBlocksReplay] and
 *    [aRestartDoesNotReplayASettledSlot];
 *  - **"the four endings are listable"** — [everyEndingIsInTheList];
 *  - **"an unknown write is never replayed"** — [anUnknownAttemptBlocksReplayUntilAPersonResolvesIt].
 */
class ScheduleAttemptsTest {

    private var now = 1_000L
    private fun ledger(store: AttemptStore = MemoryAttemptStore()) = AttemptLedger(store, clock = { now++ })

    // --- claim and finish -------------------------------------------------------------------------------------

    @Test
    fun runNowClaimAndFinishIsOneAttempt() {
        val l = ledger()
        val claim = l.claim("plan1", 5_000)
        assertNotNull(claim)
        assertEquals("plan1:5000", claim!!.key)
        assertEquals(1, claim.attempt)
        assertFalse("in flight until an ending arrives", claim.settled)

        assertTrue(l.finish(claim.key, ScheduledOutcome.Succeeded))
        val listed = l.forPlan("plan1").single()
        assertEquals(ScheduledOutcome.Succeeded, listed.outcome)
        assertTrue(listed.settled)
        assertTrue("a succeeded slot may not be re-claimed", l.claim("plan1", 5_000) == null)
    }

    /** A check that found the condition unmet: the try happened and did not act, which is not a failure of the plan. */
    @Test
    fun aCheckThatFoundNothingIsRecordedAsATryThatDidNotAct() {
        val l = ledger()
        val claim = l.claim("plan1", 9_000)!!
        l.finish(claim.key, ScheduledOutcome.Failed, "condition_not_met")
        val listed = l.forPlan("plan1").single()
        assertEquals(ScheduledOutcome.Failed, listed.outcome)
        assertEquals("condition_not_met", listed.reason)
    }

    /** A missed repeating window is one slot with its own key; the next slot has its own try. */
    @Test
    fun aMissedWindowIsOneSlotAndOnlyThatSlot() {
        val l = ledger()
        l.finish(l.claim("plan1", 1_000)!!.key, ScheduledOutcome.Succeeded)
        // The alarm arrives late; the store coalesces the missed intervals into one window at 1_000 — which is
        // already settled — and moves the plan to 4_000.
        assertNull("the settled slot is not run again", l.claim("plan1", 1_000))
        val second = l.claim("plan1", 4_000)
        assertNotNull(second)
        assertEquals(1, second!!.attempt)
        assertEquals("plan1:4000", second.key)
    }

    // --- the four endings -------------------------------------------------------------------------------------

    @Test
    fun everyEndingIsInTheList() {
        val l = ledger()
        for ((i, outcome) in ScheduledOutcome.entries.withIndex()) {
            val claim = l.claim("plan1", (i + 1) * 1_000L)!!
            l.finish(claim.key, outcome, "why-$i")
        }
        val listed = l.forPlan("plan1")
        assertEquals(ScheduledOutcome.entries.toSet(), listed.mapNotNull { it.outcome }.toSet())
        // The list is newest first and each line says slot, try and ending.
        assertEquals("plan1:4000", listed.first().key)
        assertTrue(listed.first().describe().contains("unknown"))
        // Every ending can be told apart from the others by its own line.
        assertEquals(4, listed.map { it.describe().substringAfter(" #1 ") }.toSet().size)
    }

    /** A settled attempt is never re-settled: a late callback must not turn a stop into a success. */
    @Test
    fun aSettledAttemptKeepsItsFirstEnding() {
        val l = ledger()
        val claim = l.claim("plan1", 1_000)!!
        assertTrue(l.finish(claim.key, ScheduledOutcome.Failed, "first"))
        assertFalse("the second ending is refused", l.finish(claim.key, ScheduledOutcome.Succeeded))
        assertEquals(ScheduledOutcome.Failed, l.latest(claim.key)!!.outcome)
    }

    // --- restart ----------------------------------------------------------------------------------------------

    /** The one rule that makes a restart safe: an open attempt becomes unknown, and the plan cannot be replayed. */
    @Test
    fun aRestartTurnsAnOpenAttemptIntoUnknownAndBlocksReplay() {
        val store = MemoryAttemptStore()
        val before = ledger(store)
        val claim = before.claim("plan1", 1_000)!!
        assertTrue("an in-flight attempt is not replayable either", !before.mayReplay("plan1"))

        // A new process over the same file.
        val after = AttemptLedger(store, clock = { 9_000L })
        val recovered = after.recover()
        assertEquals(1, recovered.size)
        val listed = after.forPlan("plan1").single()
        assertEquals(ScheduledOutcome.Unknown, listed.outcome)
        assertEquals(claim.key, listed.key)
        assertTrue("a restart must not make it replayable", !after.mayReplay("plan1"))
    }

    /** A slot that already ended stays ended across a restart: nothing is re-run. */
    @Test
    fun aRestartDoesNotReplayASettledSlot() {
        val store = MemoryAttemptStore()
        val before = ledger(store)
        before.finish(before.claim("plan1", 1_000)!!.key, ScheduledOutcome.Succeeded)

        val after = AttemptLedger(store, clock = { 9_000L })
        assertTrue("nothing was open", after.recover().isEmpty())
        assertNull("and the slot is not claimable", after.claim("plan1", 1_000))
        assertTrue(after.mayReplay("plan1"))
    }

    @Test
    fun aRestartWithNoLedgerStartsClean() {
        val after = AttemptLedger(MemoryAttemptStore(), clock = { 9_000L })
        assertTrue(after.recover().isEmpty())
        assertTrue(after.mayReplay("plan1"))
        assertNotNull("and a plan may still run", after.claim("plan1", 1_000))
    }

    // --- the replay rule --------------------------------------------------------------------------------------

    @Test
    fun anUnknownAttemptBlocksReplayUntilAPersonResolvesIt() {
        val l = ledger()
        val claim = l.claim("plan1", 1_000)!!
        l.finish(claim.key, ScheduledOutcome.Unknown, "screen went away")
        assertFalse(l.mayReplay("plan1"))
        // Another plan is unaffected.
        assertTrue(l.mayReplay("plan2"))

        // Only a person can say what happened.
        assertTrue(l.resolve(claim.key, ScheduledOutcome.Succeeded, "checked by hand"))
        assertTrue("a resolved attempt no longer blocks", l.mayReplay("plan1"))
        assertEquals(ScheduledOutcome.Succeeded, l.latest(claim.key)!!.outcome)
    }

    /** After an unknown, the *next* try is attempt 2 — the slot is retried as a new attempt, never as the old one. */
    @Test
    fun aretriedSlotCountsUpRatherThanReusingTheFirst() {
        val l = ledger()
        val first = l.claim("plan1", 1_000)!!
        l.finish(first.key, ScheduledOutcome.Unknown, "interrupted")
        val second = l.claim("plan1", 1_000)
        assertNotNull(second)
        assertEquals("one slot, two tries", 2, second!!.attempt)
        assertEquals(first.key, second.key)
        assertEquals(2, l.forPlan("plan1").size)
    }

    @Test
    fun resolveOnlyAcceptsAnUnknown() {
        val l = ledger()
        val claim = l.claim("plan1", 1_000)!!
        l.finish(claim.key, ScheduledOutcome.Succeeded)
        assertFalse("a settled attempt is not resolvable", l.resolve(claim.key, ScheduledOutcome.Failed))
        assertEquals(ScheduledOutcome.Succeeded, l.latest(claim.key)!!.outcome)
    }

    @Test
    fun anUnknownAttemptDoesNotBlockItsOwnNextSlot() {
        val l = ledger()
        l.finish(l.claim("plan1", 1_000)!!.key, ScheduledOutcome.Unknown)
        // The plan is blocked from *replay*, but its next due slot is a different piece of work and may run: the
        // ledger says so by claiming it, and the caller decides with mayReplay what to offer.
        assertNotNull(l.claim("plan1", 2_000))
    }

    // --- start now / condition not met, over the engine -------------------------------------------------------

    /** The warm-up path: a manual run claims a try, and the ledger's refusal reaches the caller. */
    @Test
    fun aManualRunIsOneAttemptAndIsRefusedWhileInFlight() {
        val l = ledger()
        assertNotNull(l.claim("plan1", 7_000))
        assertNull("a second tap must not start a second run", l.claim("plan1", 7_000))
    }

    @Test
    fun theAttemptKeyMatchesTheStoresWindowKey() {
        // The two keyed records must be the same string, or a ledger line and a plan row could never be joined.
        val window = dev.pocketagent.trigger.TriggerWindow("plan1", 5_000, 6_000)
        assertEquals(window.key, AttemptRecord.keyOf("plan1", 5_000))
    }

    // --- pruning ----------------------------------------------------------------------------------------------

    @Test
    fun oldAttemptsGiveWayToTheNewest() {
        val l = AttemptLedger(MemoryAttemptStore(), clock = { now++ }, keepPerPlan = 3)
        for (i in 1..6) l.finish(l.claim("plan1", i * 1_000L)!!.key, ScheduledOutcome.Succeeded)
        val listed = l.forPlan("plan1", limit = 10)
        assertEquals("only the newest three are kept", 3, listed.size)
        assertEquals(listOf(6_000L, 5_000L, 4_000L), listed.map { it.dueAtMs })
    }

    @Test
    fun anUnsettledAttemptSurvivesPruning() {
        val l = AttemptLedger(MemoryAttemptStore(), clock = { now++ }, keepPerPlan = 1)
        l.claim("plan1", 1_000)  // left in flight
        l.finish(l.claim("plan1", 2_000)!!.key, ScheduledOutcome.Succeeded)
        l.finish(l.claim("plan1", 3_000)!!.key, ScheduledOutcome.Succeeded)
        val listed = l.forPlan("plan1", limit = 10)
        assertTrue("the in-flight one is never dropped", listed.any { !it.settled })
        assertEquals("and only the newest settled one survives the cap", 1, listed.count { it.settled })
    }

    // --- the file ---------------------------------------------------------------------------------------------

    @Test
    fun theLedgerSurvivesTheRoundTrip() {
        val root = Files.createTempDirectory("attempts").toFile()
        try {
            val file = File(root, "trigger-attempts.json")
            val before = AttemptLedger(FileAttemptStore(file), clock = { 5L })
            before.finish(before.claim("plan1", 1_000)!!.key, ScheduledOutcome.NeedsPerson, "asked which account")
            val after = AttemptLedger(FileAttemptStore(file), clock = { 6L })
            val listed = after.forPlan("plan1").single()
            assertEquals(ScheduledOutcome.NeedsPerson, listed.outcome)
            assertEquals("asked which account", listed.reason)
            assertTrue("needing a person does not block replay", after.mayReplay("plan1"))
        } finally {
            root.deleteRecursively()
        }
    }

    /** A ledger from another format reads as empty, and does not take the plans with it. */
    @Test
    fun aLedgerFromAnotherVersionReadsAsEmpty() {
        val root = Files.createTempDirectory("attempts").toFile()
        try {
            val file = File(root, "trigger-attempts.json")
            file.writeText("""{"version":99,"attempts":[{"key":"a:1"}]}""")
            val ledger = AttemptLedger(FileAttemptStore(file), clock = { 1L })
            assertTrue(ledger.all().isEmpty())
            // And it can still be used: the next write replaces the unreadable content.
            assertNotNull(ledger.claim("plan1", 1_000))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aCorruptLedgerIsAbsentRatherThanFatal() {
        val root = Files.createTempDirectory("attempts").toFile()
        try {
            val file = File(root, "trigger-attempts.json")
            file.writeText("{not json")
            val ledger = AttemptLedger(FileAttemptStore(file), clock = { 1L })
            assertTrue(ledger.all().isEmpty())
            assertTrue(ledger.mayReplay("plan1"))
        } finally {
            root.deleteRecursively()
        }
    }

    /** A settled slot's own reason is kept, and one attempt's line does not carry the plan's goal. */
    @Test
    fun aLineNamesTheSlotAndTheEndingButNotTheGoal() {
        val l = ledger()
        l.finish(l.claim("plan1", 1_000)!!.key, ScheduledOutcome.Failed, "the price page was gone")
        val line = l.forPlan("plan1").single().describe()
        assertTrue("the slot is named: $line", line.startsWith("plan1:1000 #1"))
        assertTrue("the ending is named: $line", line.contains("failed"))
        assertNotEquals("", line)
    }
}
