package dev.pocketagent.trigger

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the plan editor shared by the page and the model tool.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/trigger/PlanEditor.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Unchanged except for the package: the validation reasons, the draft that both the preview and the save go
 * through, and the rule that an edit keeps the plan's identity and its ledger.
 */

/** The repeat rules the manual editor and the model edit share. */
enum class PlanRepeat { Once, Interval, Daily, Weekly }

enum class PlanValidation {
    MissingContent,
    ContentTooLong,
    ConditionTooLong,
    ReminderWithCondition,
    InvalidFirstTime,
    TimeNotFuture,
    InvalidInterval,
    InvalidClock,
    InvalidZone,
    InvalidWeekdays,
    InvalidCooldown,
}

class PlanValidationException(val reason: PlanValidation) : IllegalArgumentException(reason.name)

/** The page's raw input. The preview and the final save must both go through the one conversion below. */
data class PlanDraft(
    val content: String,
    val reminder: Boolean = false,
    val condition: String = "",
    val repeat: PlanRepeat = PlanRepeat.Once,
    val firstAt: String,
    val intervalMinutes: String = "60",
    val clock: String = "09:00",
    val zone: String,
    val weekdays: Set<Int> = emptySet(),
    val whenIdle: Boolean = false,
    val enabled: Boolean = true,
    val notifyWhen: ConditionNotify = ConditionNotify.BecomesMet,
    val cooldownMinutes: String = "",
    /**
     * The app the plan is about, or null for "no app".
     *
     * TOOLS-1124 §3. Empty and null both mean no app: the page's "none" choice is an empty string, and storing that
     * as a package would make a reminder look like a task whose app failed to resolve. See [TriggerDefinition.targetPkg]
     * for why the field exists and [PlanApps] for the list the picker offers.
     */
    val targetPkg: String? = null,
)

private val EDIT_TIME: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter
    .ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(java.time.format.ResolverStyle.STRICT)

fun formatPlanEditorTime(atMs: Long, zone: String): String =
    EDIT_TIME.format(java.time.Instant.ofEpochMilli(atMs).atZone(java.time.ZoneId.of(zone)))

fun formatPlanEditorTime(at: java.time.LocalDateTime): String = EDIT_TIME.format(at)

/** The editor's "first run" as a local date-time; an ISO time the model wrote is accepted too. Null if unreadable. */
fun parsePlanEditorTime(text: String, zone: String): java.time.LocalDateTime? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val zoneId = runCatching { java.time.ZoneId.of(zone.trim()) }.getOrNull() ?: return null
    runCatching { java.time.Instant.parse(trimmed) }.getOrNull()?.let { return it.atZone(zoneId).toLocalDateTime() }
    return runCatching { java.time.LocalDateTime.parse(trimmed, EDIT_TIME) }.getOrNull()
}

private val PLAN_CLOCK: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)

/** The editor's clock entries; one bad entry answers null and the page lets the owner fix the text. */
fun planClockEntries(text: String): List<java.time.LocalTime>? = runCatching {
    normalizedCalendarTimes(text.split(',', '，', '、', ';', '；', '،', '\n')).map(java.time.LocalTime::parse)
}.getOrNull()

fun formatPlanClock(time: java.time.LocalTime): String = PLAN_CLOCK.format(time)

/** A time picker writing back into the editor: zero-padded, de-duplicated, sorted, as the save rule requires. */
fun normalizedClockText(times: List<java.time.LocalTime>): String =
    times.map(::formatPlanClock).distinct().sorted().joinToString(", ")

fun newPlanDraft(nowMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): PlanDraft {
    val first = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).plusHours(1).withSecond(0).withNano(0)
    return PlanDraft(
        content = "",
        firstAt = EDIT_TIME.format(first),
        zone = zone.id,
        weekdays = setOf(first.dayOfWeek.value),
    )
}

fun TriggerDefinition.toPlanDraft(): PlanDraft {
    val zone = calendarZone ?: java.time.ZoneId.systemDefault().id
    return PlanDraft(
        content = reminderText ?: goal,
        reminder = reminderText != null,
        condition = conditionGoal.orEmpty(),
        repeat = when {
            calendarTime != null && calendarDays.isEmpty() -> PlanRepeat.Daily
            calendarTime != null -> PlanRepeat.Weekly
            intervalMs != null -> PlanRepeat.Interval
            else -> PlanRepeat.Once
        },
        firstAt = formatPlanEditorTime(nextAtMs, zone),
        intervalMinutes = intervalMs?.let { (it / 60_000).toString() } ?: "60",
        clock = calendarClocks().takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "09:00",
        zone = zone,
        weekdays = calendarDays.toSet(),
        whenIdle = idleOnly,
        enabled = enabled,
        notifyWhen = notifyWhen,
        cooldownMinutes = cooldownMs?.let { (it / 60_000).toString() }.orEmpty(),
        targetPkg = targetPkg,
    )
}

fun TriggerDefinition.toCopyPlanDraft(nowMs: Long): PlanDraft {
    val draft = toPlanDraft()
    val firstAt = when {
        draft.repeat == PlanRepeat.Daily || draft.repeat == PlanRepeat.Weekly -> draft.firstAt
        nextAtMs > nowMs -> copyFirstAt(nextAtMs, draft.zone)
        intervalMs != null -> copyFirstAt(upcoming(this, nowMs + 1, 1).single(), draft.zone)
        else -> newPlanDraft(nowMs, java.time.ZoneId.of(draft.zone)).firstAt
    }
    return draft.copy(firstAt = firstAt, enabled = false)
}

/**
 * Copying shows "first run" in the page's local format; a plan with seconds rounds up to the next minute, so
 * dropping the seconds cannot land the time before now and be refused as "not in the future" on save.
 */
private fun copyFirstAt(atMs: Long, zone: String): String {
    val time = java.time.Instant.ofEpochMilli(atMs).atZone(java.time.ZoneId.of(zone))
    val rounded = if (time.second == 0 && time.nano == 0) {
        atMs
    } else {
        time.withSecond(0).withNano(0).plusMinutes(1).toInstant().toEpochMilli()
    }
    return formatPlanEditorTime(rounded, zone)
}

/**
 * The form as a storable plan. An edit replaces only the fields the form owns and keeps the id, the thread and
 * the ledger; a changed condition rule drops the old observation, which cannot be a baseline for a new rule.
 */
fun editedTrigger(
    draft: PlanDraft,
    original: TriggerDefinition?,
    newId: String,
    newThreadId: String,
    nowMs: Long,
    source: TriggerSource = TriggerSource.User,
): TriggerDefinition {
    val content = draft.content.trim()
    if (content.isEmpty()) invalid(PlanValidation.MissingContent)
    if (content.length > if (draft.reminder) 2_000 else 4_000) invalid(PlanValidation.ContentTooLong)
    val condition = draft.condition.trim().ifEmpty { null }
    if ((condition?.length ?: 0) > 2_000) invalid(PlanValidation.ConditionTooLong)
    if (draft.reminder && condition != null) invalid(PlanValidation.ReminderWithCondition)
    val zone = try {
        java.time.ZoneId.of(draft.zone.trim())
    } catch (e: Exception) {
        invalid(PlanValidation.InvalidZone)
    }
    val nextAt: Long
    var intervalMs: Long? = null
    var calendarTime: String? = null
    var calendarTimes: List<String> = emptyList()
    var calendarZone: String? = null
    var calendarDays: List<Int> = emptyList()
    when (draft.repeat) {
        PlanRepeat.Once, PlanRepeat.Interval -> {
            val firstAt = draft.firstAt.trim()
            // The form shows minutes only: the original's seconds and millis survive when the local time and the
            // zone were not touched.
            val originalTime = original?.takeIf {
                it.calendarTime == null && zone.id == (it.calendarZone ?: java.time.ZoneId.systemDefault().id) &&
                    firstAt == formatPlanEditorTime(it.nextAtMs, zone.id)
            }?.nextAtMs
            nextAt = originalTime ?: try {
                // The model keeps ISO times so seconds and offset survive; the page keeps the local format.
                runCatching { java.time.Instant.parse(firstAt).toEpochMilli() }.getOrElse {
                    java.time.LocalDateTime.parse(firstAt, EDIT_TIME).atZone(zone).toInstant().toEpochMilli()
                }
            } catch (e: Exception) {
                invalid(PlanValidation.InvalidFirstTime)
            }
            if (draft.repeat == PlanRepeat.Interval) {
                val minutes = draft.intervalMinutes.trim().toLongOrNull()
                if (minutes == null || minutes !in 1..525_600) invalid(PlanValidation.InvalidInterval)
                intervalMs = minutes * 60_000
            }
            val unchangedTime = original != null && original.calendarTime == null &&
                original.nextAtMs == nextAt && original.intervalMs == intervalMs &&
                (!draft.enabled || original.enabled)
            if (nextAt <= nowMs && !unchangedTime) invalid(PlanValidation.TimeNotFuture)
        }
        PlanRepeat.Daily, PlanRepeat.Weekly -> {
            val days = if (draft.repeat == PlanRepeat.Weekly) draft.weekdays.sorted() else emptyList()
            if (draft.repeat == PlanRepeat.Weekly && (days.isEmpty() || days.any { it !in 1..7 })) {
                invalid(PlanValidation.InvalidWeekdays)
            }
            val clocks = try {
                normalizedCalendarTimes(draft.clock.split(',', '，', '、', ';', '；', '،', '\n'))
            } catch (e: Exception) {
                invalid(PlanValidation.InvalidClock)
            }
            nextAt = nextCalendarAt(clocks, zone.id, days, nowMs)
            calendarTime = clocks.first()
            calendarTimes = clocks.takeIf { it.size > 1 }.orEmpty()
            calendarZone = zone.id
            calendarDays = days
        }
    }
    val cooldownMs = if (condition != null && draft.cooldownMinutes.isNotBlank()) {
        val minutes = draft.cooldownMinutes.trim().toLongOrNull()
        if (minutes == null || minutes !in 1..525_600) invalid(PlanValidation.InvalidCooldown)
        minutes * 60_000
    } else {
        null
    }
    val reminderText = content.takeIf { draft.reminder }
    val base = original ?: TriggerDefinition(newId, newThreadId, content, nextAt, source = source)
    val updated = base.copy(
        goal = content,
        nextAtMs = nextAt,
        intervalMs = intervalMs,
        conditionGoal = condition,
        enabled = draft.enabled,
        idleOnly = draft.whenIdle,
        reminderText = reminderText,
        calendarTime = calendarTime,
        calendarZone = calendarZone,
        calendarDays = calendarDays,
        calendarTimes = calendarTimes,
        notifyWhen = draft.notifyWhen,
        cooldownMs = cooldownMs,
        // Two spellings of "no app" become one stored value; a blank string is not a package and must never reach
        // TriggerDefinition's own validation.
        targetPkg = draft.targetPkg?.trim()?.takeIf { it.isNotEmpty() },
    )
    return if (original == null) updated else updated.withConditionHistoryFrom(original)
}

private fun invalid(reason: PlanValidation): Nothing = throw PlanValidationException(reason)
