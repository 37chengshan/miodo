package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * F9 P1/P2: extracted from Chat.kt — conversation list, row visibility filtering, scroll-to-bottom tracking,
 * top edge scroll fade under the floating glass bar, and bubble/task/thought dispatch.
 */

/**
 * What the conversation draws.
 *
 * A finished thought with nothing in it (a model that sends no reasoning) has no line to show: kept in the
 * list it is an empty item plus the 10 dp the column puts between items, which reads as a hole between the
 * user's line and the reply. It stays in the state (the row is real history), it is only not drawn — and the
 * scroll indices are computed from this same list, so "the bottom" means the bottom of what is visible.
 */
internal fun shownRows(rows: List<Row>): List<Row> =
    rows.filterNot { it is Row.Thought && it.endedAt != null && it.text.isBlank() }

/**
 * The user line a send just added: everything after [before], last user row.
 *
 * Not `rows.lastOrNull()`: a send appends the live thought row in the same state update, so the tail is a
 * `Row.Thought` by the time the caller looks, and then a photo-only send would show no message at all
 * (its text is blank, so the thumbnails were the whole message).
 */
internal fun sentUserRow(rows: List<Row>, before: Int): Row.User? =
    rows.drop(before.coerceAtLeast(0)).filterIsInstance<Row.User>().lastOrNull()

/** Pure helpers & test-facing object facade for jump/scroll/filter invariants. */
object ConversationList {
    fun filterShownRows(rows: List<Row>): List<Row> =
        shownRows(rows).let { s ->
            s.filterIndexed { i, r -> !(r is Row.Thought && r.endedAt != null && s.getOrNull(i + 1) is Row.Task) }
        }

    fun jumpToQuoteIndex(shown: List<Row>, quoteId: Long): Int =
        shown.indexOfFirst { it.id == quoteId }

    fun shouldAutoScrollOnStreamDelta(
        userScrolledUp: Boolean = false,
        previousLen: Int = 0,
        newLen: Int = 0,
        shownNotEmpty: Boolean = true,
        justSent: Boolean = false,
    ): Boolean = !userScrolledUp && shownNotEmpty && (justSent || newLen > previousLen)
}

internal fun filterShownRows(rows: List<Row>): List<Row> = ConversationList.filterShownRows(rows)

internal fun jumpToQuoteIndex(shown: List<Row>, id: Long): Int = ConversationList.jumpToQuoteIndex(shown, id)

internal fun shouldAutoScrollOnStreamDelta(
    hasStreamDelta: Boolean,
    shownNotEmpty: Boolean,
    justSent: Boolean,
    wasAtBottom: Boolean,
): Boolean = hasStreamDelta && shownNotEmpty && (justSent || wasAtBottom)

@Composable
internal fun Conversation(
    ui: AgentUiState,
    pics: Map<Long, List<ImageBitmap>>,
    topPad: Dp,
    bottomPad: Dp,
    /** Set while the list is away from its end; the button itself stands in the field's own row, over nothing (H13). */
    jump: MutableState<Jump?>,
    onReply: (Long, String) -> Unit = { _, _ -> },
    modelQuestion: WaitingForOwner? = null,
    onChoice: (Int, String) -> Unit = { _, _ -> },
    /** F4: projected cards keyed by task row, and the run question that has pills under its own bubble. */
    taskRuns: Map<Long, TaskRunCard> = emptyMap(),
    runQuestion: RunQuestion? = null,
    runQuestionEnabled: Boolean = false,
    onRunAnswer: (String) -> Unit = {},
    /** Ask the owner's sentence with this id again (C5); null hides the action. */
    onAskAgain: ((Long) -> Unit)? = null,
    /** Put an owner's prompt back into the composer to edit & resend. */
    onEditAndResend: ((String) -> Unit)? = null,
    /** Save an owner's prompt as a Home shortcut. */
    onSaveAsShortcut: ((String) -> Unit)? = null,
    /** Optional stall/reconnecting state from AgentSession. */
    stallState: dev.pocketagent.agent.NetworkStallState? = null,
    /** Trigger resume of an interrupted/failed run by runId. */
    onResumeRun: ((String) -> Unit)? = null,
    /** U25: whether that run has a checkpoint; without one the card shows "重来" alone. */
    canResume: ((String) -> Boolean)? = null,
    /** Trigger restarting a failed/stopped task from its prompt. */
    onRestartTask: ((Row.Task) -> Unit)? = null,
) {
    val list = rememberLazyListState()
    val rows = ui.rows
    // A finished plan thought right before its task folds into the task's status line: one line per turn (Grok).
    val shown = remember(rows) { filterShownRows(rows) }
    val leads = remember(rows) { shownRows(rows).zipWithNext().filter { (a, b) -> a is Row.Thought && a.endedAt != null && b is Row.Task }.associate { (a, b) -> b.id to (a as Row.Thought) } }
    val lastTaskId = rows.lastOrNull { it is Row.Task }?.id
    val played = remember { HashSet<Long>().apply { rows.forEach { add(it.id) } } }
    val fresh = remember { HashSet<Long>() }
    run {
        val new = rows.map { it.id }.filter { it !in played }
        if (new.size > 2) played += new else { played += new; fresh += new }
    }
    val scope = rememberCoroutineScope()
    var litRow by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(litRow) { if (litRow != null) { delay(900); litRow = null } } // clock: how long a row stays lit
    var wasAtBottom by remember { mutableStateOf(true) }
    fun jumpToQuote(id: Long) {
        val i = jumpToQuoteIndex(shown, id)
        if (i >= 0) {
            wasAtBottom = false
            scope.launch { list.animateScrollToItem(i); wasAtBottom = !list.canScrollForward }
            litRow = id
        }
    }
    val atBottom by remember { derivedStateOf { !list.canScrollForward } }
    // U4 (tt 11-30): following a turn scrolls no further than its first row (the owner's message) at the top. The
    // reply grows below it instead of pushing the card and the answer's head under the top bar and the mascot (no
    // veil there, by design). A turn that still fits is followed to the end as before (the list stops at its end);
    // once the owner has scrolled past that row themselves, following goes on to the end.
    fun followTarget(): Int {
        val start = shown.indexOfLast { it is Row.User }
        if (start < 0) return shown.size
        val passed = list.firstVisibleItemIndex > start ||
            (list.firstVisibleItemIndex == start && list.firstVisibleItemScrollOffset > 0)
        return if (passed) shown.size else start
    }
    var unseen by remember { mutableStateOf(false) }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(atBottom, dragged) {
        when {
            // Check dragged first so the very first frame of dragging upward from the bottom marks
            // wasAtBottom = false instead of hitting `atBottom` and fighting the user's scroll.
            dragged -> wasAtBottom = false
            atBottom -> { unseen = false; wasAtBottom = true }
            wasAtBottom && shown.isNotEmpty() && !list.isScrollInProgress -> list.animateScrollToItem(followTarget())
        }
    }
    val stickToBottom = wasAtBottom
    LaunchedEffect(bottomPad) { if (stickToBottom && shown.isNotEmpty()) list.scrollToItem(followTarget()) }
    val lastUserId = rows.lastOrNull { it is Row.User }?.id
    var seenUserId by remember { mutableStateOf(lastUserId) }
    var justSent by remember { mutableStateOf(false) }
    var seenSize by remember { mutableIntStateOf(shown.size) }
    LaunchedEffect(shown.size, ui.thinking, lastUserId) {
        val sent = lastUserId != null && lastUserId != seenUserId
        val batch = shown.size - seenSize > 2
        seenUserId = lastUserId
        seenSize = shown.size
        justSent = sent
        if (shown.isEmpty()) return@LaunchedEffect
        if (batch && !sent) { list.scrollToItem(shown.size); wasAtBottom = true; return@LaunchedEffect }
        if (sent || wasAtBottom) list.animateScrollToItem(followTarget()) else unseen = true
    }
    val liveLen = (rows.lastOrNull { it is Row.Thought } as? Row.Thought)?.takeIf { it.endedAt == null }?.text?.length
    val liveActivity = (rows.lastOrNull { it is Row.Task } as? Row.Task)?.activity?.lastOrNull()?.id
    val lastAssistantLen = (rows.lastOrNull() as? Row.Assistant)?.text?.length
    LaunchedEffect(liveLen, liveActivity, lastAssistantLen) {
        val hasDelta = liveLen != null || liveActivity != null || lastAssistantLen != null
        if (shouldAutoScrollOnStreamDelta(hasDelta, shown.isNotEmpty(), justSent, wasAtBottom)) {
            justSent = false
            list.animateScrollToItem(followTarget())
        }
    }
    Box(Modifier.fillMaxSize()) {
        val reduce = rememberReducedMotion()
        val sides = remember(shown) { shown.map { bubbleSide(it) } }
        // U3: a run waiting on the owner (a question, a takeover, an approval) — nothing is thinking meanwhile.
        val ownerWait = shown.any { it is Row.Task && projectedState(it, taskRuns[it.id]).let { s ->
            s == dev.pocketagent.agent.TaskState.NeedsYou || s == dev.pocketagent.agent.TaskState.YourTurn } }
        val t = tint
        val density = LocalDensity.current
        val statusTop = WindowInsets.statusBars.getTop(density).toFloat()
        val fadeStripModifier = if (t.dark) {
            Modifier
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    // tt 11-30: no veil over the conversation — it scrolls on under the clear glass bar (tt 11-28) and
                    // only the status bar's own strip fades, so text never runs into the clock.
                    val bar = statusTop + Space.l.toPx()
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            (statusTop / bar) to Color.Transparent,
                            1f to Color.Black,
                            startY = 0f,
                            endY = bar,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
        } else {
            // Light mode sits on a solid `t.page` backdrop, so a thin top strip gradient gives the exact
            // same status-bar fade without allocating a full-screen offscreen FBO on every scroll frame.
            Modifier
        }
        LazyColumn(
            Modifier.fillMaxSize().then(fadeStripModifier),
            state = list,
            contentPadding = PaddingValues(top = topPad, bottom = bottomPad, start = Space.l, end = Space.l),
        ) {
            itemsIndexed(shown, key = { _, it -> it.id }) { i, row ->
                val side = sides[i]
                val joinAbove = side != null && sides.getOrNull(i - 1) == side
                val joinBelow = side != null && sides.getOrNull(i + 1) == side
                val gap = when {
                    i == 0 -> 0.dp
                    joinAbove -> GROUP_GAP
                    shown[i - 1] is Row.Thought -> 0.dp // Grok reference: the status line (48dp touch row) sits right on what it produced
                    else -> BETWEEN_GROUPS
                }
                Box(
                    Modifier
                        .animateItem(
                            fadeInSpec = null,
                            fadeOutSpec = null,
                            // Critically damped (ζ = 1) so expanding/collapsing a task card glides
                            // subsequent rows into place without overshoot bounce.
                            placementSpec = if (reduce) null else spring(1f, THREAD_STIFFNESS, IntOffset.VisibilityThreshold),
                        )
                        .padding(top = gap),
                ) {
                    when (row) {
                        is Row.User -> Rising(row.id, fresh = System.currentTimeMillis() - row.at < 600) {
                            Column(
                                horizontalAlignment = Alignment.End,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (row.photos.isNotEmpty()) OutgoingPictures(row.photos)
                                else pics[row.id]?.let { Pictures(it) }
                                if (row.text.isNotBlank()) Bubble(
                                    row.text,
                                    outgoing = true,
                                    joinAbove = joinAbove,
                                    joinBelow = joinBelow,
                                    quote = row.quote,
                                    highlighted = litRow == row.id,
                                    onReply = { onReply(row.id, row.text) },
                                    onQuoteTap = { id -> jumpToQuote(id) },
                                    onAskAgain = onAskAgain?.let { ask -> { ask(row.id) } },
                                    onEditAndResend = onEditAndResend?.let { edit -> { edit(row.text) } },
                                    onSaveAsShortcut = onSaveAsShortcut?.let { save -> { save(row.text) } },
                                )
                            }
                        }
                        is Row.Assistant -> Dropping(row.id, fresh = row.id in fresh) {
                            // The newest reply while the session still works is arriving; every other one is final.
                            val streaming = (ui.busy || ui.thinking) && row.id == rows.lastOrNull()?.id
                            val asked = rows.subList(0, rows.indexOfFirst { it.id == row.id }.coerceAtLeast(0)).lastOrNull { it is Row.User }?.id
                            val askAgain = if (onAskAgain != null && asked != null) ({ onAskAgain(asked) }) else null
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Bubble(
                                    row.text,
                                    outgoing = false,
                                    streaming = streaming,
                                    onAskAgain = askAgain,
                                    joinAbove = joinAbove,
                                    joinBelow = joinBelow,
                                    quote = row.quote,
                                    highlighted = litRow == row.id,
                                    onReply = { onReply(row.id, row.text) },
                                    onQuoteTap = { id -> jumpToQuote(id) },
                                )
                                if (runQuestion != null && row.id == runQuestion.askerRowId &&
                                    row.text == runQuestion.modelWords
                                ) {
                                    ModelAnswerChoices(runQuestion.options, enabled = runQuestionEnabled, choose = onRunAnswer)
                                } else if (modelQuestion != null && row.id == rows.lastOrNull { it is Row.Assistant }?.id &&
                                    row.text == modelQuestion.detail?.trim()
                                ) {
                                    ModelAnswerChoices(modelQuestion.choices) { onChoice(modelQuestion.waitKey, it) }
                                } else if (!streaming && shown.getOrNull(i + 1) !is Row.Assistant) {
                                    // The last reply of a turn gets the action row; ask again goes back to the sentence it answered.
                                    ReplyActions(row.text, onAskAgain = askAgain)
                                }
                            }
                        }
                        is Row.Task -> Column {
                            TaskStatusLine(row, taskRuns[row.id], leads[row.id], stall = if (row.id == lastTaskId) stallState else null)
                            TaskCard(
                                row,
                                lastFrame = if (row.id == lastTaskId) LocalLiveFrame.current else null,
                                fresh = row.id in fresh,
                                projected = taskRuns[row.id],
                                onResumeRun = onResumeRun,
                                canResume = canResume,
                                onRestartTask = onRestartTask,
                            )
                        }
                        // U3: a thought left open while the run waits on the owner is not still thinking.
                        is Row.Thought -> if (ownerWait && row.endedAt == null) ThoughtRow(row.text, row.startedAt, row.startedAt, timed = false)
                            else ThoughtRow(row.text, row.startedAt, row.endedAt, liveStreamPreview = row.endedAt == null && row.text.isNotBlank())
                    }
                }
            }
            item(key = "thinking") {
                val since = remember(ui.thinking) { System.currentTimeMillis() }
                val ownRow = rows.any { it is Row.Thought && it.endedAt == null }
                AnimatedVisibility(ui.thinking && !ownRow && !ownerWait, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick())) {
                    Box(Modifier.padding(top = BETWEEN_GROUPS)) { ThoughtRow("", since, null) }
                }
            }
        }
        if (!t.dark) {
            val stripDp = with(density) { statusTop.toDp() } + Space.l
            val pageBg = t.page
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(stripDp)
                    .drawBehind {
                        val bar = size.height.coerceAtLeast(1f)
                        val stop = (statusTop / bar).coerceIn(0f, 0.95f)
                        drawRect(
                            Brush.verticalGradient(
                                0f to pageBg,
                                stop to pageBg,
                                1f to Color.Transparent,
                                startY = 0f,
                                endY = bar,
                            ),
                        )
                    },
            )
        }
        val away = !atBottom && shown.isNotEmpty()
        LaunchedEffect(away, unseen) {
            jump.value = if (away) Jump(unseen) { scope.launch { list.animateScrollToItem(shown.size) } } else null
        }
    }
}

/**
 * The turn's one status line above its task card (tt 11-29, Grok): live from send to the reply — the dot matrix and
 * the light on "正在思考 · 3s + newest sentence" while the model thinks, the step under way ("打开设置") while it acts,
 * a wait said as a wait — then "思考了 Ns ›" over everything it reasoned, plan thought included.
 */
@Composable
internal fun TaskStatusLine(
    task: Row.Task,
    projected: TaskRunCard?,
    lead: Row.Thought?,
    stall: dev.pocketagent.agent.NetworkStallState? = null,
) {
    val state = projectedState(task, projected)
    val view = if (projected != null) processOf(projected) else processOf(task)
    val start = lead?.startedAt ?: projected?.startedAtMs ?: task.startedAt
    val waits = state == dev.pocketagent.agent.TaskState.NeedsYou || state == dev.pocketagent.agent.TaskState.YourTurn
    val live = state == dev.pocketagent.agent.TaskState.Running || waits
    val thought = view.liveThought
    val slowWaitFallback = LocalRunProgress.current?.takeIf {
        live && !waits && stall == null && it.reason == dev.pocketagent.agent.display.WaitReason.ModelSlow
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val stallText = stall?.takeIf { live && !waits }?.let { s ->
        when (s.phase) {
            dev.pocketagent.agent.NetworkStallPhase.Reconnecting ->
                androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.think_stall_reconnecting, s.waitedSeconds)
            dev.pocketagent.agent.NetworkStallPhase.WaitingFirstByte,
            dev.pocketagent.agent.NetworkStallPhase.Stalled ->
                androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.think_stall_slow, s.waitedSeconds)
        }
    } ?: slowWaitFallback?.let {
        remember(task.app) {
            dev.pocketagent.agent.ResourcesTexts(ctx).text(dev.pocketagent.agent.TextKey.WaitModelSlow, task.app)
        }
    }
    // S5 (12-01): the model still reasons in English on some turns (13 of 21 in Chinese after the prompt fix). Live, a
    // thought not in the app's language says the step under way instead; its text stays under "thought for".
    val appLanguage = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language
    val currentStepText = view.steps.firstOrNull { it.state == dev.pocketagent.agent.StepState.Current }?.text
    val foreign = thought != null && ThinkText.foreign(thought.text, appLanguage)
    // Prevent a 1-3 word English prefix from flashing "Thinking" for 100ms before word 4 flips `foreign` to true.
    val pendingForeignSample = thought != null && !foreign &&
        appLanguage in setOf("zh", "ja", "ko") &&
        !thought.text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } &&
        thought.text.any { it in 'A'..'Z' || it in 'a'..'z' }
    val showLiveThought = thought != null && !foreign && !pendingForeignSample
    val label = when {
        waits -> androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.needs_you)
        stallText != null -> stallText
        showLiveThought -> null
        // U1 (tt 11-30): the line stays up for the whole run and says the step under way while the model acts.
        // Returning nothing here took the line away every turn and the card under it jumped a row each time.
        live -> currentStepText
        else -> null
    }
    val reasoning = (listOfNotNull(lead?.text) + view.log.filterIsInstance<ProcessLog.Thought>().map { it.text })
        .filter { it.isNotBlank() }.joinToString("\n\n")
    val mode = when {
        waits -> DotMode.Waiting
        // Slow/reconnecting network waits are still active runs, so they keep the rotating constellation rather
        // than the owner-wait breathing.
        stallText != null -> DotMode.Working
        showLiveThought -> DotMode.Thinking
        label != null -> dotModeForStep(label)
        else -> DotMode.Thinking
    }
    if (live) {
        val activeThoughtText = thought?.text.orEmpty()
        // Keep cumulative reasoning attached across tool turns so live thinking never flashes blank/collapses when a tool starts.
        ThoughtRow(
            text = reasoning.ifBlank { activeThoughtText },
            startedAt = thought?.startedAt ?: start,
            endedAt = null,
            timed = showLiveThought || label == null,
            liveLabel = label,
            liveMode = mode,
            liveStreamPreview = showLiveThought && activeThoughtText.isNotBlank(),
            liveStreamText = if (showLiveThought) activeThoughtText else "",
        )
    } else {
        // U9 (tt 11-30): "thought for" is the time really spent thinking — the plan thought and each turn's — not the
        // whole run (it said 653 s for a run that thought for a fraction of that). Unknown: the line names no time.
        val leadMs = lead?.let { l -> l.endedAt?.let { (it - l.startedAt).coerceAtLeast(0) } }
        val thinkMs = listOfNotNull(leadMs, view.thinkMs).takeIf { it.isNotEmpty() }?.sum()
        // U20 (12-02): with reasoning_effort=none a run has no reasoning and no thinking time. The ended line then said
        // "Thinking" next to the still ball and read as a thinking ball that had frozen. Nothing to say, no line.
        if (reasoning.isBlank() && thinkMs == null) return
        ThoughtRow(reasoning, 0L, thinkMs ?: 0L, timed = thinkMs != null)
    }
}
