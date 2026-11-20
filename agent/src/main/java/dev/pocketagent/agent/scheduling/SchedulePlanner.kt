/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the shape of a scheduling request.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/general/ScheduleTask.kt (the argument names and the
 *             `floor` rule that keeps a stated start from firing early)
 *             core/src/main/resources/prompts/tools/schedule_task.md (the rules this prompt block restates)
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * This file is the *glue* between this app's one-shot planner and the plan editor that was already ported
 * (m0c-core/.../trigger/PlanEditor.kt, from Mika 6408516 — see NOTICE). Mika's version of this step is a tool the
 * conversation agent calls (`schedule_task`, general/ScheduleTask.kt); this app's planner answers one JSON object
 * and returns, so the request has to travel in that object and be turned into a plan here, through the same
 * `editedTrigger` the plans page uses. That is what keeps the page and the model from disagreeing about what a
 * valid plan is.
 *
 * The argument vocabulary and the `floor` rule are Mika's; the validation, the prompts and the sentences are
 * this app's, and every difference is stated where it happens.
 */

package dev.pocketagent.agent.scheduling

import dev.pocketagent.trigger.ConditionNotify
import dev.pocketagent.trigger.PlanDraft
import dev.pocketagent.trigger.PlanRepeat
import dev.pocketagent.trigger.PlanValidation
import dev.pocketagent.trigger.PlanValidationException
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerSource
import dev.pocketagent.trigger.editedTrigger
import dev.pocketagent.trigger.upcoming
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * What the model said about *when*.
 *
 * Deliberately the same vocabulary as Mika's `schedule_task` arguments (`at`, `repeatAt`, `repeatTimes`,
 * `weekdays`, `intervalMinutes`, `condition`, `reminder`), so a prompt written from their tool description maps
 * onto the editor without a translation table in the middle.
 */
data class ScheduleTiming(
    /** ISO 8601 with an offset, for a one-shot or the first run of an interval. */
    val at: String? = null,
    /** One local clock, `HH:mm`. */
    val repeatAt: String? = null,
    /** Several local clocks, `HH:mm`. */
    val repeatTimes: List<String> = emptyList(),
    /** IANA zone for the clocks; null means this device's zone. */
    val zone: String? = null,
    /** `MON`…`SUN`; empty means every day. */
    val weekdays: List<String> = emptyList(),
    /** Repeat every N minutes from [at]. */
    val intervalMinutes: Long? = null,
)

/**
 * A model-recognised request to schedule something, before it becomes a [TriggerDefinition].
 *
 * [goal] is what runs at the due time; [reminder] makes it a fixed reminder that is delivered without a model
 * call, which is what the owner means by 提醒我 (remind me) as opposed to 帮我看看 (go and look).
 */
data class ScheduleRequest(
    val goal: String,
    val timing: ScheduleTiming,
    val condition: String? = null,
    val notifyWhen: ConditionNotify = ConditionNotify.BecomesMet,
    val cooldownMinutes: Long? = null,
    val whenIdle: Boolean = false,
    /** Set for a fixed reminder: the exact text to show. Its presence is what makes [goal] a description. */
    val reminder: String? = null,
)

/** Why a request could not be turned into a plan, in terms the chat can say out loud. */
sealed interface ScheduleProblem {
    /** The sentence names no time at all (提醒我买牛奶). We ask once rather than guessing 09:00. */
    data object NoTime : ScheduleProblem

    /** A clock or a date the owner wrote is unreadable. */
    data class Unreadable(val what: String) : ScheduleProblem

    /** The time has already passed. */
    data object InThePast : ScheduleProblem

    /** A combination the editor refuses; [reason] is the editor's own validation. */
    data class Invalid(val reason: PlanValidation) : ScheduleProblem
}

/** The plan a request makes, plus the times the chat confirms back to the owner. */
data class ScheduledPlan(
    val trigger: TriggerDefinition,
    /** The first three run times, for "next at 08:00 tomorrow, then 08:00 Wed". May be shorter than three. */
    val upcoming: List<Long>,
) {
    /** A one-shot with nothing else to it: "once" is a different sentence from "every day". */
    val oneShot: Boolean get() = trigger.calendarTime == null && trigger.intervalMs == null
}

/**
 * Turns [request] into the plan the editor would save.
 *
 * Everything uncommon is delegated to [editedTrigger]: the reminder-versus-task rule, the clock normalisation, the
 * weeks/days arithmetic, the "time must be in the future" check, and the cooldown. This function's own job is only
 * to decide *which* repeat shape the request describes, because the model's sentence is the only place that knows.
 */
object SchedulePlanner {

    /** A plan id. Mika uses a UUID too; the ledger and the store key on it, so it must be unique across restarts. */
    fun newId(): String = UUID.randomUUID().toString()

    /**
     * The plan for [request] as of [nowMs].
     *
     * Returns [ScheduleProblem.NoTime] when the request names no time at all: guessing "09:00 tomorrow" for
     * 提醒我买东西 is exactly the kind of cheerful invention that makes a scheduler untrustworthy. The caller
     * asks once instead.
     */
    fun plan(
        request: ScheduleRequest,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        threadId: String = "main",
        id: String = newId(),
    ): Result<ScheduledPlan> {
        val draft = try {
            draftFor(request, nowMs, zone)
        } catch (problem: ScheduleAbort) {
            return Result.failure(problem)
        } catch (invalid: PlanValidationException) {
            return Result.failure(ScheduleAbort(ScheduleProblem.Invalid(invalid.reason)))
        }
        // A calendar plan with an explicit `at` starts no earlier than that instant; the editor computes the next
        // matching clock from the "now" it is given, so the floor is expressed there rather than duplicated here.
        // This is Mika's `floor` (ScheduleTask.editedPlan) done with the one conversion the page also uses.
        val floor = calendarFloor(request, nowMs)
        val trigger = try {
            editedTrigger(draft, original = null, newId = id, newThreadId = threadId, nowMs = floor, source = TriggerSource.Model)
        } catch (invalid: PlanValidationException) {
            // TimeNotFuture is its own sentence; every other refusal is the editor's, verbatim.
            val problem = if (invalid.reason == PlanValidation.TimeNotFuture) ScheduleProblem.InThePast
            else ScheduleProblem.Invalid(invalid.reason)
            return Result.failure(ScheduleAbort(problem))
        }
        return Result.success(ScheduledPlan(trigger, upcoming(trigger, nowMs + 1, UPCOMING)))
    }

    /**
     * The editor draft for [request]. Throws [ScheduleAbort] for a request that cannot be a draft at all.
     *
     * The shape rules, and why they are these:
     *  - clocks present → Daily, or Weekly when [ScheduleTiming.weekdays] names days. A clock with `at` keeps `at`
     *    as the floor where the editor allows it, so "from tomorrow, every day at 8" does not fire in ten minutes;
     *  - no clocks but an interval → Interval from `at`;
     *  - `at` alone → Once.
     */
    private fun draftFor(request: ScheduleRequest, nowMs: Long, zone: ZoneId): PlanDraft {
        val timing = request.timing
        val clocks = (listOfNotNull(timing.repeatAt) + timing.repeatTimes)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(::normalizeClock)
        val weekdays = timing.weekdays.mapNotNull { dayOfWeek(it) }.toSet()
        if (timing.weekdays.isNotEmpty() && weekdays.size != timing.weekdays.size) {
            throw ScheduleAbort(ScheduleProblem.Unreadable(timing.weekdays.joinToString(",")))
        }
        val zoneId = timing.zone?.takeIf { it.isNotBlank() } ?: zone.id

        val repeat = when {
            clocks.isNotEmpty() -> if (weekdays.isEmpty()) PlanRepeat.Daily else PlanRepeat.Weekly
            timing.intervalMinutes != null && timing.intervalMinutes > 0 -> PlanRepeat.Interval
            timing.at != null -> PlanRepeat.Once
            else -> throw ScheduleAbort(ScheduleProblem.NoTime)
        }

        // The first run: the model's `at` when it gave one, otherwise an hour from now in the plan's zone (the
        // editor's own `newPlanDraft` default, so a plan made from chat and one made on the page start alike).
        // A time the editor cannot read is reported, never silently replaced: guessing is how a scheduler loses
        // the owner's trust on its first run.
        val firstAt = timing.at ?: dev.pocketagent.trigger.formatPlanEditorTime(
            Instant.ofEpochMilli(nowMs).atZone(ZoneId.of(zoneId)).plusHours(1).toLocalDateTime(),
        )
        if (timing.at != null) {
            val readable = runCatching { Instant.parse(timing.at) }.isSuccess ||
                runCatching { dev.pocketagent.trigger.parsePlanEditorTime(timing.at, zoneId) }.getOrNull() != null
            if (!readable) throw ScheduleAbort(ScheduleProblem.Unreadable(timing.at))
        }

        // A reminder's `content` IS the text the owner reads: `editedTrigger` stores the content as `goal` and,
        // with `reminder = true`, the same text as `reminderText`. Mika's tool keeps a short goal *and* a separate
        // reminder, but this app's editor has one field for both — so the reminder text wins, and the goal only
        // describes the plan (it is what the owner sees in the list either way).
        return PlanDraft(
            content = (request.reminder ?: request.goal).trim(),
            reminder = request.reminder != null,
            condition = request.condition?.trim().orEmpty(),
            repeat = repeat,
            firstAt = firstAt,
            intervalMinutes = (timing.intervalMinutes ?: 60).toString(),
            clock = clocks.joinToString(", "),
            zone = zoneId,
            weekdays = weekdays,
            whenIdle = request.whenIdle,
            enabled = true,
            notifyWhen = request.notifyWhen,
            cooldownMinutes = request.cooldownMinutes?.toString().orEmpty(),
        )
    }

    /**
     * The instant the editor computes a calendar plan's next run from.
     *
     * For clocks with an explicit `at`, one millisecond before it: the editor's "next matching clock strictly after
     * now" then lands on the owner's stated start rather than today. For everything else, now.
     */
    private fun calendarFloor(request: ScheduleRequest, nowMs: Long): Long {
        val at = request.timing.at ?: return nowMs
        val timing = request.timing
        if (timing.repeatAt == null && timing.repeatTimes.isEmpty()) return nowMs
        val zone = timing.zone?.takeIf { it.isNotBlank() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: ZoneId.systemDefault()
        val atMs = runCatching { Instant.parse(at).toEpochMilli() }.getOrElse {
            runCatching { dev.pocketagent.trigger.parsePlanEditorTime(at, zone.id) }
                .getOrNull()?.atZone(zone)?.toInstant()?.toEpochMilli() ?: return nowMs
        }
        return maxOf(nowMs, atMs - 1)
    }

    /**
     * `8:00` → `08:00`.
     *
     * The editor parses strict ISO (`LocalTime.parse`), and a model writing 每天早上8点 in its JSON naturally
     * writes `"8:00"`. Zero-padding is not a guess — it is the same clock time written the way the parser requires —
     * whereas rejecting it would send the owner a "could not read that clock" for a request they made plainly.
     * Anything else (a range, a phrase, a 25th hour) is left as written, so the editor's refusal still names it.
     */
    private fun normalizeClock(raw: String): String {
        val match = Regex("""(\d{1,2})[:：](\d{2})""").matchEntire(raw.trim()) ?: return raw
        val hour = match.groupValues[1].toIntOrNull() ?: return raw
        val minute = match.groupValues[2]
        return if (hour in 0..23) String.format(java.util.Locale.ROOT, "%02d:%s", hour, minute) else raw
    }

    /** `MON`…`SUN`, in any case; also accepts the full English name. Null for anything else. */
    private fun dayOfWeek(text: String): Int? = when (text.trim().uppercase()) {
        "MON", "MONDAY" -> 1
        "TUE", "TUESDAY" -> 2
        "WED", "WEDNESDAY" -> 3
        "THU", "THURSDAY" -> 4
        "FRI", "FRIDAY" -> 5
        "SAT", "SATURDAY" -> 6
        "SUN", "SUNDAY" -> 7
        else -> null
    }

    /** How many run times the confirmation names. Three is what Mika previews and what a person can picture. */
    const val UPCOMING = 3
}

/** Internal carrier so a `Result` can carry a [ScheduleProblem] without the caller unwrapping a second time. */
class ScheduleAbort(val problem: ScheduleProblem) : Exception(problem.toString())
