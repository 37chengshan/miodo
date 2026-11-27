package dev.pocketagent.trigger

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — scheduled and conditional tasks.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/trigger/Triggers.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Two edits of substance, both stated where they happen:
 *   - `kotlinx.serialization` is gone. This module is plain JVM with its own strict JSON tree, so the
 *     persistence format lives in TriggerCodec. That also deletes Mika's primary-file/sidecar split,
 *     which existed only so an older release could still read the main file: there is no such release here.
 *   - overdue plans are dispatched by due time rather than insertion order.
 */

/** Who created the plan: a person, the model, or something outside the app. Display and tracing only. */
enum class TriggerSource { User, Model, External }

/** One plan. A null [intervalMs] with no [calendarTime] is a one-shot. */
data class TriggerDefinition(
    val id: String,
    val threadId: String,
    /** What runs at the due time: a task goal, or the reminder's own text when [reminderText] is set. */
    val goal: String,
    val nextAtMs: Long,
    /** null is a one-shot; an interval coalesces missed slots into one run. */
    val intervalMs: Long? = null,
    /** Check first (read-only), and only run [goal] when the check says the condition holds. */
    val conditionGoal: String? = null,
    val enabled: Boolean = true,
    /** Only run when no task is in the foreground; a busy device retries later. */
    val idleOnly: Boolean = false,
    /** Whether the last valid check found the condition met (a cooldown skip does not count). */
    val lastConditionMet: Boolean? = null,
    /** A fixed reminder: delivered directly at the due time, no model call. */
    val reminderText: String? = null,
    /** Repeat at local clock times in [calendarZone]; empty means a fixed interval or a single run. */
    val calendarTime: String? = null,
    val calendarZone: String? = null,
    val calendarDays: List<Int> = emptyList(),
    /** With a condition: run only when it just became met (default), or every time a check finds it met. */
    val notifyWhen: ConditionNotify = ConditionNotify.BecomesMet,
    /** At least this long between two dispatched actions. */
    val cooldownMs: Long? = null,
    /** The key value the last valid check observed. */
    val lastValue: String? = null,
    /** What the condition is compared against: the value when the action was last dispatched, else the first observed. */
    val baselineValue: String? = null,
    val baselineAtMs: Long? = null,
    /** The scheduled time of the check that last dispatched an action; the cooldown counts from here. */
    val lastFiredAtMs: Long? = null,
    /** Multi-clock plans. A single clock keeps only [calendarTime] so the two fields cannot disagree. */
    val calendarTimes: List<String> = emptyList(),
    /**
     * The app a due task should open, or null for a reminder or a task that names its own app.
     *
     * TOOLS-1124 §3. The editor offers the installed apps by name (see [PlanApps]); what travels with the plan is
     * the package, because a label is the owner's language and the launcher needs an id. Null means "no app", not
     * "an app whose id we failed to resolve" — a plan built from a sentence that named none stays null, and the
     * screen the task opens is decided at run time as it always was.
     */
    val targetPkg: String? = null,
    val source: TriggerSource = TriggerSource.Model,
) {
    init {
        require(id.isNotBlank() && threadId.isNotBlank() && goal.isNotBlank())
        require(nextAtMs >= 0 && (intervalMs == null || intervalMs > 0))
        // A package id reaches `am start`: a launch-activity suffix, a space or a newline is a typo that would fail
        // hours later, at the due time, with nothing pointing back at the edit that wrote it.
        require(targetPkg == null || PACKAGE_ID.matches(targetPkg)) { "targetPkg is not a package id: $targetPkg" }
        require(calendarTime == null || (intervalMs == null && calendarZone != null && calendarDays.all { it in 1..7 }))
        require(cooldownMs == null || cooldownMs > 0)
        require(
            calendarTimes.isEmpty() || (calendarTime == calendarTimes.first() &&
                calendarTimes == normalizedCalendarTimes(calendarTimes)),
        )
    }

    fun calendarClocks(): List<String> = calendarTimes.ifEmpty { listOfNotNull(calendarTime) }
}

/**
 * A package id as the platform accepts it, and as [TriggerDefinition] validates it.
 *
 * Deliberately the plain form only: at least two dot-separated segments, letters/digits/underscore in each, starting
 * with a letter. A launch-activity suffix (`pkg/.Main`) is *not* a package id, and letting one in would make a
 * stored plan fail at `am start` instead of here.
 */
internal val PACKAGE_ID = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

enum class TriggerWindowState { Claimed, Dispatched, ActionDispatched, Delivered, Skipped, Failed, Unknown }

/** One due slot of one plan: the ledger entry that makes a re-delivered alarm harmless. */
data class TriggerWindow(
    val triggerId: String,
    val dueAtMs: Long,
    val claimedAtMs: Long,
    val missedIntervals: Long = 0,
    val state: TriggerWindowState = TriggerWindowState.Claimed,
    val reason: String? = null,
) {
    val key get() = "$triggerId:$dueAtMs"
}

/**
 * How many times this plan failed in a row before [currentKey]: counted backwards from the immediately
 * preceding slot, stopping at a delivered or an unknown outcome. Skips (condition not met) neither count nor
 * break the streak. An unknown [currentKey] answers 0.
 */
fun failureStreakBefore(windows: List<TriggerWindow>, currentKey: String): Int {
    val current = windows.firstOrNull { it.key == currentKey } ?: return 0
    var streak = 0
    for (w in windows.filter { it.triggerId == current.triggerId && it.dueAtMs < current.dueAtMs }.sortedByDescending { it.dueAtMs }) {
        when (w.state) {
            TriggerWindowState.Failed -> streak++
            TriggerWindowState.Delivered, TriggerWindowState.Unknown -> return streak
            else -> Unit
        }
    }
    return streak
}

/**
 * Where plans and their ledger live. [claimDue] must persist the next time and the pending window together:
 * only a claim that returned may be dispatched, so an alarm delivered twice cannot run a slot twice.
 */
interface TriggerStore {
    fun upsert(trigger: TriggerDefinition)
    fun get(id: String): TriggerDefinition?
    fun all(): List<TriggerDefinition>
    fun windows(): List<TriggerWindow>
    fun claimDue(nowMs: Long, eligible: (TriggerDefinition) -> Boolean = { true }): List<TriggerWindow>

    /** Run once now without moving the plan's own next time. */
    fun claimNow(id: String, nowMs: Long): TriggerWindow?
    fun mark(key: String, state: TriggerWindowState, reason: String? = null): Boolean

    /** A one-shot is retired only after its result was confirmed delivered. */
    fun retireDeliveredOneShots()
    fun remove(id: String)
}

data class TriggerSnapshot(val triggers: List<TriggerDefinition>, val windows: List<TriggerWindow>) {
    fun recentWindows(triggerId: String, limit: Int): List<TriggerWindow> = windows.asSequence()
        .filter { it.triggerId == triggerId }
        .sortedWith(compareByDescending<TriggerWindow> { it.claimedAtMs }.thenByDescending { it.dueAtMs })
        .take(limit)
        .toList()
}

/** Pure in-memory implementation; the file-backed one performs the same transitions. */
class MemoryTriggerStore(initial: TriggerSnapshot = TriggerSnapshot(emptyList(), emptyList())) : TriggerStore {
    private val triggers = linkedMapOf<String, TriggerDefinition>()
    private val ledger = linkedMapOf<String, TriggerWindow>()

    init {
        initial.triggers.forEach { triggers[it.id] = it }
        initial.windows.forEach { ledger[it.key] = it }
    }

    @Synchronized fun snapshot() = TriggerSnapshot(triggers.values.toList(), ledger.values.toList())

    @Synchronized override fun upsert(trigger: TriggerDefinition) { triggers[trigger.id] = trigger }

    /** Saves an edit and ends the old condition check's right to dispatch; an action already started finishes. */
    @Synchronized fun edit(trigger: TriggerDefinition): Boolean {
        val previous = triggers[trigger.id] ?: return false
        if (previous.conditionGoal != null) {
            ledger.values.filter {
                it.triggerId == trigger.id &&
                    (it.state == TriggerWindowState.Claimed || it.state == TriggerWindowState.Dispatched)
            }
                .forEach { mark(it.key, TriggerWindowState.Skipped, CONDITION_PLAN_EDITED) }
        }
        triggers[trigger.id] = trigger.withConditionHistoryFrom(previous)
        return true
    }

    @Synchronized override fun remove(id: String) {
        triggers.remove(id)
        ledger.entries.removeAll { it.value.triggerId == id }
    }
    @Synchronized override fun get(id: String) = triggers[id]
    @Synchronized override fun all() = triggers.values.toList()
    @Synchronized override fun windows() = ledger.values.toList()

    @Synchronized override fun claimDue(nowMs: Long, eligible: (TriggerDefinition) -> Boolean): List<TriggerWindow> {
        val active = ledger.values.filter {
            it.state == TriggerWindowState.Claimed ||
                it.state == TriggerWindowState.Dispatched || it.state == TriggerWindowState.ActionDispatched
        }
            .map { it.triggerId }.toSet()
        val due = triggers.values.filterTo(ArrayList()) {
            it.enabled && it.id !in active && it.nextAtMs <= nowMs &&
                ledger["${it.id}:${it.nextAtMs}"] == null && eligible(it)
        } // same condition as TriggerDefinition.slotTaken
        // An alarm may wake several overdue plans together. Deliver by due time; ties keep creation order.
        due.sortBy { it.nextAtMs }
        return due.map { t ->
            val interval = t.intervalMs
            val missed = if (interval == null) 0 else (nowMs - t.nextAtMs) / interval
            val window = TriggerWindow(t.id, t.nextAtMs, nowMs, missed)
            ledger[window.key] = window
            triggers[t.id] = when {
                t.calendarTime != null -> t.copy(
                    nextAtMs = nextCalendarAt(
                        t.calendarClocks(), t.calendarZone!!,
                        t.calendarDays, nowMs,
                    ),
                )
                interval != null -> t.copy(nextAtMs = t.nextAtMs + (missed + 1) * interval)
                else -> t.copy(enabled = false)
            }
            window
        }
    }

    @Synchronized override fun claimNow(id: String, nowMs: Long): TriggerWindow? {
        if (triggers[id] == null || ledger.values.any {
                it.triggerId == id && it.state in setOf(
                    TriggerWindowState.Claimed, TriggerWindowState.Dispatched, TriggerWindowState.ActionDispatched,
                )
            }
        ) return null
        val at = generateSequence(nowMs) { it + 1 }.first { "$id:$it" !in ledger }
        return TriggerWindow(id, at, nowMs).also { ledger[it.key] = it }
    }

    @Synchronized override fun mark(key: String, state: TriggerWindowState, reason: String?): Boolean {
        val old = ledger[key] ?: return false
        if (old.state == TriggerWindowState.Delivered || old.state == TriggerWindowState.Skipped || old.state == TriggerWindowState.Failed) return false
        ledger[key] = old.copy(state = state, reason = reason)
        if (state == TriggerWindowState.Delivered || state == TriggerWindowState.Skipped ||
            state == TriggerWindowState.Failed || state == TriggerWindowState.Unknown
        ) {
            pruneCompleted(old.triggerId)
        }
        return true
    }

    private fun pruneCompleted(id: String) {
        ledger.values.filter {
            it.triggerId == id && it.state in setOf(
                TriggerWindowState.Delivered, TriggerWindowState.Skipped, TriggerWindowState.Failed,
                TriggerWindowState.Unknown,
            )
        }
            .sortedByDescending { it.dueAtMs }.drop(100).forEach { ledger.remove(it.key) }
    }

    @Synchronized override fun retireDeliveredOneShots() {
        val retired = triggers.values.filter {
            it.intervalMs == null && it.calendarTime == null && ledger.values.any { w ->
                w.triggerId == it.id && w.dueAtMs == it.nextAtMs && w.state == TriggerWindowState.Delivered
            }
        }
            .map { it.id }
        retired.forEach { id -> triggers.remove(id); ledger.entries.removeAll { it.value.triggerId == id } }
    }
}

/**
 * This plan's current slot is already in the ledger (claimed, ran, or running): [TriggerStore.claimDue] will
 * not claim it again, and the two conditions must agree. A one-shot does not advance its next time when claimed,
 * which is exactly this case; a repeating plan moves on when claimed.
 */
fun TriggerDefinition.slotTaken(windows: List<TriggerWindow>): Boolean =
    windows.any { it.triggerId == id && it.dueAtMs == nextAtMs }

/**
 * Whether the plan page may flip the switch: an enabled plan can always be paused; a disabled one only if its
 * own slot has not run, matching [TriggerEngine.setEnabled]. A one-shot whose slot ran cannot be re-enabled
 * (change its time or run it now); a manual run is recorded against another slot, so it does not block.
 */
fun TriggerDefinition.canToggle(windows: List<TriggerWindow>): Boolean = enabled || !slotTaken(windows)

/** Advances on the local calendar so the clock time survives a daylight-saving change. */
fun nextCalendarAt(time: String, zone: String, days: List<Int>, afterMs: Long): Long =
    nextCalendarAt(listOf(time), zone, days, afterMs)

/** Several clocks on the same day: the earliest next one; two clocks landing on one instant dispatch once. */
fun nextCalendarAt(times: List<String>, zone: String, days: List<Int>, afterMs: Long): Long {
    require(times.isNotEmpty())
    val localTimes = times.map(LocalTime::parse)
    val zoneId = ZoneId.of(zone)
    var date = Instant.ofEpochMilli(afterMs).atZone(zoneId).toLocalDate()
    repeat(9) {
        if (days.isEmpty() || date.dayOfWeek.value in days) {
            val candidate = localTimes.map { date.atTime(it).atZone(zoneId).toInstant().toEpochMilli() }
                .filter { it > afterMs }.minOrNull()
            if (candidate != null) return candidate
        }
        date = date.plusDays(1)
    }
    error("calendar schedule has no matching day")
}

private val CALENDAR_CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

/** Minute-of-day normalisation shared by the editor and the model: de-duplicated, zero-padded, sorted. */
fun normalizedCalendarTimes(times: List<String>): List<String> {
    require(times.isNotEmpty())
    return times.map { raw ->
        val time = LocalTime.parse(raw.trim())
        require(time.second == 0 && time.nano == 0)
        CALENDAR_CLOCK.format(time)
    }.distinct().sorted()
}

/** Moving the next time rewrites a calendar plan's clock too; saving and previewing share this conversion. */
fun TriggerDefinition.rescheduledTo(nextAtMs: Long): TriggerDefinition {
    val local = calendarZone?.let { zone ->
        CALENDAR_CLOCK.format(Instant.ofEpochMilli(nextAtMs).atZone(ZoneId.of(zone)))
    }
    val times = if (calendarTime == null) {
        emptyList()
    } else {
        normalizedCalendarTimes(listOfNotNull(local) + calendarTimes.drop(1))
    }
    return copy(nextAtMs = nextAtMs, enabled = true, calendarTime = times.firstOrNull(), calendarTimes = times)
}

/** Editor preview: the first run not before [afterMs] counts, then the plan's own zone and repeat rule. */
fun upcoming(def: TriggerDefinition, afterMs: Long, count: Int): List<Long> {
    if (count <= 0) return emptyList()
    val out = ArrayList<Long>(count)
    when {
        def.calendarTime != null -> {
            var at = if (def.nextAtMs >= afterMs) def.nextAtMs
            else nextCalendarAt(def.calendarClocks(), def.calendarZone!!, def.calendarDays, afterMs)
            repeat(count) {
                out += at
                at = nextCalendarAt(def.calendarClocks(), def.calendarZone!!, def.calendarDays, at)
            }
        }
        def.intervalMs != null && def.intervalMs > 0 -> {
            var t = def.nextAtMs
            if (t < afterMs) t += ((afterMs - t - 1) / def.intervalMs + 1) * def.intervalMs
            repeat(count) {
                out += t
                t += def.intervalMs
            }
        }
        else -> out += def.nextAtMs
    }
    return out
}

/**
 * The scheduling half is the host's; the core claims a slot and records it before dispatching, so a restart
 * cannot dispatch a claimed slot twice.
 */
class TriggerEngine(
    private val store: TriggerStore,
    private val scheduleAlarm: (Long?) -> Unit,
    private val isIdle: () -> Boolean = { true },
    private val idleRetryMs: Long = 60_000L,
    private val dispatch: (TriggerDefinition, TriggerWindow) -> Unit,
) {
    fun rearm(nowMs: Long) {
        store.windows().filter { it.state == TriggerWindowState.Claimed }
            .forEach { store.mark(it.key, TriggerWindowState.Unknown, "process restarted before dispatch confirmation") }
        val idle = isIdle()
        val windows = store.windows()
        val active = windows.filter {
            it.state == TriggerWindowState.Claimed ||
                it.state == TriggerWindowState.Dispatched || it.state == TriggerWindowState.ActionDispatched
        }
            .map { it.triggerId }.toSet()
        // A plan whose slot is already in the ledger is never claimed again, so it gets no alarm: arming at its
        // overdue due time would fire immediately, claim nothing, and spin like that forever.
        scheduleAlarm(
            store.all().filter { it.enabled && (it.id in active || !it.slotTaken(windows)) }.minOfOrNull {
                if (it.id in active) nowMs + idleRetryMs
                else maxOf(if (it.idleOnly && !idle) nowMs + idleRetryMs else nowMs, it.nextAtMs)
            },
        )
    }

    /**
     * Pause or resume [id]. Returns false when the plan is missing, or when a one-shot's slot already ran: resuming
     * would not run it again, so the page offers no switch there (see [canToggle]) and the caller says to
     * reschedule or run it now instead.
     */
    fun setEnabled(id: String, enabled: Boolean, nowMs: Long): Boolean {
        val trigger = store.get(id) ?: return false
        if (enabled && trigger.slotTaken(store.windows())) return false
        store.upsert(trigger.copy(enabled = enabled))
        rearm(nowMs)
        return true
    }

    /** After a time-zone change, plans that follow the device's old zone move to the new one; pinned zones do not. */
    fun rezone(nowMs: Long, fromZone: String, toZone: ZoneId) {
        if (fromZone == toZone.id) return
        store.all().filter { it.enabled && it.calendarTime != null && it.calendarZone == fromZone }
            .forEach { t ->
                store.upsert(
                    t.copy(
                        calendarZone = toZone.id,
                        nextAtMs = nextCalendarAt(t.calendarClocks(), toZone.id, t.calendarDays, nowMs),
                    ),
                )
            }
        rearm(nowMs)
    }

    fun fire(nowMs: Long) {
        val idle = isIdle()
        store.claimDue(nowMs) { !it.idleOnly || idle }.forEach { window ->
            val trigger = store.get(window.triggerId) ?: return@forEach
            try {
                dispatch(trigger, window)
                store.mark(window.key, TriggerWindowState.Dispatched)
            } catch (e: Exception) {
                store.mark(window.key, TriggerWindowState.Unknown, e::class.simpleName)
            }
        }
        rearm(nowMs)
    }
}
