package dev.pocketagent.trigger

/*
 * M09: what survives a process restart, and what a time-zone change moves.
 *
 * The store is the only memory a trigger has: the process that armed the alarm can be killed by the system before
 * it ever fires, and the next launch is the only chance to arm it again. These three rules are the ones a restart
 * can break, and each was a real risk in the port:
 *
 *  - a rule the owner switched **off** must stay off — re-arming from the ledger must not resurrect it;
 *  - a "每天 19:00" rule follows the *device's* zone: travelling does not make it fire at the old local time;
 *  - a window that was already claimed and dispatched must not be claimed again by the restarted process.
 */

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TriggerRestoreTest {

    private fun tempFile(): File {
        val dir = Files.createTempDirectory("trigger-restore").toFile()
        return File(dir, "triggers.json")
    }

    private fun engine(
        store: TriggerStore,
        onAlarm: (Long?) -> Unit = {},
        dispatch: (TriggerDefinition, TriggerWindow) -> Unit = { _, _ -> },
    ) = TriggerEngine(store, onAlarm, dispatch = dispatch)

    @Test
    fun cancelledRuleStaysCancelledAcrossRestart() {
        val file = tempFile()
        val now = 1_700_000_000_000L
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("daily", "thread", "water the plants", nextAtMs = now + 60_000))
        // The page's switch: the plan is disabled, not deleted.
        assertTrue(engine(store).setEnabled("daily", false, now))
        assertEquals(false, store.get("daily")?.enabled)

        // The process dies here. A new one reads the file and re-arms everything in it — except this one.
        var fired = 0
        val restartedStore = FileTriggerStore(file)
        val restarted = engine(restartedStore, dispatch = { _, _ -> fired++ })
        restarted.rearm(now)
        restarted.fire(now + 3_600_000L)

        assertEquals(0, fired, "a cancelled rule must not run after a restart")
        assertFalse(restartedStore.get("daily")!!.enabled, "and it is still cancelled on disk")
        assertTrue(restartedStore.windows().isEmpty(), "and nothing was claimed for it")
    }

    @Test
    fun dailyRuleFollowsTimezoneChange() {
        val file = tempFile()
        val now = 1_700_000_000_000L
        val store = FileTriggerStore(file)
        val shanghai = "Asia/Shanghai"
        val plan = TriggerDefinition(
            id = "daily",
            threadId = "thread",
            goal = "take the pill",
            nextAtMs = nextCalendarAt(listOf("19:00"), shanghai, emptyList(), now),
            calendarTime = "19:00",
            calendarZone = shanghai,
        )
        store.upsert(plan)
        val before = store.get("daily")!!.nextAtMs

        // The device moves to New York: the plan means "19:00 here", not "19:00 in Shanghai".
        val restarted = FileTriggerStore(file)
        engine(restarted).rezone(now, shanghai, ZoneId.of("America/New_York"))

        val moved = restarted.get("daily")!!
        assertEquals("America/New_York", moved.calendarZone, "the plan follows the device's zone")
        assertEquals(
            LocalTime.of(19, 0),
            Instant.ofEpochMilli(moved.nextAtMs).atZone(ZoneId.of("America/New_York")).toLocalTime(),
            "and 19:00 now means the new local time",
        )
        assertNotEquals(before, moved.nextAtMs, "which is a different instant from the old one")
        assertTrue(moved.enabled, "a zone change does not cancel a plan")
    }

    @Test
    fun restartDoesNotRefireSameWindow() {
        val file = tempFile()
        val now = 1_700_000_000_000L
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("once", "thread", "send the report", nextAtMs = now))

        var fired = 0
        val first = engine(store, dispatch = { _, _ -> fired++ })
        first.fire(now)
        assertEquals(1, fired)
        val window = store.windows().single()
        assertEquals(TriggerWindowState.Dispatched, window.state, "the claim is on disk before dispatch returns")

        // Restart: a new store reads the same file, and the alarm goes off again (the system re-delivers it, or the
        // app re-arms and fires at the same overdue instant).
        val restartedStore = FileTriggerStore(file)
        val restarted = engine(restartedStore, dispatch = { _, _ -> fired++ })
        restarted.fire(now)
        assertEquals(1, fired, "the same window must not dispatch twice")
        assertEquals(1, restartedStore.windows().size, "and the ledger has one window, not two")

        // A claimed-but-unconfirmed window is marked unknown, never re-claimed: the host may already have run it.
        val claimedOnly = FileTriggerStore(file)
        claimedOnly.mark(claimedOnly.windows().single().key, TriggerWindowState.Claimed)
        val third = engine(claimedOnly, dispatch = { _, _ -> fired++ })
        third.rearm(now)
        third.fire(now)
        assertEquals(TriggerWindowState.Unknown, claimedOnly.windows().single().state)
        assertEquals(1, fired, "a window whose outcome is unknown is not retried")
    }

    @Test
    fun anIdleOnlyPlanIsNotClaimedWhileThePhoneIsBusy() {
        // `TriggerRuntime.fire` refuses to claim while a task is in front: a claimed window that nobody dispatches
        // would be recorded as unknown and the owner would lose a run for no reason. The plan is simply left due.
        val file = tempFile()
        val now = 1_700_000_000_000L
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("once", "thread", "goal", nextAtMs = now, idleOnly = true))
        var fired = 0
        val busy = TriggerEngine(store, {}, isIdle = { false }, dispatch = { _, _ -> fired++ })
        busy.fire(now)
        assertEquals(0, fired)
        assertTrue(store.windows().isEmpty(), "nothing is claimed while the phone is busy")
        // And it is claimed once the phone goes idle, so the plan is not lost.
        val idle = TriggerEngine(store, {}, isIdle = { true }, dispatch = { _, _ -> fired++ })
        idle.fire(now)
        assertEquals(1, fired)
    }

    @Test
    fun aOneShotWithATakenSlotIsNotArmedAgain() {
        // The other half of the same rule: no claim, no alarm. Arming at an overdue due time would fire at once,
        // claim nothing, and spin like that forever.
        val file = tempFile()
        val now = 1_700_000_000_000L
        val store = FileTriggerStore(file)
        store.upsert(TriggerDefinition("once", "thread", "goal", nextAtMs = now))
        val armed = mutableListOf<Long?>()
        val first = engine(store, onAlarm = { armed += it }, dispatch = { _, _ -> })
        first.fire(now)
        assertEquals(1, armed.size, "the first arm happened before the fire")

        val restartedStore = FileTriggerStore(file)
        val restarted = engine(restartedStore, onAlarm = { armed += it }, dispatch = { _, _ -> })
        restarted.rearm(now)
        assertEquals(null, armed.last(), "a plan whose window already ran arms nothing")
    }
}
