package dev.pocketagent.appui.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.pocketagent.agent.trigger.ScheduledTasks
import dev.pocketagent.appui.R
import dev.pocketagent.trigger.CONDITION_COOLDOWN
import dev.pocketagent.trigger.CONDITION_NOT_MET
import dev.pocketagent.trigger.CONDITION_PLAN_EDITED
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerSnapshot
import dev.pocketagent.trigger.TriggerWindow
import dev.pocketagent.trigger.TriggerWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Scheduled and conditional tasks (PORT-BACKLOG UI #7).
 *
 * After Mika's PlansScreen (app/.../ui/PlansScreen.kt, Apache-2.0, commit 6408516c): plans split into running and
 * paused, each row says what, when (repeat + next run) and how the last run went, with its own switch; the exact
 * alarm warning sits on top until the grant is given and is re-read when the owner comes back from Settings.
 * Differences: the actions open in place under the row instead of an action sheet, and the row shows the next three
 * runs (Mika's editor preview). A plan is made by hand with the plus, or by saying when in the conversation.
 */
@Composable
fun SchedulesPage(tasks: ScheduledTasks?, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val book = remember { dev.pocketagent.agent.scheduling.PlanBook.from(ctx) }
    var at by remember { mutableStateOf(PlanStep.List) }
    var forward by remember { mutableStateOf(true) }
    fun go(step: PlanStep) { forward = step > at; at = step }
    // One open editor keeps one plan id, so saving again after a failed write cannot make a second plan.
    var session by remember { mutableStateOf(book.open(book.newDraft())) }
    var begun by remember { mutableStateOf(session.draft) }
    var saving by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf(false) }
    // Reading every label is tens of milliseconds: once, off the main thread, when the page opens.
    val apps by androidx.compose.runtime.produceState<List<dev.pocketagent.trigger.PlanApps.App>?>(null) {
        value = withContext(Dispatchers.IO) { book.appChoices().filter { it.pkg != ctx.packageName } }
    }
    fun edit(plan: TriggerDefinition?) {
        session = plan?.let { book.open(it) } ?: book.open(book.newDraft()); begun = session.draft; refusal = null; go(PlanStep.Edit)
    }
    PushContent(at, forward) { step ->
        when (step) {
            PlanStep.List -> ScheduleList(tasks, apps.orEmpty(), onNew = { edit(null) }, onEdit = ::edit, onBack = onBack)
            PlanStep.Edit -> {
                val draft = session.draft
                val original = session.original
                val check = remember(draft, apps, original) {
                    dev.pocketagent.trigger.ScheduleEditor.check(draft, original, session.id, original?.threadId ?: dev.pocketagent.agent.scheduling.PlanBook.DEVICE_THREAD, System.currentTimeMillis(), apps)
                }
                PlanEditorPage(draft, original != null, check, refusal, apps, saving,
                    onDraft = { session = session.withDraft(it); refusal = null }, onPickApp = { go(PlanStep.App) }, onBack = { if (draft == begun) go(PlanStep.List) else leaving = true },
                    onSave = {
                        if (!saving) {
                            saving = true
                            scope.launch {
                                val done = withContext(Dispatchers.IO) { book.save(session) }
                                saving = false
                                when (done) {
                                    is dev.pocketagent.trigger.ScheduleEditor.Check.Ready -> go(PlanStep.List)
                                    is dev.pocketagent.trigger.ScheduleEditor.Check.Refused -> refusal = ctx.getString(planProblem(done.problem))
                                }
                            }
                        }
                    })
            }
            PlanStep.App -> AppPickerPage(apps, session.draft.targetPkg, onPick = { session = session.withDraft(session.draft.copy(targetPkg = it)); go(PlanStep.Edit) }, onBack = { go(PlanStep.Edit) })
        }
    }
    if (leaving) ConfirmCard(stringResource(R.string.plan_leave), stringResource(R.string.plan_leave_body), confirm = stringResource(R.string.plan_leave_yes), cancel = stringResource(R.string.plan_leave_no),
        onConfirm = { leaving = false; go(PlanStep.List) }, onCancel = { leaving = false })
}

/** How deep the schedules page is: its list, one plan, that plan's app. */
private enum class PlanStep { List, Edit, App }

@Composable
private fun ScheduleList(tasks: ScheduledTasks?, apps: List<dev.pocketagent.trigger.PlanApps.App>, onNew: () -> Unit, onEdit: (TriggerDefinition) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val newLabel = stringResource(R.string.plan_new)
    GroupedPage(stringResource(R.string.schedules_title), onBack, action = if (tasks == null) null else ({
        Box(Modifier.size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = onNew).semantics { contentDescription = newLabel }, contentAlignment = Alignment.Center) {
            GlyphIcon(Glyph.Plus, tint.label, size = IconSize.regular, weight = IconStroke.bold)
        }
    })) {
        if (tasks == null) { EmptySchedules(null); return@GroupedPage }
        val snapshot by tasks.plans.collectAsState()
        var exact by remember { mutableStateOf(tasks.exactAlarmsGranted()) }
        LifecycleResumeEffect(Unit) { exact = tasks.exactAlarmsGranted(); onPauseOrDispose {} }
        var open by remember { mutableStateOf<String?>(null) }
        var deleting by remember { mutableStateOf<TriggerDefinition?>(null) }
        var problem by remember { mutableStateOf<String?>(null) }
        val failed = stringResource(R.string.schedules_failed)
        fun act(ok: Boolean) { problem = if (ok) null else failed }

        if (!exact) Section(footer = stringResource(R.string.schedules_exact_footer)) {
            SettingRow(stringResource(R.string.schedules_exact_title), value = stringResource(R.string.schedules_exact_go), last = true,
                leading = { StatusMark(false) },
                onClick = { runCatching { ctx.startActivity(tasks.exactAlarmSettings()) } })
        }
        if (snapshot.triggers.isEmpty()) { EmptySchedules(onNew); return@GroupedPage }
        problem?.let { BasicText(it, Modifier.padding(start = 16.dp, top = 12.dp), style = TextStyle(color = tint.red, fontSize = IosType.footnote)) }
        val (running, paused) = snapshot.triggers.sortedBy { it.nextAtMs }.partition { it.enabled }
        listOf(running to R.string.schedules_running, paused to R.string.schedules_paused).forEach { (plans, header) ->
            if (plans.isNotEmpty()) Section(stringResource(header, plans.size)) {
                plans.forEachIndexed { i, plan ->
                    PlanRow(
                        plan, snapshot, apps, onEdit = { onEdit(plan) }, expanded = open == plan.id, last = i == plans.lastIndex,
                        upcoming = { if (plan.enabled) tasks.upcomingTimes(plan.id, 3) else emptyList() },
                        onTap = { open = if (open == plan.id) null else plan.id },
                        onToggle = { act(tasks.setEnabled(plan.id, !plan.enabled)) },
                        onRunNow = { act(tasks.runNow(plan.id)) },
                        onDelete = { deleting = plan },
                    )
                }
            }
        }
        BasicText(stringResource(R.string.schedules_footer), Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote, lineHeight = 17.sp))
        deleting?.let { plan ->
            ConfirmCard(stringResource(R.string.schedules_delete_title), plan.reminderText ?: plan.goal,
                confirm = stringResource(R.string.schedules_delete), cancel = stringResource(R.string.schedules_keep),
                onConfirm = { act(tasks.remove(plan.id)); if (open == plan.id) open = null; deleting = null },
                onCancel = { deleting = null })
        }
    }
}

/** No plans yet: unified empty state component. */
@Composable
private fun EmptySchedules(onNew: (() -> Unit)?) {
    val t = tint
    dev.pocketagent.appui.ui.kit.MiodoEmptyState(
        title = stringResource(R.string.schedules_empty),
        message = stringResource(R.string.schedules_empty_hint),
        modifier = Modifier.padding(top = 72.dp),
        leading = {
            Box(Modifier.size(56.dp).clip(CircleShape).background(t.tertiaryFill), contentAlignment = Alignment.Center) {
                ClockMark(t.secondaryLabel) // kubai 022 / D1: a neutral mark; the one action below carries the weight
            }
        },
        actionLabel = if (onNew != null) stringResource(R.string.plan_new) else null,
        onAction = onNew,
    )
}

/** A clock face drawn with two hands: the glyph set has no clock, and a drawing this small does not need one. */
@Composable
private fun ClockMark(color: androidx.compose.ui.graphics.Color, iconSize: androidx.compose.ui.unit.Dp = 24.dp) {
    androidx.compose.foundation.Canvas(Modifier.size(iconSize)) {
        val stroke = (iconSize / 12f).toPx().coerceAtLeast(1.5.dp.toPx())
        val r = size.minDimension / 2 - stroke * 0.75f
        val c = center
        drawCircle(color, r, c, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        drawLine(color, c, c.copy(y = c.y - r * .55f), stroke, androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(color, c, c.copy(x = c.x + r * .45f), stroke, androidx.compose.ui.graphics.StrokeCap.Round)
    }
}

/**
 * Resolves a human-readable app label for a scheduled task icon, consulting installed apps and [knownApps].
 * Returns null when [pkg] is blank or only resolves to the raw package id so callers render a neutral icon
 * rather than falling back to the package prefix (e.g. "c" from "com.xxx").
 */
internal fun scheduleAppLabel(pkg: String?, apps: List<dev.pocketagent.trigger.PlanApps.App>): String? {
    if (pkg.isNullOrBlank()) return null
    val installed = apps.firstOrNull { it.pkg == pkg }?.label?.takeIf { it.isNotBlank() && it != pkg }
    if (installed != null) return installed
    return knownApps.firstOrNull { it.pkg == pkg }?.app
}

@Composable
private fun PlanRow(
    plan: TriggerDefinition, snapshot: TriggerSnapshot, apps: List<dev.pocketagent.trigger.PlanApps.App>, onEdit: () -> Unit, expanded: Boolean, last: Boolean,
    upcoming: () -> List<Long>, onTap: () -> Unit, onToggle: () -> Unit, onRunNow: () -> Unit, onDelete: () -> Unit,
) {
    val t = tint
    val ctx = LocalContext.current
    val lastWindow = snapshot.windows.filter { it.triggerId == plan.id }.maxByOrNull { it.dueAtMs }
    val isOneShot = plan.calendarTime == null && plan.intervalMs == null
    val repeat = repeatLabel(ctx, plan)
    val whenLine = when {
        !plan.enabled -> repeat
        isOneShot -> stringResource(R.string.schedules_once_at, at(ctx, plan.nextAtMs))
        else -> stringResource(R.string.schedules_next, repeat, at(ctx, plan.nextAtMs))
    }
    val sub = plan.conditionGoal?.let { stringResource(R.string.schedules_condition, it, whenLine) } ?: whenLine
    val result = lastWindow?.let { stringResource(R.string.schedules_last, at(ctx, it.dueAtMs), windowLabel(ctx, it)) }
    val pkg = plan.targetPkg
    val known = pkg?.let { p -> knownApps.firstOrNull { it.pkg == p } }
    val appLabel = scheduleAppLabel(pkg, apps)
    Column(Modifier.fillMaxWidth()) {
        SettingRow(plan.reminderText ?: plan.goal, sub = listOfNotNull(sub, result).joinToString("\n"), chevron = false, last = last || expanded,
            leading = {
                if (pkg != null && appLabel != null) {
                    AppIcon(pkg, appLabel, known?.brand ?: 0xFF0177FDL, 32.dp)
                } else {
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(Radius.icon))
                            .background(if (plan.enabled) t.blueSoft else t.tertiaryFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        ClockMark(if (plan.enabled) t.blueText else t.secondaryLabel, iconSize = 18.dp)
                    }
                }
            },
            trailing = { SwitchDot(plan.enabled, onClickLabel = stringResource(if (plan.enabled) R.string.schedules_pause else R.string.schedules_resume), onClick = onToggle) },
            onClick = onTap)
        AnimatedVisibility(expanded, enter = fadeIn(Physics.quick()) + expandVertically(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkVertically(Physics.fold())) {
            Column(Modifier.fillMaxWidth().padding(start = Space.l, end = Space.m, bottom = Space.m), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                val next = remember(plan) { upcoming() }
                if (next.isNotEmpty()) Detail(stringResource(R.string.schedules_upcoming), next.joinToString("\n") { at(ctx, it) })
                val history = remember(snapshot, plan.id) { snapshot.recentWindows(plan.id, 5) }
                Detail(stringResource(R.string.schedules_history),
                    if (history.isEmpty()) stringResource(R.string.schedules_never) else history.joinToString("\n") { "${at(ctx, it.dueAtMs)}  ${windowLabel(ctx, it)}" })
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Pill(stringResource(R.string.schedules_run_now), t.blue.copy(alpha = .14f), t.blueText, onRunNow)
                    Pill(stringResource(R.string.plan_edit_short), t.tertiaryFill, t.label, onEdit)
                    Pill(stringResource(R.string.schedules_delete), t.tertiaryFill, t.red, onDelete)
                }
            }
        }
        // The hairline goes under the opened details, not between a row and its own details.
        if (expanded && !last) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

@Composable
private fun Detail(label: String, body: String) {
    val t = tint
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(label, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        BasicText(body, style = TextStyle(color = t.label, fontSize = IosType.subheadline, lineHeight = 20.sp,
            fontFeatureSettings = "tnum"))
    }
}

/** A tinted capsule: the row's own actions are secondary to the page, so neither is a filled button. */
@Composable
private fun Pill(label: String, fill: androidx.compose.ui.graphics.Color, ink: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    BasicText(label, Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(Radius.card)).background(fill)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
}

/** A time of day the way this phone writes it (12 or 24 hours). */
internal fun clock(ctx: Context, t: java.time.LocalTime): String =
    java.time.format.DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(ctx.resources.configuration.locales[0],
        if (android.text.format.DateFormat.is24HourFormat(ctx)) "Hm" else "hm"), ctx.resources.configuration.locales[0]).format(t)

/** "today 08:00", "tomorrow 08:00", otherwise a short date with the time, in the device's own words. */
internal fun at(ctx: Context, ms: Long): String {
    val time = DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_TIME)
    val day = 86_400_000L
    return when {
        DateUtils.isToday(ms) -> ctx.getString(R.string.schedules_today, time)
        DateUtils.isToday(ms - day) -> ctx.getString(R.string.schedules_tomorrow, time)
        else -> DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_SHOW_TIME)
    }
}

internal fun repeatLabel(ctx: Context, plan: TriggerDefinition): String {
    val sep = ctx.getString(R.string.schedules_sep)
    return when {
        plan.calendarTime != null -> {
            val locale = ctx.resources.configuration.locales[0]
            val days = if (plan.calendarDays.isEmpty() || plan.calendarDays.size == 7) ctx.getString(R.string.schedules_every_day)
            else plan.calendarDays.sorted().joinToString(sep) { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.SHORT, locale) }
            "$days ${plan.calendarClocks().joinToString(sep) { clock(ctx, java.time.LocalTime.parse(it)) }}"
        }
        plan.intervalMs != null -> {
            val min = (plan.intervalMs!! / 60_000).toInt()
            if (min >= 60 && min % 60 == 0) ctx.resources.getQuantityString(R.plurals.schedules_every_hours, min / 60, min / 60)
            else ctx.resources.getQuantityString(R.plurals.schedules_every_minutes, min, min)
        }
        else -> ctx.getString(R.string.schedules_once)
    }
}

internal fun windowLabel(ctx: Context, w: TriggerWindow): String = ctx.getString(when (w.state) {
    TriggerWindowState.Delivered -> R.string.schedules_done
    TriggerWindowState.Skipped -> when (w.reason) {
        CONDITION_NOT_MET -> R.string.schedules_not_met
        CONDITION_COOLDOWN -> R.string.schedules_cooldown
        CONDITION_PLAN_EDITED -> R.string.schedules_cancelled
        else -> R.string.schedules_unchanged
    }
    TriggerWindowState.Failed -> R.string.schedules_failed_run
    TriggerWindowState.Unknown -> R.string.schedules_unknown
    TriggerWindowState.Claimed, TriggerWindowState.Dispatched, TriggerWindowState.ActionDispatched -> R.string.schedules_running_now
})
