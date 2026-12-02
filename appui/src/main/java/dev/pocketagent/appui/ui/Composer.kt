package dev.pocketagent.appui.ui

import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * The message field, following the iOS composer's behaviour (Poki `ChatView` composer, `Attachments.swift`,
 * AGPL-3.0; the field itself is written fresh here): one glass sheet holds +, the words and the one button
 * that talks / sends / stops — the buttons inside are plain fills, no glass on glass. Controls stay on the
 * bottom edge while the words grow upward, at most 6 lines, then scroll. + adds photos, a camera photo or
 * files (pictures, PDF, txt / md / json); at most 6 go with one message, shown as a strip over the field.
 */

data class Attachment(val uri: Uri?, val kind: Kind, val name: String, val thumb: ImageBitmap?) {
    enum class Kind { Photo, Pdf, Text }
}

private const val MOST = 6

internal suspend fun readAttachment(ctx: android.content.Context, uri: Uri, mimeOverride: String? = null): Attachment? = withContext(Dispatchers.IO) {
    val type = ctx.contentResolver.getType(uri)?.takeIf { it.isNotBlank() } ?: mimeOverride.orEmpty()
    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    runCatching {
        when {
            type.startsWith("image/") -> {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                    val s = (720f / maxOf(info.size.width, info.size.height)).coerceAtMost(1f); d.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                }
                Attachment(uri, Attachment.Kind.Photo, name, bmp.asImageBitmap())
            }
            type == "application/pdf" -> ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                PdfRenderer(fd).use { r -> r.openPage(0).use { p ->
                    val b = Bitmap.createBitmap(180, (180f * p.height / p.width).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE); p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    Attachment(uri, Attachment.Kind.Pdf, name, b.asImageBitmap()) } }
            }
            else -> Attachment(uri, Attachment.Kind.Text, name, null)
        }
    }.getOrNull()
}

@Composable
fun Composer(
    draft: String, onDraft: (String) -> Unit, busy: Boolean, backdrop: Backdrop,
    /** While busy, a typed line is sent (and queued) instead of the button staying Stop; Stop returns once the field is empty. */
    canQueue: Boolean = false,
    /** The run stands still for the owner: the light that says "working" is off. */
    waiting: Boolean = false,
    /** Replaces the field's hint, e.g. "type your answer" while the run waits on a question. */
    hintOverride: String? = null,
    attachments: List<Attachment>, onAttach: (List<Attachment>) -> Unit, onRemove: (Attachment) -> Unit,
    send: () -> Unit, stop: () -> Unit, talk: () -> Unit,
    focus: androidx.compose.ui.focus.FocusRequester? = null,
    /** False while the planner cannot use attachments (M1 engine): no plus, so nothing gets silently dropped. */
    canAttach: Boolean = true,
    screenActual: dev.pocketagent.agent.ScreenActual? = null,
    onPair: (() -> Unit)? = null,
    /** Voice input: null when the bar cannot run here (no :voice module in this build). */
    voiceBar: VoiceBar? = null,
    /** Opens the spoken conversation; null hides its entry. */
    onVoiceCall: (() -> Unit)? = null,
    /** Set while the other feature holds the microphone; the entry is then disabled and says why. */
    voiceCallBusy: String? = null,
    /** Long press on Send: send this once with another run mode (tt 2026-11-18). Null: no menu. */
    sendWith: ((dev.pocketagent.agent.RunMode) -> Unit)? = null,
    /** F19 / E2E Stage A: steer active run mid-flight when busy instead of queueing a duplicate bubble. */
    onSteer: ((String) -> Unit)? = null,
    /** F19 / E2E Stage A: queue follow-up text until the active round ends. */
    onQueue: ((String) -> Unit)? = null,
    /** F19: long-press microphone gesture hook for push-to-talk / VoiceHold overlay. */
    onVoiceHoldGesture: (() -> Unit)? = null,
    /** V2 Variant A: inline ASCII mountain wave + particle-to-text decode card (true by default). */
    useAsciiVoiceCard: Boolean = true,
    /** Wave texture variant: Variant A (ASCII mountain, default) or Variant B (rounded pixel matrix). */
    voiceWaveVariant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
    /** 方案一: active full-duplex voice conversation bound inline inside the Composer capsule without covering chat. */
    inlineCall: InlineVoiceCallBinding? = null,
) {
    val t = tint
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var pending by remember { mutableStateOf<List<Uri>>(emptyList()) }
    LaunchedEffect(pending) { if (pending.isNotEmpty()) { onAttach(pending.mapNotNull { readAttachment(ctx, it) }); pending = emptyList() } }
    val room = (MOST - attachments.size).coerceAtLeast(1)
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxOf(2, room))) { pending = it.take(room) }
    var cameraOpen by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(problem) { if (problem != null) { kotlinx.coroutines.delay(2600); problem = null } } // clock: how long the line is said
    InAppCamera(cameraOpen, onClose = { cameraOpen = false },
        onShot = { f, thumb -> onAttach(listOf(Attachment(Uri.fromFile(f), Attachment.Kind.Photo, f.name, thumb))) },
        onAlbum = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onError = { problem = it })
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { pending = it.take(room) }
    var menu by remember { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val link = vdLink()
    var runMode by remember { mutableStateOf(RunModePref.get(ctx)) }
    val givenReasoning = LocalReasoningSettings.current
    val reasoning = givenReasoning ?: remember(ctx) { dev.pocketagent.model.ReasoningSettings.forApp(ctx) }
    fun readMainDepth(): dev.pocketagent.model.ThinkingDepth {
        val fm = reasoning.forRole(dev.pocketagent.model.ReasoningRole.Main)
            ?: return dev.pocketagent.model.ModelStorage.config(ctx).thinkingDepth()
        val levels = fm.options(dev.pocketagent.model.ReasoningRole.Main).levels
        return wireToThinkingDepth(fm.level(dev.pocketagent.model.ReasoningRole.Main), levels)
    }
    var depth by remember(reasoning) { mutableStateOf(readMainDepth()) }
    androidx.lifecycle.compose.LifecycleResumeEffect(reasoning) {
        runMode = RunModePref.get(ctx)
        depth = readMainDepth()
        onPauseOrDispose { }
    }
    val linkWarning = when {
        onPair == null || runMode == dev.pocketagent.agent.RunMode.Foreground ||
            screenActual == dev.pocketagent.agent.ScreenActual.Virtual -> null
        link == VdLink.Link.NotPaired -> R.string.mode_not_paired
        link == VdLink.Link.Down -> R.string.mode_disconnected
        link == VdLink.Link.Connecting -> R.string.mode_connecting
        else -> null
    }
    var typing by remember { mutableStateOf(false) }
    val field = focus ?: remember { androidx.compose.ui.focus.FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    Box(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).padding(top = 4.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AnimatedVisibility(problem != null, enter = fadeIn(Physics.quick()) + expandVertically(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkVertically(Physics.fold())) {
            BasicText(problem.orEmpty(), Modifier.padding(horizontal = 16.dp), style = TextStyle(color = t.red, fontSize = IosType.footnote))
        }
        AnimatedVisibility(attachments.isNotEmpty(), enter = fadeIn(Physics.quick()) + expandVertically(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkVertically(Physics.fold())) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 14.dp, end = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                attachments.forEach { a -> AttachmentTile(a) { onRemove(a) } }
            }
        }
        val radius = 24.dp // (40 + 2 x 4) / 2: a pill on one line
        val sheet = RoundedCornerShape(radius)
        // VOICE-UI2 #1: while the bar is open the field becomes the bar in place — same sheet, same height, so the
        // messages above never jump.
        val barPhase = voiceBar?.phase
        val voiceStageOpen = inlineCall != null || barPhase != null
        // tt 11-28 (Figma A, as GPT's box) + tt 11-29 "对话框为什么这么大" (Muse / ChatGPT): one 48 dp pill while empty or one
        // line, focused or not; only when the text wraps does the button row move under it, as in ChatGPT. Once grown it
        // stays grown until the draft is empty, so the wider field cannot flip it back and forth between two layouts.
        var lines by remember { mutableIntStateOf(1) }
        var grown by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) } // UIREVIEW a1-2: a rotated two-line draft keeps its layout
        // An emptied draft also forgets its line count: the last layout's 2 would otherwise grow the next first letter.
        LaunchedEffect(lines, draft.isEmpty()) { if (draft.isEmpty()) { grown = false; lines = 1 } else if (lines >= 2) grown = true }
        val expanded = !voiceStageOpen && grown
        val canSend = draft.isNotBlank() || attachments.isNotEmpty()
        // FIX1 #9: the primary action becomes Send once there is something to send, and dictation must not
        // disappear with it — otherwise typing a word first makes the microphone unreachable, and a second take
        // after "stop" (which puts the first take into the draft) is impossible too.
        // While a task runs the button is Stop, unless there is a line to steer/queue behind it:
        // clearing the field brings Stop back, so stopping is never more than one gesture away.
        val busyCanSubmit = onSteer != null || onQueue != null || canQueue
        val mode = when { busy && !(busyCanSubmit && canSend) -> 2; canSend -> 1; else -> 0 }
        val steerActive = busy && mode == 1 && onSteer != null
        // iOS parity (tt 2026-11-18): dictation is a plain microphone right of the field, before the main button,
        // and hidden while a task runs. Words go into the draft; nothing is sent until Send.
        val plus: @Composable () -> Unit = {
            // Plus: a plain fill (label at 12 % / 16 % dark), no glass on glass.
            if (canAttach) Box {
                val plusSource = remember { MutableInteractionSource() }
                val turn by animateFloatAsState(
                    if (menu) 45f else 0f,
                    if (reducedMotion) androidx.compose.animation.core.snap() else spring(.6f, 500f),
                    label = "plusTurn",
                )
                Box(Modifier.size(Space.x4).clip(CircleShape).pressableScale(plusSource, shape = CircleShape)
                    .clickable(plusSource, null, role = Role.Button) {
                        if (!menu) {
                            runMode = RunModePref.get(ctx)
                            depth = readMainDepth()
                        }
                        menu = !menu
                    }
                    .semantics {
                        contentDescription = ctx.getString(if (menu) R.string.plus_close else R.string.cd_add)
                        if (linkWarning != null) stateDescription = ctx.getString(linkWarning)
                    }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Plus, t.label, Modifier.graphicsLayer { rotationZ = turn }, size = IconSize.regular, weight = IconStroke.regular)
                    if (linkWarning != null) Box(Modifier.align(Alignment.TopEnd).padding(9.dp)
                        .size(6.dp).clip(CircleShape).background(t.amber))
                }
                PlusMenu(menu = menu, onDismiss = { menu = false },
                    canAdd = attachments.size < MOST, runMode = runMode, depth = depth, linkWarning = linkWarning,
                    onMode = { mode -> RunModePref.set(ctx, mode); runMode = mode },
                    onDepth = { next ->
                        val fm = reasoning.forRole(dev.pocketagent.model.ReasoningRole.Main)
                        if (fm != null) {
                            val levels = fm.options(dev.pocketagent.model.ReasoningRole.Main).levels
                            val wire = thinkingDepthToWire(next, levels)
                            when (fm.writeLevel(dev.pocketagent.model.ReasoningRole.Main, wire)) {
                                is dev.pocketagent.model.ReasoningStore.LevelWrite.Written -> {
                                    depth = next
                                    if (givenReasoning == null) dev.pocketagent.model.ModelStorage.config(ctx).setThinkingDepth(next)
                                }
                                is dev.pocketagent.model.ReasoningStore.LevelWrite.Refused -> {
                                    depth = readMainDepth()
                                }
                            }
                        } else {
                            if (givenReasoning == null) dev.pocketagent.model.ModelStorage.config(ctx).setThinkingDepth(next)
                            depth = next
                        }
                    },
                    onPair = { menu = false; onPair?.invoke() },
                    photos = { menu = false; photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    camera = { menu = false; cameraOpen = true },
                    files = { menu = false; files.launch(arrayOf("image/*", "application/pdf", "text/plain", "text/markdown", "application/json")) })
            }
            else Spacer(Modifier.width(4.dp))
        }
        val mic: @Composable () -> Unit = {
            // UIAUDIT P1: the microphone folds away when a task starts instead of vanishing and jumping the buttons.
            AnimatedVisibility(!busy, enter = fadeIn(Physics.quick()) + expandHorizontally(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkHorizontally(Physics.fold())) {
                val micSource = remember { MutableInteractionSource() }
                val voiceHold = LocalVoiceHoldController.current
                val micTouch = if (voiceHold != null) {
                    Modifier.size(Space.x4).clip(CircleShape)
                        .clickable(micSource, null, role = Role.Button, onClick = talk)
                        .voiceHoldGesture(
                            controller = voiceHold,
                            enabled = !busy,
                            onSend = { text ->
                                val clean = text.trim()
                                if (clean.isNotEmpty()) {
                                    onDraft(clean)
                                    send()
                                }
                            },
                            onKeep = { text ->
                                val clean = text.trim()
                                if (clean.isNotEmpty()) onDraft(mergeDraft(draft, clean))
                            },
                        )
                } else {
                    Modifier.size(Space.x4).clip(CircleShape)
                        .combinedClickable(
                            micSource,
                            null,
                            role = Role.Button,
                            onLongClick = onVoiceHoldGesture?.let { hold -> { haptics.performHapticFeedback(HapticFeedbackType.LongPress); hold() } },
                            onClick = talk,
                        )
                }
                Box(micTouch.semantics { contentDescription = ctx.getString(R.string.cd_talk) },
                    contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Mic, t.label, size = IconSize.regular, weight = IconStroke.regular)
                }
            }
        }
        // U11: voice call owns its own fixed slot beside dictation, never the bottom-right send slot,
        // so tapping Send right as a draft clears (or tapping a disabled Send) can never open a call by accident.
        val voiceCall: @Composable () -> Unit = {
            if (onVoiceCall != null) {
                AnimatedVisibility(!busy, enter = fadeIn(Physics.quick()) + expandHorizontally(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkHorizontally(Physics.fold())) {
                    val callBlocked = voiceCallBusy != null
                    val callSource = remember { MutableInteractionSource() }
                    val callBg by animateColorAsState(t.fill.copy(alpha = if (callBlocked) 0.4f else 1f), Physics.quick(), label = "callBg")
                    val callInk by animateColorAsState(t.label.copy(alpha = if (callBlocked) 0.4f else 1f), Physics.quick(), label = "callInk")
                    Box(
                        Modifier.size(Space.x4).clip(CircleShape)
                            .clickable(callSource, null, enabled = !callBlocked, role = Role.Button, onClick = onVoiceCall)
                            .semantics {
                                contentDescription = ctx.getString(R.string.cd_voice_call)
                                if (callBlocked) stateDescription = voiceCallBusy.orEmpty()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(36.dp).pressableScale(callSource, shape = CircleShape).clip(CircleShape).background(callBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            GlyphIcon(Glyph.Wave, callInk, size = IconSize.regular, weight = IconStroke.regular)
                        }
                    }
                }
            }
        }
        val main: @Composable () -> Unit = {
            // U11: the bottom-right primary button is dedicated to Send / Steer / Queue / Stop. When the draft is
            // empty and idle it stays a disabled Send button instead of morphing into Voice Call.
            val sendDisabled = mode == 0
            val source = remember { MutableInteractionSource() }
            val ground by animateColorAsState(
                if (sendDisabled) t.solid.copy(alpha = 0.14f) else t.solid,
                Physics.quick(),
                label = "btn",
            )
            val glyphInk by animateColorAsState(
                if (sendDisabled) t.secondaryLabel.copy(alpha = 0.7f) else t.onSolid,
                Physics.quick(),
                label = "btnInk",
            )
            var modeMenu by remember { mutableStateOf(false) }
            var busySendMenu by remember { mutableStateOf(false) }
            if (sendWith != null) RunModeMenu(modeMenu, onDismiss = { modeMenu = false }) { m -> modeMenu = false; haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); sendWith(m) }
            if (busy && mode == 1 && (onSteer != null || onQueue != null)) {
                BusySendMenu(
                    open = busySendMenu,
                    onDismiss = { busySendMenu = false },
                    onSteerPick = { busySendMenu = false; val text = draft.trim(); if (text.isNotEmpty()) { onSteer?.invoke(text); onDraft("") } },
                    onQueuePick = { busySendMenu = false; val text = draft.trim(); if (text.isNotEmpty()) { (onQueue ?: { send() })(text); onDraft("") } },
                    hasSteer = onSteer != null,
                    hasQueue = onQueue != null || canQueue,
                )
            }
            val canLongClick = mode == 1 && (sendWith != null || (busy && (onSteer != null || onQueue != null)))
            Box(Modifier.size(Space.x4).clip(CircleShape)
                .combinedClickable(source, null, enabled = !sendDisabled, role = Role.Button,
                    onLongClickLabel = if (canLongClick) ctx.getString(if (busy) R.string.queue_label else R.string.run_once) else null,
                    onLongClick = if (canLongClick) ({
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (busy) busySendMenu = true else modeMenu = true
                    }) else null,
                ) {
                    when (mode) {
                        1 -> if (busy) {
                            val text = draft.trim()
                            if (onSteer != null) {
                                onSteer(text)
                                onDraft("")
                            } else if (onQueue != null) {
                                onQueue(text)
                                onDraft("")
                            } else {
                                send()
                            }
                        } else {
                            send()
                        }
                        2 -> stop()
                        else -> Unit
                    }
                }
                .semantics {
                    contentDescription = ctx.getString(
                        when {
                            mode == 2 -> R.string.cd_stop
                            steerActive -> R.string.cd_steer
                            busy && mode == 1 -> R.string.cd_queue
                            else -> R.string.cd_send
                        },
                    )
                },
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(40.dp).pressableScale(source, shape = CircleShape).clip(CircleShape).background(ground), contentAlignment = Alignment.Center) {
                    AnimatedContent(mode == 2, transitionSpec = { (fadeIn(Physics.quick()) + scaleIn(Physics.pop(), 0.6f)) togetherWith fadeOut(Physics.quick()) }, label = "glyph") { stopping ->
                        if (stopping) GlyphIcon(Glyph.Stop, glyphInk, size = IconSize.medium, weight = IconStroke.bold)
                        else GlyphIcon(Glyph.ArrowUp, glyphInk, size = IconSize.medium, weight = IconStroke.bold)
                    }
                }
            }
        }
        val useDarkVoiceStage = inlineCall != null || (barPhase != null && useAsciiVoiceCard)
        val stageShape = RoundedCornerShape(VoiceStagePalette.CardCorner)
        val containerChrome = if (useDarkVoiceStage) {
            Modifier
                .shadow(
                    elevation = 14.dp,
                    shape = stageShape,
                    ambientColor = Color.Black.copy(alpha = 0.28f),
                    spotColor = Color.Black.copy(alpha = 0.32f),
                )
        } else {
            Modifier
                // Clear glass (tt 11-28): no animateContentSize on outer capsule so IME insets never fight spring height.
                .liquidGlass(backdrop, sheet, film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false, lensHeight = Chrome.softLensHeight, lensAmount = Chrome.softLensAmount)
                .chromeEdge(sheet) // tt 11-28: no edge light for now (flowingEdge kept for a later redesign)
                .padding(horizontal = 2.dp)
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = COMPOSER_FIELD_INSET)
                .then(containerChrome)
                // AUDIT C1: the whole capsule is the text field's target. The plus and send consume their own taps,
                // so only the rest of the glass gets here; a gesture, not a clickable, so no extra a11y node.
                // Not while the recording bar or inline voice call holds the field: a tap there must not pull the keyboard up (UIAUDIT P0-7).
                .pointerInput(!voiceStageOpen) { if (!voiceStageOpen) detectTapGestures { runCatching { field.requestFocus() }; keyboard?.show() } },
        ) {
            // Avoid snapping to 0f on first frame so VoiceBar/Composer toggle never flashes blank white.
            val barOpen = voiceStageOpen
            var prevBarOpen by remember { mutableStateOf(barOpen) }
            val swapAlpha = remember { Animatable(1f) }
            LaunchedEffect(barOpen) {
                if (prevBarOpen != barOpen) {
                    prevBarOpen = barOpen
                    if (reducedMotion) swapAlpha.snapTo(1f) else {
                        swapAlpha.snapTo(0.45f)
                        swapAlpha.animateTo(1f, Physics.quick())
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth()
                    .then(if (voiceStageOpen && !reducedMotion) Modifier.animateContentSize(Physics.fold()) else Modifier)
                    .graphicsLayer { alpha = swapAlpha.value },
            ) { // a Column: the two rows stack, not overlap
            if (inlineCall != null) {
                InlineVoiceCallCard(
                    binding = inlineCall,
                    variant = voiceWaveVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (barPhase != null) {
                if (useAsciiVoiceCard) {
                    val shownPartial = if (voiceBar.partialText.isNotBlank()) {
                        mergeDraft(draft, voiceBar.partialText)
                    } else {
                        draft
                    }
                    AsciiRecordingCard(
                        phase = barPhase,
                        partialText = shownPartial,
                        level = { voiceBar.currentLevel() },
                        onDelete = { voiceBar.delete { restored -> onDraft(restored) } },
                        onStop = { voiceBar.stop(send = false) },
                        onSend = { voiceBar.stop(send = true) },
                        onSettings = { voiceBar.openMicSettings() },
                        variant = voiceWaveVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    RecordingBar(
                        phase = barPhase,
                        onDelete = { voiceBar?.delete { restored -> onDraft(restored) } },
                        onStop = { voiceBar?.stop(send = false) },
                        onSend = { voiceBar?.stop(send = true) },
                        onSettings = { voiceBar?.openMicSettings() },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = if (expanded) Alignment.Bottom else Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (!expanded) plus()
            Box(Modifier.weight(1f).heightIn(min = Space.x4).padding(start = if (expanded) 14.dp else 4.dp, end = if (expanded) 10.dp else 0.dp, top = if (expanded) 10.dp else 13.dp, bottom = if (expanded) 6.dp else 13.dp), contentAlignment = Alignment.CenterStart) {
                // Text put in from outside (a pill, "rename") leaves the caret at its end (SoftField).
                SoftField(draft, onDraft, Modifier.fillMaxWidth().heightIn(max = 116.dp).onFocusChanged { typing = it.isFocused }.focusRequester(field),
                    hint = hintOverride ?: if (attachments.isEmpty()) stringResource(R.string.composer_hint, agentName()) else stringResource(R.string.composer_hint_add),
                    hintColor = t.homePlaceholder, singleLine = false, maxLines = 5, onLines = { lines = it },
                    textStyle = TextStyle(color = t.label, fontSize = IosType.body, lineHeight = IosType.body * 1.25f))
            }
                    if (!expanded) Row(verticalAlignment = Alignment.CenterVertically) { mic(); voiceCall(); main() }
                }
                if (expanded) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    plus()
                    Spacer(Modifier.weight(1f))
                    Row(verticalAlignment = Alignment.CenterVertically) { mic(); voiceCall(); main() }
                }
            }
            }
        }
    }
    }
}

@Composable
private fun AttachmentTile(a: Attachment, remove: () -> Unit) {
    val t = tint
    val removeCd = stringResource(R.string.cd_remove_attachment)
    Box {
        val shape = RoundedCornerShape(Radius.image)
        if (a.thumb != null) Image(a.thumb, a.name, Modifier.height(72.dp).aspectRatio((a.thumb.width.toFloat() / a.thumb.height.coerceAtLeast(1)).coerceIn(.5f, 1.8f)).clip(shape), contentScale = ContentScale.Crop)
        else Column(Modifier.height(64.dp).widthIn(min = 96.dp, max = 160.dp).clip(shape).background(t.fill).padding(10.dp), verticalArrangement = Arrangement.Center) {
            BasicText(a.name, maxLines = 1, style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
            BasicText(a.kind.name.lowercase(), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
        }
        // P2 touch target: the dot stays 22dp, the finger gets 48dp around it (same centre as before).
        Box(Modifier.align(Alignment.TopEnd).offset(19.dp, (-19).dp).size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = remove)
            .semantics { contentDescription = removeCd }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(t.solid.copy(alpha = .75f)), contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Cross, t.onSolid, size = IconSize.nano, weight = IconStroke.thin) }
        }
    }
}

/**
 * Long press on Send: "just this once" with another run mode. It grows out of the button (bottom right); the stored
 * choice is ticked, picking a row sends at once.
 */
@Composable
private fun RunModeMenu(open: Boolean, onDismiss: () -> Unit, pick: (dev.pocketagent.agent.RunMode) -> Unit) {
    val t = tint
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val stored = remember(open) { RunModePref.get(ctx) }
    val shape = RoundedCornerShape(Radius.card)
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    MenuPopup(
        visible = open,
        onDismissRequest = onDismiss,
        reduceMotion = rememberReducedMotion(),
        origin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f),
        positioner = positionedAt { anchor, _, _, popup ->
            IntOffset((anchor.right - popup.width + padPx).coerceAtLeast(0), (anchor.top - popup.height + padPx - gap).coerceAtLeast(0))
        },
    ) {
        Box(Modifier.padding(shadowPad)) {
            Column(Modifier.width(240.dp)
                .softMenuShadow(Radius.card, t.dark)
                .clip(shape).background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f))
                .border(0.5.dp, rimColor, shape).padding(vertical = 6.dp)) {
                BasicText(stringResource(R.string.run_once), Modifier.padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 4.dp),
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                dev.pocketagent.agent.RunMode.entries.forEachIndexed { i, m ->
                    // feel: one body for the whole menu (it opens on the pop spring); each row is a slice of that one motion,
                    // the one nearest the button first, so the stagger comes from position, not from timers.
                    val row = rememberMenuRow(2 - i)
                    Row(Modifier.fillMaxWidth().graphicsLayer { alpha = row.value; translationY = (1f - row.value) * 8.dp.toPx() }
                        .clickable(role = Role.Button) { pick(m) }.padding(horizontal = 18.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BasicText(stringResource(runModeName(m)), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                        if (m == stored) GlyphIcon(Glyph.Check, t.blue, size = IconSize.medium, weight = IconStroke.bold)
                    }
                }
            }
        }
    }
}

/** The plus menu: Photos, Take Photo, Files — opening upward from the button, in that order. */
@Composable
private fun PlusMenu(
    menu: Boolean,
    onDismiss: () -> Unit,
    canAdd: Boolean,
    runMode: dev.pocketagent.agent.RunMode,
    depth: dev.pocketagent.model.ThinkingDepth,
    linkWarning: Int?,
    onMode: (dev.pocketagent.agent.RunMode) -> Unit,
    onDepth: (dev.pocketagent.model.ThinkingDepth) -> Unit,
    onPair: () -> Unit,
    photos: () -> Unit,
    camera: () -> Unit,
    files: () -> Unit,
) {
    val t = tint
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val edge = with(density) { 12.dp.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val shape = RoundedCornerShape(Radius.card)
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    MenuPopup(
        visible = menu,
        onDismissRequest = onDismiss,
        reduceMotion = rememberReducedMotion(),
        origin = androidx.compose.ui.graphics.TransformOrigin(0f, 1f),
        positioner = positionedAt { anchor, window, _, popup ->
            val minX = edge - padPx
            val maxX = (window.width - popup.width - edge + padPx).coerceAtLeast(minX)
            IntOffset(
                (anchor.left - padPx).coerceIn(minX, maxX),
                (anchor.top - popup.height + padPx - gap).coerceAtLeast(0),
            )
        },
    ) {
        Box(Modifier.padding(shadowPad)) {
            Column(Modifier.width(304.dp).softMenuShadow(Radius.card, t.dark).clip(shape).background(t.card)
                .border(0.5.dp, rimColor, shape).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val pickerRow = rememberMenuRow(2)
                Row(Modifier.fillMaxWidth().graphicsLayer { alpha = pickerRow.value }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(Triple(R.string.plus_photos, Glyph.Photo, photos), Triple(R.string.plus_camera, Glyph.Camera, camera),
                        Triple(R.string.plus_files, Glyph.Document, files)).forEach { (label, icon, go) ->
                        Column(Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(Radius.image))
                            .background(t.line.copy(alpha = .35f)).clickable(enabled = canAdd, role = Role.Button, onClick = go)
                            .padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            GlyphIcon(icon, if (canAdd) t.label else t.tertiaryLabel, size = IconSize.medium)
                            BasicText(stringResource(label), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                        }
                    }
                }
                val modes = rememberMenuRow(1)
                Column(Modifier.graphicsLayer { alpha = modes.value }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    BasicText(stringResource(R.string.run_mode), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                    PlusSegments(dev.pocketagent.agent.RunMode.entries, runMode, { stringResource(runModeName(it)) }, onMode)
                    if (linkWarning != null) {
                        val warnShape = RoundedCornerShape(Radius.image)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 40.dp)
                                .clip(warnShape)
                                .background(t.amberSoft)
                                .border(0.5.dp, t.amberLine, warnShape)
                                .clickable(role = Role.Button, onClick = onPair)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            GlyphIcon(Glyph.Link, t.amberInk, size = IconSize.small, weight = IconStroke.bold)
                            BasicText(
                                stringResource(linkWarning),
                                Modifier.weight(1f),
                                style = TextStyle(color = t.amberInk, fontSize = IosType.footnote, fontWeight = FontWeight.Medium),
                            )
                            GlyphIcon(Glyph.Chevron, t.amberInk, size = IconSize.micro, weight = IconStroke.bold)
                        }
                    }
                }
                val thinking = rememberMenuRow(0)
                Column(Modifier.graphicsLayer { alpha = thinking.value }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    BasicText(stringResource(R.string.plus_thinking), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                    PlusSegments(dev.pocketagent.model.ThinkingDepth.entries, depth, { value ->
                        stringResource(when (value) {
                            dev.pocketagent.model.ThinkingDepth.Fast -> R.string.plus_fast
                            dev.pocketagent.model.ThinkingDepth.Standard -> R.string.plus_standard
                            dev.pocketagent.model.ThinkingDepth.Deep -> R.string.plus_deep
                        })
                    }, onDepth)
                }
            }
        }
    }
}

@Composable
private fun BusySendMenu(
    open: Boolean,
    onDismiss: () -> Unit,
    onSteerPick: () -> Unit,
    onQueuePick: () -> Unit,
    hasSteer: Boolean,
    hasQueue: Boolean,
) {
    val t = tint
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val shape = RoundedCornerShape(Radius.card)
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    MenuPopup(
        visible = open,
        onDismissRequest = onDismiss,
        reduceMotion = rememberReducedMotion(),
        origin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f),
        positioner = positionedAt { anchor, _, _, popup ->
            IntOffset((anchor.right - popup.width + padPx).coerceAtLeast(0), (anchor.top - popup.height + padPx - gap).coerceAtLeast(0))
        },
    ) {
        Box(Modifier.padding(shadowPad)) {
            Column(Modifier.width(200.dp)
                .softMenuShadow(Radius.card, t.dark)
                .clip(shape).background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f))
                .border(0.5.dp, rimColor, shape).padding(vertical = 6.dp)) {
                if (hasSteer) Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onSteerPick).padding(horizontal = 18.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(stringResource(R.string.steer_label), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                }
                if (hasQueue) Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onQueuePick).padding(horizontal = 18.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(stringResource(R.string.queue_label), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                }
            }
        }
    }
}

internal fun wireToThinkingDepth(wire: String?, levels: List<String>): dev.pocketagent.model.ThinkingDepth {
    if (wire == null) return if (levels.isEmpty()) dev.pocketagent.model.ThinkingDepth.Fast else dev.pocketagent.model.ThinkingDepth.Standard
    val lower = wire.trim().lowercase()
    val hasExplicitOff = levels.any { it.equals("none", ignoreCase = true) || it.equals("off", ignoreCase = true) }
    return when {
        lower in setOf("none", "off", "minimal") -> dev.pocketagent.model.ThinkingDepth.Fast
        lower == "low" -> if (levels.isEmpty() || hasExplicitOff) dev.pocketagent.model.ThinkingDepth.Standard else dev.pocketagent.model.ThinkingDepth.Fast
        lower in setOf("medium", "auto", "default") -> dev.pocketagent.model.ThinkingDepth.Standard
        lower in setOf("high", "xhigh", "max", "deep") -> dev.pocketagent.model.ThinkingDepth.Deep
        lower == "on" -> dev.pocketagent.model.ThinkingDepth.Deep
        lower.startsWith("budget:") -> {
            val budget = lower.removePrefix("budget:").toIntOrNull() ?: return dev.pocketagent.model.ThinkingDepth.Standard
            val budgets = levels.mapNotNull { it.lowercase().removePrefix("budget:").toIntOrNull() }.sorted()
            if (budgets.size >= 2) {
                when {
                    budget <= budgets.first() -> dev.pocketagent.model.ThinkingDepth.Fast
                    budget >= budgets.last() -> dev.pocketagent.model.ThinkingDepth.Deep
                    else -> dev.pocketagent.model.ThinkingDepth.Standard
                }
            } else when {
                budget <= 2048 -> dev.pocketagent.model.ThinkingDepth.Fast
                budget >= 16384 -> dev.pocketagent.model.ThinkingDepth.Deep
                else -> dev.pocketagent.model.ThinkingDepth.Standard
            }
        }
        else -> {
            val idx = levels.indexOfFirst { it.equals(wire, ignoreCase = true) }
            when {
                idx < 0 || levels.size <= 1 -> dev.pocketagent.model.ThinkingDepth.Standard
                idx == 0 -> dev.pocketagent.model.ThinkingDepth.Fast
                idx == levels.lastIndex -> dev.pocketagent.model.ThinkingDepth.Deep
                else -> dev.pocketagent.model.ThinkingDepth.Standard
            }
        }
    }
}

internal fun thinkingDepthToWire(depth: dev.pocketagent.model.ThinkingDepth, levels: List<String>): String? {
    if (levels.isEmpty()) return when (depth) {
        dev.pocketagent.model.ThinkingDepth.Fast -> "none"
        dev.pocketagent.model.ThinkingDepth.Standard -> "low"
        dev.pocketagent.model.ThinkingDepth.Deep -> "high"
    }
    return when (depth) {
        dev.pocketagent.model.ThinkingDepth.Fast ->
            levels.firstOrNull { it.equals("none", ignoreCase = true) || it.equals("off", ignoreCase = true) }
                ?: levels.firstOrNull { it.equals("low", ignoreCase = true) }
                ?: levels.firstOrNull { it.equals("minimal", ignoreCase = true) }
                ?: levels.first()
        dev.pocketagent.model.ThinkingDepth.Standard ->
            if (levels.any { it.equals("none", ignoreCase = true) || it.equals("off", ignoreCase = true) }) {
                levels.firstOrNull { it.equals("low", ignoreCase = true) }
                    ?: levels.firstOrNull { it.equals("medium", ignoreCase = true) }
                    ?: levels.getOrNull(levels.size / 2)?.takeIf { levels.size >= 3 }
                    ?: levels.firstOrNull { it.equals("on", ignoreCase = true) }
            } else {
                levels.firstOrNull { it.equals("medium", ignoreCase = true) }
                    ?: levels.getOrNull(levels.size / 2)?.takeIf { levels.size >= 3 }
                    ?: levels.firstOrNull { it.equals("on", ignoreCase = true) }
            }
        dev.pocketagent.model.ThinkingDepth.Deep ->
            levels.firstOrNull { it.equals("high", ignoreCase = true) }
                ?: levels.lastOrNull { it.equals("xhigh", ignoreCase = true) || it.equals("max", ignoreCase = true) || it.equals("on", ignoreCase = true) }
                ?: levels.last()
    }
}

@Composable
private fun <T> PlusSegments(values: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    val t = tint
    val shape = RoundedCornerShape(Radius.image)
    Row(Modifier.fillMaxWidth().clip(shape).background(t.line.copy(alpha = .35f))
        .then(Modifier.selectableGroup()).padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        values.forEach { item ->
            val active = item == selected
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(shape)
                .background(if (active) t.blue.copy(alpha = .14f) else Color.Transparent)
                .selectable(selected = active, role = Role.RadioButton, onClick = { onSelect(item) }),
                contentAlignment = Alignment.Center) {
                BasicText(label(item), style = TextStyle(color = if (active) t.blueText else t.label, fontSize = IosType.footnote))
            }
        }
    }
}

/** What the field's edge light does: nothing, a whole ring glowing on and off (typing), or a long arc running round (a task at work). */
enum class EdgeLight { Off, Glow, Run }

/** The light's three colours (tt 2026-11-17): blue, violet, pink. */
private val edgeColors = listOf(Color(0xFF4D8DFF), Color(0xFFA772FF), Color(0xFFFF73B3))

/**
 * Light on the field's edge (tt 2026-11-17).
 * Run (a task at work): a long arc, most of the way round, blue to violet to pink, turning once every 6 s.
 * Glow (the owner typing): the whole ring in the three colours, still, brightening and dimming unevenly —
 * two slow waves added, so it flickers on and off rather than pulsing like a metronome.
 * Off otherwise. Both have a softer glow just inside the edge and fade in and out.
 * With reduced motion the arc stands still and the ring stays at an even brightness.
 */
@Composable
fun Modifier.flowingEdge(shape: androidx.compose.ui.graphics.Shape, dark: Boolean, mode: EdgeLight): Modifier {
    val reduce = rememberReducedMotion()
    // feel: a light coming on is smooth (1.8 Hz, ζ 1, ~0.5 s); going out is quick (no light lingers after its reason).
    val runState = animateFloatAsState(if (mode == EdgeLight.Run) 1f else 0f, if (mode == EdgeLight.Run) Physics.smooth() else Physics.quick(), label = "edgeRun")
    val glowState = animateFloatAsState(if (mode == EdgeLight.Glow) 1f else 0f, if (mode == EdgeLight.Glow) Physics.smooth() else Physics.quick(), label = "edgeGlow")
    val run by runState
    val glow by glowState
    // The ring drifts only while the run really works and the host is visible & foregrounded;
    // covered (LocalCovered via rememberReducedMotion) or backgrounded (ON_STOP) spends 0 frames.
    var inForeground by remember { mutableStateOf(true) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { inForeground = true }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { inForeground = false }
    val drifting by remember { androidx.compose.runtime.derivedStateOf { runState.value > 0f } }
    var turn by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    androidx.compose.runtime.LaunchedEffect(drifting, reduce, inForeground) {
        if (reduce || !drifting || !inForeground) return@LaunchedEffect
        var last = 0L
        while (true) withFrameNanos { now -> // ambient: edge light clock
            if (last != 0L) turn = (turn + (now - last) / 1e9f * 36f) % 360f
            last = now
        }
    }
    // H15: one closed ring of soft light. It has no dark stretch, so there is no arc to see turning like a wheel and
    // nothing that looks stuck when motion is off.
    val a = if (dark) 0.75f else 0.85f
    fun argb(c: Color) = c.copy(alpha = a).toArgb()
    val ring = intArrayOf(argb(edgeColors[0]), argb(edgeColors[1]), argb(edgeColors[2]), argb(edgeColors[1]), argb(edgeColors[0]))
    val ringStops = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
    return this.drawWithCache {
        val path = androidx.compose.ui.graphics.Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
        val cx = size.width / 2f; val cy = size.height / 2f
        val shader = android.graphics.SweepGradient(cx, cy, ring, ringStops)
        val brush = androidx.compose.ui.graphics.ShaderBrush(shader)
        val matrix = android.graphics.Matrix()
        // Three bands just inside the outline, each narrower and brighter, add up to one light that falls off inwards.
        // Each is a stroke's area intersected with the capsule, worked out once per size (a clipPath per frame was a
        // stencil clip). EvenOdd keeps the hole: NonZero filled the whole capsule.
        val bands = listOf(12.dp to .16f, 7.dp to .24f, 3.dp to .42f).map { (w, k) ->
            android.graphics.Path().also { band ->
                android.graphics.Paint().apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = w.toPx() }.getFillPath(path.asAndroidPath(), band)
                band.op(path.asAndroidPath(), android.graphics.Path.Op.INTERSECT)
                band.fillType = android.graphics.Path.FillType.EVEN_ODD
            }.asComposePath() to k
        }
        onDrawWithContent {
            drawContent()
            val light = maxOf(run, glow * .7f)
            if (light > 0f) {
                matrix.setRotate((if (reduce) 0f else turn) + 200f, cx, cy)
                shader.setLocalMatrix(matrix)
                bands.forEach { (band, k) -> drawPath(band, brush, alpha = k * light) }
            }
        }
    }
}

/** AUDIT-H-FIX1: the field's own side margin. The reply card sits at the same width, so it reads as part of it. */
val COMPOSER_EDGE = 16.dp

/** The text capsule sits this much further in than the cards above it: 16 + 18 = 34 dp, the narrower Figma A composer (tt 11-28). */
val COMPOSER_FIELD_INSET = 0.dp

/**
 * A menu row's entrance as a slice of one body: the menu's own progress runs 0 → 1 on the pop spring, and row [order]
 * (0 = nearest the button) appears over its own stretch of it. Read in the draw phase only.
 */
@Composable
private fun rememberMenuRow(order: Int): androidx.compose.runtime.State<Float> {
    val body = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { body.animateTo(1f, Physics.pop()) }
    return remember { androidx.compose.runtime.derivedStateOf { ((body.value - order * 0.12f) / 0.76f).coerceIn(0f, 1f) } }
}
