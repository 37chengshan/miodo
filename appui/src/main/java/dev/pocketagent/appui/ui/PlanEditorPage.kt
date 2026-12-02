package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.trigger.PlanApps
import dev.pocketagent.trigger.PlanDraft
import dev.pocketagent.trigger.PlanRepeat
import dev.pocketagent.trigger.PlanValidation
import dev.pocketagent.trigger.ScheduleEditor
import dev.pocketagent.trigger.formatPlanEditorTime
import dev.pocketagent.trigger.parsePlanEditorTime
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * A plan by hand: which app, one sentence, when. After Mika's PlanEditorDialog (Apache-2.0, 6408516c): one draft,
 * previewed and saved by the same check. Ours differs in asking for no typed times (wheels) and in the app picker.
 */
object PlanEditorPage {
    /** Resolves an epoch timestamp into the schedule's own [draftZone] instead of the device default timezone. */
    fun resolveTriggerDate(epochMs: Long, draftZone: ZoneId): java.time.ZonedDateTime =
        java.time.Instant.ofEpochMilli(epochMs).atZone(draftZone)

    @Composable
    internal operator fun invoke(
        draft: PlanDraft, editing: Boolean, check: ScheduleEditor.Check, problem: String?, apps: List<PlanApps.App>?, saving: Boolean,
        onDraft: (PlanDraft) -> Unit, onPickApp: () -> Unit, onSave: () -> Unit, onBack: () -> Unit,
    ) {
        PlanEditorScreen(draft, editing, check, problem, apps, saving, onDraft, onPickApp, onSave, onBack)
    }
}

@Composable
private fun PlanEditorScreen(
    draft: PlanDraft, editing: Boolean, check: ScheduleEditor.Check, problem: String?, apps: List<PlanApps.App>?, saving: Boolean,
    onDraft: (PlanDraft) -> Unit, onPickApp: () -> Unit, onSave: () -> Unit, onBack: () -> Unit,
) {
    val t = tint
    val ctx = LocalContext.current
    GroupedPage(stringResource(if (editing) R.string.plan_edit else R.string.plan_new), onBack) {
        // A reminder only says its words, so it has no app to open.
        if (!draft.reminder) Section {
            val pkg = draft.targetPkg
            val known = pkg?.let { p -> knownApps.firstOrNull { it.pkg == p } }
            val resolved = scheduleAppLabel(pkg, apps.orEmpty())
            val display = resolved ?: PlanApps.labelFor(pkg, apps.orEmpty())
            val brand = known?.brand ?: 0xFF0177FDL
            SettingRow(display ?: stringResource(R.string.plan_app_any), sub = if (display == null) stringResource(R.string.plan_app_any_sub) else null, last = true,
                leading = {
                    if (pkg != null && resolved != null) AppIcon(pkg, resolved, brand, 32.dp)
                    else Box(Modifier.size(32.dp).clip(RoundedCornerShape(Radius.icon)).background(t.blueSoft),
                        contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Plus, t.blueText, size = IconSize.medium, weight = IconStroke.regular) }
                },
                onClick = onPickApp)
        }
        Section {
            SoftField(draft.content, { onDraft(draft.copy(content = it)) }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).heightIn(min = 66.dp),
                hint = stringResource(if (draft.reminder) R.string.plan_say_reminder else R.string.plan_say), textStyle = TextStyle(color = t.label, fontSize = IosType.body, lineHeight = androidx.compose.ui.unit.TextUnit(22f, androidx.compose.ui.unit.TextUnitType.Sp)),
                singleLine = false, maxLines = 6)
        }
        if (draft.condition.isNotBlank()) Section { SettingRow(stringResource(R.string.plan_condition), sub = draft.condition, last = true, chevron = false) }
        Section {
            RepeatBar(draft.repeat) { r -> onDraft(draft.copy(repeat = r, weekdays = if (r == PlanRepeat.Weekly && draft.weekdays.isEmpty()) setOf(LocalDate.now().dayOfWeek.value) else draft.weekdays)) }
            AnimatedContent(draft.repeat, transitionSpec = {
                fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick()) using SizeTransform { _, _ -> Physics.fold(androidx.compose.ui.unit.IntSize(1, 1)) }
            }, label = "planWhen") { repeat ->
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    when (repeat) {
                        PlanRepeat.Once -> OnceWheels(draft, onDraft)
                        PlanRepeat.Interval -> IntervalWheel(draft, onDraft)
                        PlanRepeat.Daily -> Clocks(draft, onDraft)
                        PlanRepeat.Weekly -> { WeekDays(draft, onDraft); Clocks(draft, onDraft) }
                    }
                }
            }
        }
        // What will happen, from the very plan that would be stored; or the one thing still missing.
        val said = problem ?: when (check) {
            is ScheduleEditor.Check.Ready -> formatPlanPreview(ctx, check.preview).ifEmpty { null }
            is ScheduleEditor.Check.Refused -> if (draft.content.isBlank() && check.reason == PlanValidation.MissingContent) null else stringResource(planProblem(check.problem))
        }
        val bad = problem != null || (check is ScheduleEditor.Check.Refused && said != null)
        BasicText(said.orEmpty(), Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp, end = 16.dp, top = 8.dp),
            style = TextStyle(color = if (bad) t.redInk else t.secondaryLabel, fontSize = IosType.footnote, lineHeight = androidx.compose.ui.unit.TextUnit(19f, androidx.compose.ui.unit.TextUnitType.Sp), fontFeatureSettings = "tnum"))
        Spacer(Modifier.height(12.dp))
        MainButton(stringResource(R.string.plan_save), enabled = check is ScheduleEditor.Check.Ready && !saving, onClick = onSave)
    }
}

/**
 * Formats upcoming run timestamps for the editor preview. Multiple runs are listed one per line so a time token
 * like "上午8:30" never splits mid-phrase across line wraps.
 */
internal fun formatPlanPreview(ctx: android.content.Context, runs: List<Long>): String {
    if (runs.isEmpty()) return ""
    if (runs.size == 1) return ctx.getString(R.string.plan_next, at(ctx, runs.first()))
    val lines = runs.joinToString("\n") { "· ${at(ctx, it)}" }
    return "${ctx.getString(R.string.plan_next_header)}\n$lines"
}

internal fun planProblem(problem: ScheduleEditor.Problem): Int = when (problem) {
    ScheduleEditor.Problem.TargetApp -> R.string.plan_bad_app
    ScheduleEditor.Problem.NotSaved -> R.string.plan_not_saved
    is ScheduleEditor.Problem.Field -> when (problem.reason) {
        PlanValidation.MissingContent -> R.string.plan_bad_empty
        PlanValidation.ContentTooLong, PlanValidation.ConditionTooLong -> R.string.plan_bad_long
        PlanValidation.TimeNotFuture -> R.string.plan_bad_past
        PlanValidation.InvalidWeekdays -> R.string.plan_bad_days
        else -> R.string.plan_bad_time
    }
}

/** Once / every day / every week / every so often, on one track; the thumb slides to the choice. */
@Composable
private fun RepeatBar(value: PlanRepeat, onPick: (PlanRepeat) -> Unit) {
    val t = tint
    val order = listOf(PlanRepeat.Once to R.string.plan_once, PlanRepeat.Daily to R.string.plan_daily, PlanRepeat.Weekly to R.string.plan_weekly, PlanRepeat.Interval to R.string.plan_interval)
    val at by androidx.compose.animation.core.animateFloatAsState(order.indexOfFirst { it.first == value }.toFloat(), Physics.smooth(), label = "repeat")
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(Radius.image)).background(t.tertiaryFill).padding(3.dp)) {
        val w = maxWidth / order.size
        Box(Modifier.matchParentSize()) {
            Box(Modifier.width(w).height(42.dp).graphicsLayer { translationX = at * w.toPx() }.clip(RoundedCornerShape(Radius.image)).background(if (t.dark) androidx.compose.ui.graphics.Color(0xFF48484A) else t.card))
        }
        Row(Modifier.fillMaxWidth()) {
            order.forEach { (r, label) ->
                Row(Modifier.weight(1f).heightIn(min = 42.dp).semantics { selected = r == value }.clickable(role = Role.Tab) { onPick(r) },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (r == value) GlyphIcon(Glyph.Check, t.label, size = IconSize.micro, weight = IconStroke.bold)
                    BasicText(stringResource(label), Modifier.padding(horizontal = 3.dp), maxLines = 1, softWrap = false,
                        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(androidx.compose.ui.unit.TextUnit(9f, androidx.compose.ui.unit.TextUnitType.Sp), IosType.subheadline, androidx.compose.ui.unit.TextUnit(0.5f, androidx.compose.ui.unit.TextUnitType.Sp)),
                        style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = if (r == value) FontWeight.SemiBold else FontWeight.Normal))
                }
            }
        }
    }
}

/** The day, the hour and the minute of a plan that runs once. */
@Composable
private fun OnceWheels(draft: PlanDraft, onDraft: (PlanDraft) -> Unit) {
    val ctx = LocalContext.current
    val zone = ZoneId.of(draft.zone)
    val at = parsePlanEditorTime(draft.firstAt, draft.zone) ?: java.time.LocalDateTime.now(zone).plusHours(1)
    val today = remember(draft.zone) { LocalDate.now(zone) }
    // Two months of days; a plan further out (made in the chat) keeps its own day as the last row.
    val days = remember(today, at.toLocalDate()) { (0L..60L).map { today.plusDays(it) }.let { if (at.toLocalDate() in it) it else it + at.toLocalDate() } }
    val names = remember(days, zone) { days.map { d -> when (d.toEpochDay() - today.toEpochDay()) {
        0L -> ctx.getString(R.string.plan_today)
        1L -> ctx.getString(R.string.plan_tomorrow)
        else -> {
            val fmt = android.text.format.DateFormat.getBestDateTimePattern(java.util.Locale.getDefault(), "MMMdEEE")
            java.time.format.DateTimeFormatter.ofPattern(fmt, java.util.Locale.getDefault()).format(d.atStartOfDay(zone))
        }
    } } }
    // Wheels outlive a recomposition: each turn edits the latest draft, not the one the wheel started with.
    val now by androidx.compose.runtime.rememberUpdatedState(at)
    fun put(v: java.time.LocalDateTime) = onDraft(draft.copy(firstAt = formatPlanEditorTime(v)))
    Wheels {
        Wheel(names, days.indexOf(at.toLocalDate()).coerceAtLeast(0), stringResource(R.string.plan_day), weight = 2f) { put(now.with(days[it])) }
        Wheel(hourNames(), at.hour, stringResource(R.string.plan_hour), loop = true) { put(now.withHour(it)) }
        Wheel(minutes, at.minute, stringResource(R.string.plan_minute), loop = true) { put(now.withMinute(it)) }
    }
}

/** The hour rows, written the way the phone writes hours: 00–23, or 12 AM–11 PM. */
@Composable
private fun hourNames(): List<String> {
    val ctx = LocalContext.current
    val locale = ctx.resources.configuration.locales[0]
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    return remember(locale, h24) {
        if (h24) (0..23).map { "%02d".format(it) }
        else java.time.format.DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "h"), locale).let { f -> (0..23).map { f.format(LocalTime.of(it, 0)) } }
    }
}

private val minutes = (0..59).map { "%02d".format(it) }

private fun clocksOf(draft: PlanDraft): List<LocalTime> =
    draft.clock.split(',', '，', '、').mapNotNull { runCatching { LocalTime.parse(it.trim()) }.getOrNull() }.ifEmpty { listOf(LocalTime.of(9, 0)) }

/** The times of day, one capsule each; the wheel sets the chosen one. A single time needs no capsules but the plus. */
@Composable
private fun Clocks(draft: PlanDraft, onDraft: (PlanDraft) -> Unit) {
    val t = tint
    val clocks = clocksOf(draft)
    var chosen by remember { mutableIntStateOf(0) }
    val i = chosen.coerceIn(0, clocks.lastIndex)
    val now by androidx.compose.runtime.rememberUpdatedState(clocks)
    val which by androidx.compose.runtime.rememberUpdatedState(i)
    fun put(list: List<LocalTime>) = onDraft(draft.copy(clock = list.joinToString(", ") { "%02d:%02d".format(it.hour, it.minute) }))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        clocks.forEachIndexed { n, c ->
            val on = n == i
            val said = clock(LocalContext.current, c)
            val remove = stringResource(R.string.plan_time_remove, said)
            Row(Modifier.heightIn(min = Space.x4).clip(CircleShape).background(if (on && clocks.size > 1) t.blueSoft else t.tertiaryFill).semantics { selected = on }
                .clickable(role = Role.Tab) { chosen = n }.padding(start = 16.dp, end = if (clocks.size > 1) 4.dp else 16.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(said, style = TextStyle(color = if (on && clocks.size > 1) t.blueText else t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"))
                if (clocks.size > 1) Box(Modifier.size(Space.x4).clip(CircleShape).semantics { contentDescription = remove }.clickable(role = Role.Button) {
                    put(clocks.filterIndexed { k, _ -> k != n }); chosen = if (n <= i) (i - 1).coerceAtLeast(0) else i
                }, contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro, weight = IconStroke.regular) }
            }
        }
        val add = stringResource(R.string.plan_time_add)
        // Six a day is plenty, and the row stays one thumb long.
        if (clocks.size < 6) Box(Modifier.size(Space.x4).clip(CircleShape).background(t.tertiaryFill).semantics { contentDescription = add }.clickable(role = Role.Button) {
            put(clocks + freeTime(clocks)); chosen = clocks.size
        }, contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Plus, t.blueText, size = IconSize.medium, weight = IconStroke.regular) }
    }
    Spacer(Modifier.height(8.dp))
    Wheels {
        Wheel(hourNames(), clocks[i].hour, stringResource(R.string.plan_hour), loop = true) { h -> put(now.mapIndexed { k, c -> if (k == which) c.withHour(h) else c }) }
        Wheel(minutes, clocks[i].minute, stringResource(R.string.plan_minute), loop = true) { m -> put(now.mapIndexed { k, c -> if (k == which) c.withMinute(m) else c }) }
    }
}

/** The next time of day a new capsule starts on: an hour after the last one, and not one already there. */
internal fun freeTime(clocks: List<LocalTime>): LocalTime {
    var c = clocks.last().plusHours(1)
    while (c in clocks) c = c.plusHours(1)
    return c
}

@Composable
private fun WeekDays(draft: PlanDraft, onDraft: (PlanDraft) -> Unit) {
    val t = tint
    val locale = LocalContext.current.resources.configuration.locales[0]
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), ) {
        DayOfWeek.entries.forEach { d ->
            val on = d.value in draft.weekdays
            val full = d.getDisplayName(java.time.format.TextStyle.FULL, locale)
            Box(Modifier.weight(1f).height(48.dp).semantics { selected = on; contentDescription = full }
                .clickable(role = Role.Checkbox) { /* PressIndication ticks once */ onDraft(draft.copy(weekdays = if (on) draft.weekdays - d.value else draft.weekdays + d.value)) }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(if (on) t.blue else t.tertiaryFill))
                BasicText(d.getDisplayName(java.time.format.TextStyle.NARROW, locale), style = TextStyle(color = if (on) androidx.compose.ui.graphics.Color.White else t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
            }
        }
    }
}

private val steps = listOf(15, 30, 60, 120, 180, 240, 360, 480, 720, 1440)

/** Every so often, from the time on the first wheels. A length the model made that is not in the list keeps its row. */
@Composable
private fun IntervalWheel(draft: PlanDraft, onDraft: (PlanDraft) -> Unit) {
    val mine = draft.intervalMinutes.trim().toIntOrNull() ?: 60
    val rows = remember(mine) { (steps + mine).distinct().sorted() }
    val names = rows.map { m -> if (m % 60 == 0) pluralStringResource(R.plurals.schedules_every_hours, m / 60, m / 60) else pluralStringResource(R.plurals.schedules_every_minutes, m, m) }
    Wheels { Wheel(names, rows.indexOf(mine), stringResource(R.string.plan_interval)) { onDraft(draft.copy(intervalMinutes = rows[it].toString())) } }
    BasicText(stringResource(R.string.plan_from), Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp), style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote))
    OnceWheels(draft, onDraft)
}

/** Every launchable app, with a search on top: icon, name; "no particular app" is the first row. Null = still reading. */
@Composable
internal fun AppPickerPage(apps: List<PlanApps.App>?, chosen: String?, onPick: (String?) -> Unit, onBack: () -> Unit) {
    val t = tint
    androidx.activity.compose.BackHandler(onBack = onBack)
    var query by remember { mutableStateOf("") }
    val found = remember(apps, query) { apps?.let { ScheduleEditor.picker(it, query) } }
    val backLabel = stringResource(R.string.cd_back)
    Column(Modifier.fillMaxSize().background(t.page).statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = backLabel }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Back, t.blueText, size = IconSize.regular, weight = IconStroke.bold)
            }
            Spacer(Modifier.width(4.dp))
            Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(Radius.row)).background(t.card).padding(horizontal = 14.dp, vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
                SoftField(query, { query = it }, Modifier.fillMaxWidth(), hint = stringResource(R.string.plan_search), textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
            }
        }
        if (found == null) return@Column
        if (found.isEmpty() && query.isNotBlank()) {
            BasicText(stringResource(R.string.plan_search_none, query.trim()), Modifier.fillMaxWidth().padding(top = 56.dp, start = 24.dp, end = 24.dp),
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
            return@Column
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp)) {
            if (query.isBlank()) item(key = "any") {
                Section { SettingRow(stringResource(R.string.plan_app_any), sub = stringResource(R.string.plan_app_any_sub), last = true, chevron = false,
                    trailing = { if (chosen == null) GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium) }, onClick = { onPick(null) }) }
                Spacer(Modifier.height(12.dp))
            }
            itemsIndexed(found, key = { _, a -> a.pkg }) { i, a ->
                val top = if (i == 0) 16.dp else 0.dp
                val bottom = if (i == found.lastIndex) 16.dp else 0.dp
                val brand = knownApps.firstOrNull { it.pkg == a.pkg }?.brand ?: 0xFF0177FDL
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(t.card)) {
                    SettingRow(a.label, last = i == found.lastIndex, chevron = false, leading = { AppIcon(a.pkg, a.label, brand, 32.dp) },
                        trailing = { if (chosen == a.pkg) GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium) }, onClick = { onPick(a.pkg) })
                }
            }
            item(key = "end") { Spacer(Modifier.navigationBarsPadding()) }
        }
    }
}
