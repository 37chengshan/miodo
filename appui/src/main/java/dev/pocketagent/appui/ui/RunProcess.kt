package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.StepKind
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskActivity
import dev.pocketagent.agent.ToolActivityState
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion

/**
 * What a task card shows of a run (Figma A, tt 11-28), the same for both producers: the steps on a rail, and a log
 * of what the model thought and which tools it called. Which thought belongs to which step is not known yet (that
 * needs the process contract, GPT-SMC-PLAN-1 §4), so the log is never spread over the steps by guessing.
 */
internal data class ProcessStep(
    val text: String,
    val state: StepState?,
    val inserted: Boolean = false,
    /**
     * U2 (11-29 walk): done only because the model said it moved on. Mika marks every step before the one it names
     * as done; nothing checked them. A failed alarm card showed all four steps green, and an SMS run waiting for the
     * owner showed "发送短信 ✓" with nothing sent. A claimed step is passed, not proven: a quiet tick, no green, until
     * the run itself ends done.
     */
    val claimed: Boolean = false,
)

internal sealed interface ProcessLog {
    val at: Long

    /** [timed]: [endedAt] is a real end, so the time is worth saying. A live thought ([endedAt] null) is always timed. */
    data class Thought(val text: String, val startedAt: Long, val endedAt: Long?, val timed: Boolean) : ProcessLog {
        override val at: Long get() = startedAt
    }

    data class Tool(val res: Int, val args: List<String>, override val at: Long, val running: Boolean) : ProcessLog
}

internal data class ProcessView(val steps: List<ProcessStep>, val log: List<ProcessLog>) {
    /** Steps that really happened: done or failed. Not the plan's length, not the tool calls. */
    val stepCount: Int get() = steps.count { it.state == StepState.Done || it.state == StepState.Failed }

    /**
     * U21 (12-02): a projected run's concrete actions are its tool calls — the rows its process view lists. The plan's
     * coarse steps said "1 step" on a run that called 13 tools. Fall back to [stepCount] when a run recorded none.
     */
    val actionCount: Int get() = log.count { it is ProcessLog.Tool && !it.running }.takeIf { it > 0 } ?: stepCount

    /** Total thinking time, only from thoughts whose end is known; null when none is. */
    val thinkMs: Long? get() = log.filterIsInstance<ProcessLog.Thought>().filter { it.timed && it.endedAt != null }
        .takeIf { it.isNotEmpty() }?.sumOf { (it.endedAt!! - it.startedAt).coerceAtLeast(0) }

    val thoughts: Boolean get() = log.any { it is ProcessLog.Thought && it.text.isNotBlank() }
    val liveThought: ProcessLog.Thought? get() = (log.lastOrNull { it is ProcessLog.Thought } as ProcessLog.Thought?)?.takeIf { it.endedAt == null }
    val latestTool: ProcessLog.Tool? get() = log.lastOrNull { it is ProcessLog.Tool } as ProcessLog.Tool?
    val isEmpty: Boolean get() = steps.isEmpty() && log.isEmpty()
}

/** The old loop's row: its real steps then what is still to come; the model's plan only while nothing has run. */
internal fun processOf(task: Row.Task): ProcessView {
    val steps = if (task.steps.isNotEmpty() || task.upcoming.isNotEmpty()) {
        task.steps.map { ProcessStep(it.text, it.state, it.kind == StepKind.Inserted) } + task.upcoming.map { ProcessStep(it, null) }
    } else task.planSteps.map { ProcessStep(it, null) }
    val log = task.activity.filterNot { it is TaskActivity.Tool && it.name in ENDING_TOOLS }.mapIndexed { i, e ->
        when (e) {
            is TaskActivity.Reasoning -> ProcessLog.Thought(e.thought.text, e.thought.startedAt, e.thought.endedAt, timed = true)
            is TaskActivity.Tool -> ProcessLog.Tool(legacyToolLine(e.state), listOf(e.name), i.toLong(), e.state == ToolActivityState.Running)
        }
    }
    return ProcessView(steps, log)
}

/**
 * The projected run (F4 / Mika). A thought there carries only when it was first seen, so a finished one has no
 * honest length: it is shown without seconds. A plan step not started is a step to come, not a wait on the owner.
 */
internal fun processOf(card: TaskRunCard): ProcessView {
    val steps = card.plan.mapIndexed { i, line ->
        val state = card.stepStates.getOrNull(i)?.takeIf { it != StepUiState.Pending }?.toStepState()
        ProcessStep(line, state, claimed = state == StepState.Done && card.result != RunResult.Done)
    }
    val thoughts = card.thoughts.map { ProcessLog.Thought(it.text, it.atMs, it.endMs ?: it.atMs.takeIf { _ -> it.done }, timed = it.endMs != null) }
    val tools = card.tools.filterNot { it.name in ENDING_TOOLS }.map { ProcessLog.Tool(toolLine(it.outcome), listOf(it.name, it.summary), it.atMs, it.outcome == ToolOutcome.Running) }
    return ProcessView(steps, (thoughts + tools).sortedBy { it.at })
}

internal fun legacyToolLine(state: ToolActivityState): Int = when (state) {
    ToolActivityState.Running -> R.string.task_tool_running
    ToolActivityState.Completed -> R.string.task_tool_completed
    ToolActivityState.Refused -> R.string.task_tool_refused
    ToolActivityState.Uncertain -> R.string.task_tool_uncertain
    ToolActivityState.Refresh -> R.string.task_tool_refresh
    ToolActivityState.NeedsOwner -> R.string.task_tool_needs_owner
    ToolActivityState.Ended -> R.string.task_tool_ended
}

/**
 * Running: the rail (older finished steps folded into "N earlier steps"), what the current step is doing under it,
 * and the live thought. Over and closed: one summary line, "✦ Thought 14s · 5 steps   View process ›".
 * Over and open: the summary, every step on the rail, then the log with each thought folded.
 */
@Composable
internal fun RunProcess(view: ProcessView, running: Boolean, over: Boolean, open: Boolean, tone: Tone) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // U25: an ended card's "steps" is one of its action chips now, and the count is in its subtitle.
        if (over && (view.isEmpty || !open)) return@Column
        val tools = view.log.filterIsInstance<ProcessLog.Tool>()
        val detail = if (tools.isEmpty()) view.latestTool?.takeIf { running && it.running }?.let { toolText(it) } else null
        StepRail(view.steps, tone, over = over, fold = running, detail = detail)
        if (running && !over && tools.isNotEmpty()) {
            ToolActivityList(tools)
        }
        // The live thought is the conversation's status line above the card now (TaskStatusLine), not a second line in it.
        if (over) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            view.log.forEachIndexed { i, item ->
                key(i) {
                    when (item) {
                        is ProcessLog.Thought -> if (item.text.isNotBlank()) ThoughtRow(item.text, item.startedAt, item.endedAt ?: item.startedAt, expandedByDefault = false, timed = item.timed)
                        is ProcessLog.Tool -> ToolActivityRow(item)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolActivityList(tools: List<ProcessLog.Tool>) {
    val t = tint
    val shape = RoundedCornerShape(Radius.row)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(t.fill.copy(alpha = if (t.dark) 0.72f else 0.85f))
            .border(0.5.dp, if (t.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tools.forEachIndexed { i, item ->
            key(i) {
                ToolActivityRow(item, compact = true)
            }
        }
    }
}

@Composable
private fun ToolActivityRow(item: ProcessLog.Tool, compact: Boolean = false) {
    val t = tint
    val isFailed = item.res == R.string.run_ui_tool_refused || item.res == R.string.task_tool_refused ||
        item.res == R.string.run_ui_tool_failed || item.res == R.string.run_ui_tool_target_missing ||
        item.res == R.string.run_ui_tool_refresh_screen
    val isUncertain = item.res == R.string.run_ui_tool_uncertain || item.res == R.string.task_tool_uncertain || item.res == R.string.task_tool_needs_owner
    val dotColor = when {
        item.running -> t.blue
        isFailed -> t.red
        isUncertain -> t.amber
        else -> t.green
    }
    val detail = toolHumanDetail(item)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 2.dp else 10.dp, vertical = if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(dotColor.copy(alpha = if (item.running) 0.16f else 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            when {
                item.running -> Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                isFailed -> GlyphIcon(Glyph.Cross, dotColor, size = IconSize.nano, weight = IconStroke.bold)
                isUncertain -> Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                else -> GlyphIcon(Glyph.Check, dotColor, size = IconSize.nano, weight = IconStroke.bold)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            BasicText(
                toolText(item),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = if (item.running) t.label else t.secondaryLabel,
                    fontSize = IosType.footnote,
                    fontWeight = if (item.running) FontWeight.Medium else FontWeight.Normal,
                ),
            )
            if (detail != null) {
                BasicText(
                    detail,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.tertiaryLabel, fontSize = IosType.caption),
                )
            }
        }
    }
}

/** U24: the model ending the task is not a step it took; its reason is the card's subtitle. */
private val ENDING_TOOLS = setOf("end_not_done")

private val MARK = 18.dp
private val ROW_PAD = 5.dp

/**
 * Steps hang on one thin line through their marks (Mika's StepLine). While running, finished steps beyond the last
 * two fold into one "N earlier steps" line, so the step under way stays in view.
 */
@Composable
private fun StepRail(steps: List<ProcessStep>, tone: Tone, over: Boolean, fold: Boolean, detail: String?) {
    if (steps.isEmpty()) return
    val leadingDone = steps.indexOfFirst { it.state != StepState.Done }.let { if (it < 0) steps.size else it }
    val hidden = if (fold) (leadingDone - 2).coerceAtLeast(0) else 0
    val shown = steps.drop(hidden)
    val rows = (if (hidden > 0) 1 else 0) + shown.size
    Column {
        if (hidden > 0) RailRow(first = true, last = rows == 1, reached = true, done = true) {
            BasicText(androidx.compose.ui.res.pluralStringResource(R.plurals.process_earlier, hidden, hidden), style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote))
        }
        shown.forEachIndexed { i, s ->
            val index = i + (if (hidden > 0) 1 else 0)
            key(hidden + i) {
                val prevDone = if (i == 0) hidden > 0 else shown[i - 1].state == StepState.Done
                RailRow(first = index == 0, last = index == rows - 1, inserted = s.inserted, reached = prevDone, done = s.state == StepState.Done,
                    claimed = s.claimed, mark = { StepMark(s.state, tone, over, s.inserted, s.claimed) }) {
                    StepText(s, if (s.state == StepState.Current) detail else null, live = !over && tone == Tone.Blue)
                }
            }
        }
    }
}

@Composable
private fun RailRow(
    first: Boolean,
    last: Boolean,
    inserted: Boolean = false,
    /** The step before this one is done: the line into this mark is filled. */
    reached: Boolean = false,
    /** This step is done: the line out of its mark is filled. */
    done: Boolean = false,
    /** U2: done by the model's word only; the line fills in grey, not green. */
    claimed: Boolean = false,
    mark: @Composable () -> Unit = { Canvas(Modifier.size(MARK)) { drawCircle(Color.Gray.copy(alpha = .35f), radius = 2.dp.toPx()) } },
    content: @Composable () -> Unit,
) {
    val line = tint.line
    val fillColor = if (claimed) tint.secondaryLabel.copy(alpha = .5f) else tint.green
    val reduce = rememberReducedMotion()
    // The rail is the progress (tt 11-28: operation motion): a finished step fills the line down to the next mark,
    // out of the tick first, then into the next mark.
    val outFill by animateFloatAsState(if (done) 1f else 0f, if (reduce) snap() else tween(320, easing = FastOutSlowInEasing), label = "railOut")
    val inFill by animateFloatAsState(if (reached) 1f else 0f, if (reduce) snap() else tween(220, delayMillis = 260, easing = LinearOutSlowInEasing), label = "railIn")
    val detour = stringResource(R.string.live_step_inserted)
    Row(
        Modifier.fillMaxWidth()
            .drawBehind {
                if (first && last) return@drawBehind
                val x = MARK.toPx() / 2
                val cy = (ROW_PAD + MARK / 2).toPx()
                val w = 1.5.dp.toPx()
                drawLine(line, Offset(x, if (first) cy else 0f), Offset(x, if (last) cy else size.height), strokeWidth = w)
                if (!first && inFill > 0f) drawLine(fillColor, Offset(x, 0f), Offset(x, cy * inFill), strokeWidth = w)
                if (!last && outFill > 0f) drawLine(fillColor, Offset(x, cy), Offset(x, cy + (size.height - cy) * outFill), strokeWidth = w)
            }
            .then(if (inserted) Modifier.semantics(mergeDescendants = true) { stateDescription = detour } else Modifier)
            .padding(vertical = ROW_PAD),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(Modifier.size(MARK), contentAlignment = Alignment.Center) { mark() }
        Box(Modifier.weight(1f).heightIn(min = MARK), contentAlignment = Alignment.CenterStart) { content() }
    }
}

@Composable
private fun StepText(s: ProcessStep, detail: String?, live: Boolean = false) {
    val t = tint
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // The step under way carries the same blue sweep as "Thinking": the agent is on it now.
        BasicText(s.text, if (live && s.state == StepState.Current && !s.inserted) Modifier.shimmer(t.label) else Modifier, style = TextStyle(
            color = if (s.state == null || s.state == StepState.Done || s.inserted) t.secondaryLabel else if (s.state == StepState.Failed) t.red else t.label,
            fontSize = if (s.inserted) IosType.footnote else IosType.subheadline,
            fontWeight = if (s.state == StepState.Current || s.state == StepState.Waiting) FontWeight.Medium else FontWeight.Normal,
        ))
        if (detail != null) BasicText(detail, maxLines = 2, overflow = TextOverflow.Ellipsis, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
    }
}

/**
 * A tick when done, a cross when it failed, a breathing ring while under way, a small grey dot for a step to come
 * (H5/H12: rings read as choices to pick). Once the run is over, the step it was on is a grey square, not a live dot.
 * Every mark sits on the card's colour so the rail does not run through it.
 */
@Composable
private fun StepMark(state: StepState?, tone: Tone, over: Boolean, inserted: Boolean, claimed: Boolean = false) {
    val t = tint
    val accent = when (tone) { Tone.Blue -> t.blue; Tone.Amber -> t.amber; Tone.Plain -> t.green }
    val size = if (inserted) 14.dp else MARK
    val reduce = rememberReducedMotion()
    // A step that just finished (it was under way a moment ago): the green disc springs in and the tick draws itself.
    val prev = remember { arrayOf(state) }
    val k = remember(state) { Animatable(if (!reduce && state == StepState.Done && (prev[0] == StepState.Current || prev[0] == StepState.Waiting)) 0f else 1f) }
    SideEffect { prev[0] = state }
    LaunchedEffect(state) { if (k.value < 1f) k.animateTo(1f, spring(0.55f, 420f)) }
    val working = (state == StepState.Current) && !over && tone == Tone.Blue
    Box(Modifier.size(size).clip(CircleShape).background(t.card), contentAlignment = Alignment.Center) {
        when {
            state == StepState.Done && claimed -> Box(Modifier.fillMaxSize().clip(CircleShape)
                .border(1.5.dp, t.secondaryLabel.copy(alpha = .55f), CircleShape), contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Check, t.secondaryLabel, size = if (inserted) IconSize.nano else IconSize.micro, weight = IconStroke.regular) }
            else -> when (state) {
            StepState.Done -> Box(Modifier.fillMaxSize().graphicsLayer { val s = 0.4f + 0.6f * k.value; scaleX = s; scaleY = s }
                .clip(CircleShape).background(t.green).drawWithContent {
                    // The tick is revealed left to right, after the disc has mostly grown.
                    val r = ((k.value - 0.35f) / 0.65f).coerceIn(0f, 1f)
                    clipRect(right = this.size.width * (0.2f + 0.8f * r)) { this@drawWithContent.drawContent() }
                }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Check, Color.White, size = if (inserted) IconSize.nano else IconSize.micro, weight = IconStroke.bold) }
            StepState.Failed -> Box(Modifier.fillMaxSize().clip(CircleShape).background(t.red), contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Cross, Color.White, size = IconSize.nano, weight = IconStroke.bold) }
            StepState.Current, StepState.Waiting -> if (over) GlyphIcon(Glyph.Stop, t.secondaryLabel, size = IconSize.micro, weight = IconStroke.bold)
            // One turning ball per turn (UIREVIEW3 P0): the status line above the card spins; the step under way
            // here breathes in ink, so the two no longer turn side by side.
            else {
                // Breathing ring with inner dot (Poki TaskStepRow geometry); static when reduced motion or covered.
                val pulse = if (reduce) null else rememberInfiniteTransition(label = "now")
                    .animateFloat(0.45f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "k") // ambient: "now" breathing
                val c = if (state == StepState.Waiting) t.amber else if (working) t.label else accent
                Canvas(Modifier.fillMaxSize()) {
                    val k = pulse?.value ?: 1f
                    val ringStroke = 1.8.dp.toPx()
                    val ringRadius = (this.size.minDimension - ringStroke) / 2f
                    drawCircle(c.copy(alpha = 0.35f + 0.65f * k), radius = ringRadius, style = Stroke(width = ringStroke))
                    drawCircle(c, radius = 3.5.dp.toPx())
                }
            }
            null -> Canvas(Modifier.fillMaxSize()) { drawCircle(t.secondaryLabel.copy(alpha = .45f), radius = 2.5.dp.toPx()) }
            }
        }
    }
}

/**
 * A tool row in words: the tool's name and what happened. Raw JSON payloads are never shown directly
 * (11-29 release walk: "Open app · done: {"ok":true…"); readable targets are surfaced separately via [toolHumanDetail].
 */
@Composable
internal fun toolText(tool: ProcessLog.Tool): String = stringResource(tool.res, toolName(tool.args.firstOrNull().orEmpty()))

/** Extracts a clean, owner-readable detail (app/query/target) from a tool log entry, rejecting raw JSON noise. */
internal fun toolHumanDetail(tool: ProcessLog.Tool): String? = sanitizeToolDetail(tool.args.getOrNull(1))

/** A no-tool turn is recorded under this internal marker; it is not owner copy. */
private val INTERNAL_STEP_TOKENS = setOf("nothingtocheck")

internal fun sanitizeToolDetail(raw: String?): String? {
    val s = raw?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (s.lowercase() in INTERNAL_STEP_TOKENS) return null
    if (s.contains('{') || s.contains('}') || s.contains("\":")) return null
    return if (s.length <= 56) s else s.take(56) + "…"
}

/** The model's tool names said in the owner's words (UIREVIEW3: "open_app · 已完成" read like a debug log). */
@Composable
internal fun toolName(raw: String): String = stringResource(when {
    raw in setOf("phone_launch_app", "phone_open_app", "open_app", "launch_app") -> R.string.tool_open_app
    raw in setOf("tap", "click", "double_tap", "long_press", "phone_gesture", "phone_tap", "phone_click") -> R.string.tool_tap
    raw in setOf("type_text", "input_text", "clear_text", "phone_type_text", "phone_input", "phone_clear_text") -> R.string.tool_type
    raw in setOf("swipe", "scroll", "phone_swipe", "phone_scroll") -> R.string.tool_swipe
    raw == "back" || raw == "phone_back" -> R.string.tool_back
    raw == "home" || raw == "phone_home" -> R.string.tool_home
    raw == "send" -> R.string.tool_send
    raw in setOf("wait", "phone_wait") -> R.string.tool_wait
    raw in setOf("screenshot", "view_past_screens", "view_image", "phone_query", "phone_find", "phone_find_element", "phone_extract", "phone_collect", "phone_dialog", "phone_event",
        "phone_observe", "phone_list_elements", "phone_describe", "phone_find_visually", "phone_screenshot", "phone_dump_elements", "phone_read") -> R.string.tool_read
    raw in setOf("ask_user", "request_confirmation", "hand_to_user", "handle_obstacle") -> R.string.tool_ask
    raw == "phone_open_link" || raw.startsWith("web_") || raw == "search_web" -> R.string.tool_web
    raw in setOf("phone_set_alarm", "phone_set_timer", "phone_show_alarms") -> R.string.tool_alarm
    "calendar" in raw -> R.string.tool_calendar
    raw == "phone_list_apps" -> R.string.tool_list_apps
    raw.startsWith("phone_share") || raw == "share_file" -> R.string.tool_share
    raw == "phone_system_command" -> R.string.tool_system
    raw.startsWith("memory_") || raw.startsWith("task_memory") || raw == "profile_edit" -> R.string.tool_memory
    raw.startsWith("knowledge_") || raw.startsWith("skill_") -> R.string.tool_lookup
    "file" in raw || "director" in raw -> R.string.tool_files
    raw in setOf("press_key", "enter", "phone_press_key") -> R.string.tool_key
    raw == "phone_app_after_task" -> R.string.tool_wrap_up
    else -> R.string.tool_other
})
