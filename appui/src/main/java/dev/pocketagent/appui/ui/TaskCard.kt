package dev.pocketagent.appui.ui

import androidx.compose.ui.semantics.liveRegion
import dev.pocketagent.agent.display.textKey
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.kyant.backdrop.Backdrop
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.ui.kit.MiodoButton
import dev.pocketagent.appui.ui.kit.MiodoPill
import dev.pocketagent.appui.ui.kit.miodoSheetSurface
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.Mascot
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import kotlinx.coroutines.delay

/*
 * Task card ported from Poki iOS `Chat/TaskCard.swift` (AGPL-3.0): blue while the agent has the phone
 * (radius 26, padding 16, header 34 + title subheadline semibold + caption, steps 9 apart, 4dp bar with
 * "Step n of N"), plain with amber marks while it waits for you, and a one-row result card (radius 20,
 * app icon 32, footnote line, a 20dp tick / cross / stop) once over. Step entry motion is our own
 * (fade + rise on a spring); the iOS plan motion uses Motion+ parameters we may not copy.
 */

private enum class Tone { Blue, Amber, Plain }

/** What glass cards in the conversation sample: the light behind the page. */
val LocalCardBackdrop = staticCompositionLocalOf<com.kyant.backdrop.Backdrop?> { null }

/**
 * Poki's bubble and finished/working cards on iOS are solid (secondarySystemGroupedBackground) with a 0.5 ring and,
 * in light only, a 5 % shadow; dark separates by the ring alone. Glass is kept for the cards that ask (approval).
 */
@Composable
fun Modifier.solidCard(shape: androidx.compose.ui.graphics.Shape): Modifier {
    val t = tint
    return this
        .then(if (t.dark) Modifier else Modifier.shadow(Elevation.card, shape, ambientColor = Color.Black.copy(alpha = Elevation.cardAlpha), spotColor = Color.Black.copy(alpha = Elevation.cardAlpha)))
        .clip(shape).background(t.card)
        .border(0.5.dp, if (t.dark) Color.White.copy(alpha = .10f) else Color.Black.copy(alpha = .06f), shape)
}

/** The card that asks (approval): iOS Glass.regular tinted. */
@Composable
fun Modifier.glassCard(shape: androidx.compose.ui.graphics.Shape, backdrop: Backdrop? = LocalCardBackdrop.current): Modifier {
    val t = tint
    return this.liquidGlass(backdrop, shape,
        // iOS Glass.regular: close to clear in dark (the page shows through, lifted a touch), milky in light.
        film = if (t.dark) Color.White.copy(alpha = .05f) else Color.White.copy(alpha = .92f), rim = Color.Black.copy(alpha = if (t.dark) 0f else 0.05f),
        blur = 10.dp, lensHeight = 8.dp, lensAmount = 10.dp, shadow = if (t.dark) 0.dp else 12.dp, innerRim = Color.White.copy(alpha = if (t.dark) .06f else .35f), interactive = false)
        .border(0.5.dp, Color.White.copy(alpha = if (t.dark) .14f else .6f), shape)
}

/** The live window's newest picture, for the conversation's latest task card (its result shows the last frame). */
val LocalLiveFrame = compositionLocalOf<dev.pocketagent.agent.LiveFrame?> { null }

/**
 * How the card opens a settings page to fix what ended the task.
 *
 * The chat already has this: the ready card's "fix" runs the same navigation (`rememberFixer`). Reusing
 * it means a failed task's action lands exactly where the setup card's does, and the app keeps one way
 * into the model page rather than growing a second.
 */
val LocalFix = compositionLocalOf<((dev.pocketagent.appui.ui.Need) -> Unit)?> { null }

/** M02: what the running task is doing or waiting for, so its card can say it instead of only counting seconds. */
val LocalRunProgress = compositionLocalOf<dev.pocketagent.agent.display.RunProgress?> { null }

@Composable
fun TaskCard(
    task: Row.Task,
    lastFrame: dev.pocketagent.agent.LiveFrame? = null,
    fresh: Boolean = false,
    /** F4: the projected run for this row, when a producer feeds one. Null keeps the pre-F4 card exactly. */
    projected: TaskRunCard? = null,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val lift = remember(task.id) { Animatable(if (fresh && !reduce) 8f else 0f) }
    val opacity = remember(task.id) { Animatable(if (fresh && !reduce) 0f else 1f) }
    LaunchedEffect(task.id, reduce) {
        if (reduce) lift.snapTo(0f) else lift.animateTo(0f, spring(.88f, 240f))
    }
    LaunchedEffect(task.id, reduce) {
        if (reduce) opacity.snapTo(1f) else opacity.animateTo(1f, Physics.quick())
    }
    // F4: the projected phase wins when there is one, so an approval shows as a wait rather than a running clock.
    val state = projectedState(task, projected)
    val blue = state == TaskState.Running
    val waits = state == TaskState.NeedsYou || state == TaskState.YourTurn
    val over = !blue && !waits
    var wasActive by remember(task.id) { mutableStateOf(!over) }
    SideEffect { if (!over) wasActive = true }
    var open by remember(task.id) { mutableStateOf<Boolean?>(null) }
    val isOpen = blue || (open ?: (state == TaskState.Failed || state == TaskState.YourTurn ||
        (state == TaskState.Stopped && task.steps.any { it.state == StepState.Done }) ||
        // A projected card that is waiting has something to show even when the row has no steps yet.
        (projected != null && waits)))
    val tone = if (blue) Tone.Blue else if (waits) Tone.Amber else Tone.Plain
    val ink = t.label
    val soft = t.secondaryLabel
    val shape = RoundedCornerShape(if (over) Radius.choice else Radius.task)
    val needsYouCd = stringResource(R.string.needs_you)
    val now by produceState(System.currentTimeMillis(), state) { while (blue || waits) { value = System.currentTimeMillis(); delay(1000) } } // clock: a 1 s ticker

    Column(
        Modifier.fillMaxWidth()
            .graphicsLayer {
                translationY = if (reduce) 0f else lift.value.dp.toPx()
                alpha = if (reduce) 1f else opacity.value
            }
            .solidCard(shape)
            .then(if (waits) Modifier.border(1.dp, t.amberLine, shape) else Modifier)
            .then(if (over) Modifier.clickable(role = Role.Button) { open = !isOpen } else Modifier)
            .then(if (waits) Modifier.semantics { stateDescription = needsYouCd } else Modifier)
            .padding(horizontal = if (over) 12.dp else 14.dp, vertical = if (over) 10.dp else 13.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        // Header row
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (over) 12.dp else 10.dp)) {
            // Avatar rule: active & waiting-for-you tasks (Running / NeedsYou / YourTurn) show the companion
            // because it is actively working or waiting on you; finished tasks (Done / Failed / Stopped) show
            // the target app's brand icon so historical cards scan cleanly by app.
            when {
                blue || waits -> Box(Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).background(if (blue) t.blueSoft else t.amberSoft), contentAlignment = Alignment.TopCenter) {
                    // Only a running card moves (one decoder each); a list of finished cards stays still.
                    MascotBust(if (blue) MascotState.PhoneUse else MascotState.Idle, 30.dp, still = !blue)
                }
                else -> AppIcon(task.pkg, task.app, knownApps.firstOrNull { it.pkg == task.pkg || it.app == task.app }?.brand ?: 0xFF0177FDL, 28.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (over) 2.dp else 1.dp)) {
                BasicText(task.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                val took = ((projected?.endedAtMs ?: task.endedAt ?: now) - task.startedAt).coerceAtLeast(0) / 1000
                val clock = "%d:%02d".format(took / 60, took % 60)
                val reasonText = projected?.reason ?: task.reason
                val progress = LocalRunProgress.current
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val waitReason = progress?.reason?.takeIf { blue }
                val waitLine = waitReason?.let { r ->
                    remember(r, progress.app, task.app) {
                        dev.pocketagent.agent.ResourcesTexts(ctx).text(r.textKey, progress.app ?: task.app)
                    }
                }
                val line: String = taskCardSubtitle(
                    state = state,
                    reasonText = reasonText,
                    clock = clock,
                    waitLine = waitLine,
                    doneText = stringResource(R.string.task_done_in, clock),
                    failedFallback = stringResource(R.string.task_failed, task.app),
                    stoppedFallback = stringResource(R.string.task_stopped, task.app),
                )
                val phase = task.state to waitReason
                val caption = Triple(phase, line, waitLine)
                val style = TextStyle(color = soft, fontSize = if (over) IosType.footnote else IosType.caption)
                Box(Modifier.heightIn(min = IosType.footnote.value.dp)) {
                    AnimatedContent(caption, contentKey = { it.first }, transitionSpec = {
                        if (reduce) EnterTransition.None togetherWith ExitTransition.None
                        else (fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick())).using(null)
                    }, label = "taskLine") { (shownPhase, text, announcement) ->
                        val semantics = when {
                            shownPhase != phase -> Modifier.clearAndSetSemantics {}
                            announcement != null -> Modifier.clearAndSetSemantics {
                                contentDescription = announcement
                                liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                            }
                            else -> Modifier
                        }
                        val lines = when {
                            reasonText != null && isOpen -> Int.MAX_VALUE
                            announcement != null -> 2
                            else -> 1
                        }
                        BasicText(text, semantics, maxLines = lines,
                            overflow = TextOverflow.Ellipsis, style = style)
                    }
                }
            }
            if (over) EndMark(task.state, animate = wasActive && !reduce)
        }
        // A failure the owner can fix: one tap to the page that fixes it, using the navigation the setup
        // card already has. Only for reasons that have such a page (a key, an empty account).
        task.suggestion?.let { suggestion ->
            val fix = LocalFix.current
            val openCd = stringResource(R.string.agent_open_model_and_key_ui)
            if (fix != null) {
                val need = when (suggestion) {
                    dev.pocketagent.agent.ModelSuggestion.ModelAndKey -> Need.Model
                }
                BasicText(openCd, Modifier.heightIn(min = 36.dp).clip(CircleShape).background(t.tertiaryFill)
                    .clickable(role = Role.Button) { fix(need) }
                    .semantics { contentDescription = openCd }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
            }
        }
        // VD result (tt 2026-11-18): the last frame the agent saw, and a way to see it for real on this phone.
        if (state == TaskState.Done && lastFrame != null) ResultFrame(task, lastFrame)
        // F4: when a producer feeds this row, the card is the plan, then the thought stream, then every tool call and
        // what it really did — all from one run's event timeline, never from the row's own ad-hoc fields.
        if (projected != null) {
            if (isOpen) ProjectedBody(projected, tone, soft, reduce)
        } else if (isOpen) {
            val showPlan = task.planSteps.isNotEmpty() && task.activity.isNotEmpty()
            if (showPlan) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    BasicText(stringResource(R.string.task_model_plan), style = TextStyle(color = soft, fontSize = IosType.footnote))
                    task.planSteps.forEach { line -> StepRow(line, null, tone) }
                }
            }
            val latestThoughtId = task.activity.lastOrNull { it is dev.pocketagent.agent.TaskActivity.Reasoning }?.id
            task.activity.forEach { event -> key(event.id) {
                when (event) {
                    is dev.pocketagent.agent.TaskActivity.Reasoning -> with(event.thought) {
                        ThoughtRow(text, startedAt, endedAt, expandedByDefault = id == latestThoughtId)
                    }
                    is dev.pocketagent.agent.TaskActivity.Tool -> {
                        val status = when (event.state) {
                            dev.pocketagent.agent.ToolActivityState.Running -> R.string.task_tool_running
                            dev.pocketagent.agent.ToolActivityState.Completed -> R.string.task_tool_completed
                            dev.pocketagent.agent.ToolActivityState.Refused -> R.string.task_tool_refused
                            dev.pocketagent.agent.ToolActivityState.Uncertain -> R.string.task_tool_uncertain
                            dev.pocketagent.agent.ToolActivityState.Refresh -> R.string.task_tool_refresh
                            dev.pocketagent.agent.ToolActivityState.NeedsOwner -> R.string.task_tool_needs_owner
                            dev.pocketagent.agent.ToolActivityState.Ended -> R.string.task_tool_ended
                        }
                        BasicText(stringResource(status, event.name), style = TextStyle(color = soft, fontSize = IosType.footnote))
                    }
                }
            } }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                val shownSteps = if (showPlan) task.steps.filter { it.state == StepState.Done || it.state == StepState.Failed }
                    else task.steps
                shownSteps.forEachIndexed { i, s -> key(i) { Entering { StepRow(s.text, s.state, tone, inserted = s.kind == dev.pocketagent.agent.StepKind.Inserted, over = over) } } }
                if (!showPlan) task.upcoming.forEach { StepRow(it, null, tone) }
            }
        }
    }
}

@Composable
private fun ResultFrame(task: Row.Task, frame: dev.pocketagent.agent.LiveFrame) {
    val t = tint
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val launch = remember(task.pkg) { ctx.packageManager.getLaunchIntentForPackage(task.pkg) }
    val lastFrameCd = stringResource(R.string.live_last_frame)
    val imageShape = RoundedCornerShape(Radius.image)
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        FramePicture(frame, Modifier.width(76.dp).aspectRatio(frameAspect(frame)).clip(imageShape)
            .border(0.5.dp, if (t.dark) Color.White.copy(alpha = .12f) else Color.Black.copy(alpha = .08f), imageShape)
            .semantics { contentDescription = lastFrameCd }, showTap = false)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (launch != null) BasicText(stringResource(R.string.live_open_on_phone, task.app),
                Modifier.heightIn(min = 36.dp).clip(CircleShape).background(t.tertiaryFill)
                    .clickable(role = Role.Button) { runCatching { ctx.startActivity(launch) } }.padding(horizontal = 14.dp, vertical = 9.dp),
                style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
        }
    }
}

/** A new step comes in from below, faded, on PlanMotion.stepEnter(). */
@Composable
private fun Entering(content: @Composable () -> Unit) {
    val reduce = rememberReducedMotion()
    val k = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(reduce) {
        if (reduce) k.snapTo(1f) else k.animateTo(1f, PlanMotion.stepEnter())
    }
    Box(Modifier.graphicsLayer {
        alpha = if (reduce) 1f else k.value.coerceIn(0f, 1f)
        translationY = if (reduce) 0f else (1f - k.value) * Space.s.toPx()
    }) { content() }
}

@Composable
private fun TaskPill(text: String, ink: Color, ground: Color) {
    MiodoPill(text = text, ink = ink, ground = ground)
}

@Composable
private fun EndMark(state: TaskState, animate: Boolean) {
    val t = tint
    val scale = remember(state) { Animatable(if (animate) .94f else 1f) }
    LaunchedEffect(state, animate) {
        if (animate) scale.animateTo(1f, PlanMotion.stepCheck(threshold = .001f)) else scale.snapTo(1f)
    }
    val (g, c) = when (state) { TaskState.Done -> Glyph.Check to t.green; TaskState.Failed -> Glyph.Cross to t.red; else -> Glyph.Stop to Color(0xFF8E8E93) }
    Box(Modifier.size(20.dp).graphicsLayer {
        scaleX = if (animate) scale.value else 1f
        scaleY = scaleX
    }.clip(CircleShape).background(c), contentAlignment = Alignment.Center) { GlyphIcon(g, Color.White, size = 13.dp, weight = 2.2.dp) }
}

/**
 * A tick when done, a cross when it failed, a breathing dot while under way, a small grey dot for a step to come
 * (H5/H12: rings read as choices to pick). Once the run is over, the step it was on is a grey square, not a live dot.
 */
@Composable
private fun StepRow(text: String, state: StepState?, tone: Tone, inserted: Boolean = false, over: Boolean = false) {
    val t = tint
    val ink = t.label
    val soft = t.secondaryLabel
    val accent = when (tone) { Tone.Blue -> t.blue; Tone.Amber -> t.amber; Tone.Plain -> t.green }
    // A step the agent added on its own (an ad in the way) says so by where it sits, not with a tag: tucked in under
    // the step it interrupted, a size down. Screen readers still hear it.
    val detour = stringResource(R.string.live_step_inserted)
    val reduce = rememberReducedMotion()
    Row(Modifier.then(if (inserted) Modifier.padding(start = 14.dp).semantics(mergeDescendants = true) { stateDescription = detour } else Modifier),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (inserted) 7.dp else 9.dp)) {
        Box(Modifier.size(if (inserted) 14.dp else 18.dp), contentAlignment = Alignment.Center) {
            when (state) {
                StepState.Done -> Box(Modifier.fillMaxSize().clip(CircleShape).background(t.green), contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Check, Color.White, size = 12.dp, weight = 2.dp) }
                StepState.Failed -> Box(Modifier.fillMaxSize().clip(CircleShape).background(t.red), contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Cross, Color.White, size = 10.dp) }
                StepState.Current, StepState.Waiting -> if (over) GlyphIcon(Glyph.Stop, soft, size = 12.dp, weight = 2.dp) else {
                    // Breathing ring with inner dot (Poki TaskStepRow geometry); static when reduced motion or covered.
                    val pulse = if (reduce) null else rememberInfiniteTransition(label = "now")
                        .animateFloat(0.45f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "k") // ambient: "now" breathing
                    val c = if (state == StepState.Waiting) t.amber else accent
                    Canvas(Modifier.fillMaxSize()) {
                        val k = pulse?.value ?: 1f
                        val ringStroke = 1.8.dp.toPx()
                        val ringRadius = (size.minDimension - ringStroke) / 2f
                        drawCircle(c.copy(alpha = 0.35f + 0.65f * k), radius = ringRadius, style = Stroke(width = ringStroke))
                        drawCircle(c, radius = 3.5.dp.toPx())
                    }
                }
                null -> Canvas(Modifier.fillMaxSize()) { drawCircle(soft.copy(alpha = .45f), radius = 2.5.dp.toPx()) }
            }
        }
        BasicText(text, Modifier.weight(1f, fill = false), style = TextStyle(color = if (state == null || state == StepState.Done || inserted) soft else ink, fontSize = if (inserted) IosType.footnote else IosType.subheadline, fontWeight = if (state == StepState.Current || state == StepState.Waiting) FontWeight.Medium else FontWeight.Normal))
    }
}

/**
 * The approval card above the message field (iOS: an approval shows as a card above the field). Plain card,
 * amber edge, what will happen in rows; Allow is the one solid button. Per T10 decision 2, Allow goes on to
 * the system unlock (ApprovalActivity → BiometricPrompt), so the button says so.
 */
@Composable
fun ApprovalCard(a: Waiting.Approve, deny: () -> Unit, allow: () -> Unit, enabled: Boolean = true) {
    val t = tint
    Column(
        Modifier.padding(horizontal = Space.l).fillMaxWidth()
            .miodoSheetSurface(highlightAmber = true).padding(Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(Radius.icon)).background(t.amberSoft), contentAlignment = Alignment.TopCenter) { MascotBust(MascotState.Idle, 30.dp, still = true) }
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(if (a.send) R.string.approve_title else R.string.approve_title_action), style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
            }
        }
        // VD (tt 2026-11-18): the screen the send will happen on, beside what will be sent. The engine leaves the
        // picture out when the screen held anything sensitive.
        Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.Top) {
            a.frame?.let { f ->
                val shot = stringResource(R.string.live_approve_shot)
                val thumbShape = RoundedCornerShape(Radius.image)
                FramePicture(f, Modifier.width(72.dp).aspectRatio(frameAspect(f)).clip(thumbShape)
                    .border(0.5.dp, if (t.dark) Color.White.copy(alpha = .12f) else Color.Black.copy(alpha = .08f), thumbShape)
                    .semantics { contentDescription = shot })
            }
            Column(Modifier.weight(1f).clip(RoundedCornerShape(Radius.row)).background(t.fill).padding(horizontal = Space.m, vertical = Space.s), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Fact(stringResource(R.string.fact_app), a.app)
                // 11-22: a sensitive tap that sends nothing names the control; there is no recipient or message.
                if (a.send) { Fact(stringResource(R.string.fact_to), a.to); Fact(stringResource(R.string.fact_body), a.body) }
                else Fact(stringResource(R.string.fact_action), a.action.ifBlank { "—" })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            CardButton(stringResource(R.string.deny), t.tertiaryFill, t.label, Modifier.weight(1f), deny, enabled)
            // Poki: Allow takes a 0.7 s hold, so a stray tap never lets a step through.
            HoldToAllowButton(stringResource(R.string.allow_hold), stringResource(R.string.allow), t.solid, t.onSolid,
                Modifier.weight(1.35f), enabled, a.requestId, allow)
        }
    }
}

/** The engine stepped back (S6 handoff): one line on why, one button. No live preview to lock — we never mirror the screen. */
@Composable
fun HandoffCard(done: () -> Unit) {
    val t = tint
    val shape = RoundedCornerShape(Radius.task)
    Column(
        Modifier.padding(horizontal = Space.l).fillMaxWidth()
            .glassCard(shape).border(1.dp, t.amberLine, shape).padding(Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(Radius.icon)).background(t.amberSoft), contentAlignment = Alignment.TopCenter) { MascotBust(MascotState.Idle, 30.dp, still = true) }
            Column(Modifier.weight(1f)) {
                BasicText(stringResource(R.string.handoff_title), style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                BasicText(stringResource(R.string.handoff_reason), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
            }
        }
        CardButton(stringResource(R.string.handoff_done), t.solid, t.onSolid, Modifier.fillMaxWidth(), done)
    }
}

@Composable
private fun Fact(label: String, value: String) {
    val t = tint
    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        BasicText(label, Modifier.widthIn(min = 44.dp, max = 120.dp), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        BasicText(value, Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun CardButton(text: String, ground: Color, ink: Color, modifier: Modifier, onClick: () -> Unit, enabled: Boolean = true) {
    MiodoButton(text = text, onClick = onClick, modifier = modifier, enabled = enabled, groundOverride = ground, inkOverride = ink)
}

/**
 * F4: the row state the card should show, given what the run projection knows.
 *
 * The projection is the truth when it exists — an approval is a wait even though the loop is "running", and a run
 * that ended is over even if its row has not caught up. With no projection this is exactly the old behaviour, so a
 * screen without a producer is unchanged.
 */
/**
 * Single mapping point for a task card's subtitle line (state + reason → display copy).
 * Keeps terminal & waiting reason rendering centralized so F5C-B's structured ending reason codes
 * can plug in here without scattering string logic across composables.
 */
internal fun taskCardSubtitle(
    state: TaskState,
    reasonText: String?,
    clock: String,
    waitLine: String?,
    doneText: String,
    failedFallback: String,
    stoppedFallback: String,
): String = when {
    // The reason leads for terminal/paused states: explains *why* instead of repeating the app name.
    !reasonText.isNullOrBlank() && (state == TaskState.Failed || state == TaskState.Stopped || state == TaskState.YourTurn || state == TaskState.NeedsYou) -> reasonText
    state == TaskState.Done -> reasonText?.takeIf { it.isNotBlank() }?.let { "$it · $doneText" } ?: doneText
    state == TaskState.Failed -> failedFallback
    state == TaskState.Stopped -> stoppedFallback
    else -> waitLine?.let { "$it · $clock" } ?: clock
}

internal fun projectedState(task: Row.Task, projected: TaskRunCard?): TaskState = when (projected?.phase) {
    TaskRunPhase.Working -> if (projected.approval != null) TaskState.NeedsYou else TaskState.Running
    TaskRunPhase.Question -> TaskState.YourTurn
    TaskRunPhase.Takeover, TaskRunPhase.Held -> TaskState.NeedsYou
    TaskRunPhase.Result -> when (projected.result) {
        RunResult.Done -> TaskState.Done
        RunResult.Failed -> TaskState.Failed
        RunResult.Stopped -> TaskState.Stopped
        null -> task.state
    }
    null -> task.state
}

/**
 * The plan, the thoughts and the tool calls, in that order (F4).
 *
 * The order is the answer to "what is this run doing": what it set out to do, what it is thinking now, and what it
 * has actually done. Reversing them (tools first) makes a card that reads like a log rather than like a plan being
 * carried out.
 */
@Composable
private fun ProjectedBody(card: TaskRunCard, tone: Tone, soft: Color, reduce: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (card.plan.isNotEmpty()) {
            BasicText(stringResource(R.string.run_ui_plan), style = TextStyle(color = soft, fontSize = IosType.footnote))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                card.plan.forEachIndexed { i, line ->
                    StepRow(line, card.stepStates.getOrNull(i)?.toStepState(), tone)
                }
            }
        }
        if (card.thoughts.isNotEmpty()) {
            // The newest thought open, older ones collapsed: the stream is readable live and does not push the plan
            // off the card. Reduced motion opens it straight away instead of growing the fold.
            val newest = card.thoughts.last()
            card.thoughts.dropLast(1).forEach { thought ->
                ThoughtRow(thought.text, thought.atMs, thought.atMs.takeIf { thought.done }, expandedByDefault = false)
            }
            ThoughtRow(newest.text, newest.atMs, newest.atMs.takeIf { newest.done }, expandedByDefault = true)
        }
        if (card.tools.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                card.tools.forEach { tool ->
                    BasicText(
                        stringResource(toolLine(tool.outcome), tool.name, tool.summary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            color = if (tool.outcome == ToolOutcome.Refused) soft else soft,
                            fontSize = IosType.footnote,
                        ),
                    )
                }
            }
        }
        // A local read: the card comes from another module, so the property cannot be smart-cast.
        val reason = card.reason
        if (reason != null && card.phase == TaskRunPhase.Result) {
            BasicText(reason, style = TextStyle(color = soft, fontSize = IosType.footnote))
        }
    }
}

/** A projected step state as the card's own type, so the same row composable draws both. */
internal fun StepUiState.toStepState(): StepState = when (this) {
    StepUiState.Pending -> StepState.Waiting
    StepUiState.Current -> StepState.Current
    StepUiState.Done -> StepState.Done
    StepUiState.Failed -> StepState.Failed
}

/**
 * One line per tool call: what was called, and which of the three things happened.
 *
 * The three are deliberately different sentences, not a tick and a cross: "sent, needs checking" is neither, and
 * showing it as success is how an unconfirmed send reads as delivered.
 */
internal fun toolLine(outcome: ToolOutcome): Int = when (outcome) {
    ToolOutcome.Committed -> R.string.run_ui_tool_committed
    ToolOutcome.Uncertain -> R.string.run_ui_tool_uncertain
    ToolOutcome.Refused -> R.string.run_ui_tool_refused
    ToolOutcome.Running -> R.string.run_ui_tool_running
}
