package dev.pocketagent.appui.ui

import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.derivedStateOf
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animateFloatAsState

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Waiting
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * The chat page, ported from Poki iOS `Chat/ChatView.swift`, `HomeView.swift`, `TaskCard.swift` (AGPL-3.0)
 * and `MessageBubble.swift` (from Mackarous/ConversationUI, MIT, Copyright (c) 2024 Andrew Mackarous).
 * The message field is our own (the iOS one derives from a project with no licence).
 */

/**
 * D9: an anchor measured in root coordinates still carries whatever a parent has translated this page by.
 * Re-expressing the anchor and the page's own origin in the same frame cancels that translation, so a page that
 * is pushed around is still landed on where its own layout put things.
 */
internal fun pageLocal(anchor: Offset, origin: Offset): Offset =
    if (anchor.isSpecified && origin.isSpecified) anchor - origin else Offset.Unspecified

private fun Mood.mascot() = when (this) {
    Mood.Ready -> MascotState.Idle
    Mood.Tripped -> MascotState.Fail
    Mood.Thinking -> MascotState.Thinking
    Mood.Working -> MascotState.PhoneUse
    Mood.Waiting -> MascotState.Waiting
    Mood.Done -> MascotState.Success
}

@Composable
fun ChatPage(session: AgentSession, lang: String, onGalleryNext: (() -> Unit)?, initialDraft: String = "",
    onMenu: () -> Unit = {}, onNew: () -> Unit = { session.reset() }, missing: List<Need> = emptyList(),
    /** F4: the runs' projections. Null keeps the page exactly as it was before F4 (the gate tests pass none). */
    runProjection: TaskRunLedger? = null,
    fix: (Need) -> Unit = {}) {
    // Set by the host when it can write the open conversation to disk; null in the gate tests.
    val saveNow = LocalSaveChat.current
    val t = tint
    // Compose observes the flow, not the getters on AgentSession: every read below goes through [ui].
    val ui by session.state.collectAsState()
    // F4: one task card per projected run. A snapshot per composition is enough: the ledger is fed by the producer,
    // which invalidates this page when it publishes (F5 owns that subscription).
    val runCards = runProjection?.state?.collectAsState()?.value
    val lastTaskRow = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
    val projected = runCards?.get(lastTaskRow?.id)
    val runNow = runProjection?.clockMs() ?: System.currentTimeMillis()
    // VD-UI-ALIGN v1 A: until the first task, the three things VD needs show as one ready card instead of the notice.
    // Walkthrough 11-20: once the owner has said anything the page is a conversation, and the card (which took a third
    // of the screen) gives way to the one-line notice, even when no task has run yet (a schedule, a question).
    val readyShown = ui.rows.none { it is dev.pocketagent.agent.Row.Task || it is dev.pocketagent.agent.Row.User } && vdNeeds.any { it in missing }
    // VD mode: the agent's screen, for the floating window, the voice panel and the latest result card.
    val rawFrame by session.liveFrame.collectAsState()
    val rawStream by session.liveStream.collectAsState()
    val screenStatus by session.screenStatus.collectAsState()
    val (liveFrame, liveStream) = dev.pocketagent.appui.livePictures(rawFrame, rawStream, screenStatus.actual)
    val queued by session.queued.collectAsState()
    val waitingOwner by session.waitingForOwner.collectAsState()
    // True once a take-over moved the app to the owner's own screen, for this wait only.
    var handedOver by remember(waitingOwner?.waitKey) { mutableStateOf(false) }
    var viewerOpen by remember { mutableStateOf(false) }
    // takeOver/handled run shell commands (move-stack): never on the main thread.
    val ownerScope = rememberCoroutineScope()
    fun offMain(block: () -> Unit) { ownerScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching(block) } }
    // A send during a task queues behind it (EngineSession, Mika's rule). The scripted gallery has no queue, so it
    // keeps the old "stop while busy" button.
    val canQueue = session !is dev.pocketagent.appui.proto.FakeSession
    val home = !ui.started
    // A3 (vivo 11-23): a conversation reopened from the drawer arrives whole, and the home greeting used to cross-fade
    // over its bubbles. A batch from empty is a reopen: the greeting is simply gone. Plain holders, read while drawing.
    val reopened = remember { booleanArrayOf(false) }
    val lastRows = remember { intArrayOf(ui.rows.size) }
    run {
        val n = ui.rows.size
        // A send arrives as the owner's line plus a live thought; anything else arriving into an empty page is a reopen.
        val live = (ui.rows.lastOrNull() as? Row.Thought)?.endedAt == null && ui.rows.lastOrNull() is Row.Thought
        if (n == 0) reopened[0] = false else if (lastRows[0] == 0 && !live) reopened[0] = true
        lastRows[0] = n
    }
    // Photo thumbnails are display-only (the M1 planner never sees them), kept by the id of the row they went with.
    val pics = remember { mutableStateMapOf<Long, List<androidx.compose.ui.graphics.ImageBitmap>>() }
    // A new conversation starts its row ids again, so old thumbnails must not carry over.
    LaunchedEffect(ui.started) { if (!ui.started) pics.clear() }
    val backdrop = rememberLayerBackdrop()
    // The light alone, for glass cards inside the conversation (they cannot sample the layer they are drawn in).
    val ground = rememberLayerBackdrop()
    val density = LocalDensity.current
    // D9: the drawer translates this whole page with a graphicsLayer, and root coordinates carry that translation,
    // so an anchor measured while the drawer was open landed the picture off to the right after it closed. The
    // anchors are kept raw and re-expressed against this page's own origin (see [pageLocal]).
    var homeRaw by remember { mutableStateOf(Offset.Unspecified) }
    var topRaw by remember { mutableStateOf(Offset.Unspecified) }
    var originRaw by remember { mutableStateOf(Offset.Unspecified) }
    val homePlace = pageLocal(homeRaw, originRaw)
    val topPlace = pageLocal(topRaw, originRaw)
    var barBottom by remember { mutableFloatStateOf(0f) }
    var composerH by remember { mutableIntStateOf(0) }
    var noticeH by remember { mutableIntStateOf(0) }
    // The notice's own height even when it does not push the conversation down: the live window stays below it.
    var issueH by remember { mutableIntStateOf(0) }
    // UIAUDIT P1-1: a rotation or a process restore keeps what the owner was typing.
    var draft by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialDraft) }
    /** A run mode for the next send only (long press on Send); null uses the stored setting. */
    var runOverride by remember { mutableStateOf<dev.pocketagent.agent.RunMode?>(null) }
    val attachments = remember { mutableStateListOf<Attachment>() }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // Words or media shared from another app land in the draft/attachments, and the field takes focus.
    val shared by dev.pocketagent.appui.SharedIn.pending.collectAsState()
    val sharedAtts by dev.pocketagent.appui.SharedIn.pendingAttachments.collectAsState()
    LaunchedEffect(shared, sharedAtts) {
        val s = shared
        if (s != null) {
            draft = dev.pocketagent.appui.SharedIn.merge(draft, s)
            dev.pocketagent.appui.SharedIn.pending.value = null
        }
        if (sharedAtts.isNotEmpty()) {
            val incoming = dev.pocketagent.appui.SharedIn.consumeAttachments()
            val room = (6 - attachments.size).coerceAtLeast(0)
            if (room > 0) {
                val loaded = incoming.take(room).mapNotNull { sa -> readAttachment(ctx, sa.uri, sa.mimeType) }
                if (loaded.isNotEmpty()) attachments.addAll(loaded)
            }
        }
    }
    val names = LocalNames.current
    var renameAsk by remember { mutableIntStateOf(0) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val renamePrefix = stringResource(R.string.rename_prefix)
    // U11: opening home must not auto-focus the composer or pop the soft keyboard on ROMs that focus the first field.
    LaunchedEffect(Unit) {
        if (home && draft.isBlank() && shared == null) {
            runCatching { focusManager.clearFocus(force = true) }
            keyboard?.hide()
        }
    }
    LaunchedEffect(renameAsk) { if (renameAsk > 0) { draft = renamePrefix; kotlinx.coroutines.delay(60); runCatching { focus.requestFocus() } } } // clock: focus after the field exists
    // Walkthrough 11-21: after a task the owner comes back to read its result, and the field still focused from the
    // send brought the keyboard up over it. Leaving with nothing typed lets the field go; a half-typed line keeps it.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { if (draft.isBlank()) runCatching { focusManager.clearFocus() } }
    val feel = rememberFeel()
    val reduce = rememberReducedMotion()
    val reduceNow by rememberUpdatedState(reduce)
    val zh = lang.startsWith("zh")
    // What you feel: an answer arriving, a task needing your yes (once), a task done.
    // Spec MO4/MO5/MO11: a soft tick for new lines only while a task runs; ordinary chat and the approval card arriving are silent.
    LaunchedEffect(ui.rows.size) { if (ui.busy && ui.rows.lastOrNull() is Row.Assistant && ui.rows.size > 1) feel.received() }
    LaunchedEffect(ui.mood) { if (ui.mood == Mood.Done) feel.done() }
    // The cat's answer to a poke: a wave for a while, hearts for five quick pokes, sleepy eyes while held.
    var pokeFace by remember { mutableStateOf<MascotState?>(null) }
    var hearts by remember { mutableIntStateOf(0) }
    var pokes by remember { mutableIntStateOf(0) }
    // A one-shot face ends when its clip does (onFinished below); a looping face (the nap) and a still picture under
    // reduced motion never finish, so they end after a while. The long wait is only a safety net.
    LaunchedEffect(pokes) { if (pokes > 0) { kotlinx.coroutines.delay(if (reduce || pokeFace?.once != true) 2200 else 12_000); pokeFace = null } } // clock: a face's lifetime
    // The cat's answer to a joke outlives the send that carries the joke to the model.
    var eggFace by remember { mutableStateOf<MascotState?>(null) }
    LaunchedEffect(ui.busy) { if (ui.busy && pokeFace != eggFace) pokeFace = null }
    val store = remember { ShortcutStore(ctx.applicationContext) }
    val shortcutPrefs = remember { ShortcutPrefs(ctx.applicationContext) }
    // AUDIT-G: the settings page writes these; the version below is bumped there too, so the pills follow.
    var shortcutCfg by remember { mutableStateOf(shortcutPrefs.snapshot()) }
    var shortcutsVersion by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<Shortcut?>(null) }
    var pendingTemplate by remember { mutableStateOf<String?>(null) }
    var forgottenUndoKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(forgottenUndoKey) {
        if (forgottenUndoKey != null) {
            kotlinx.coroutines.delay(5000) // clock: 5s undo shortcut timeout
            forgottenUndoKey = null
        }
    }
    val appearance = remember(ctx) { AppearancePrefs(ctx.applicationContext) }
    var avatarDp by remember(appearance) { mutableIntStateOf(appearance.avatar.dp) }
    androidx.compose.runtime.DisposableEffect(ctx) {
        val prefs = ctx.applicationContext.getSharedPreferences(AppearancePrefs.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            avatarDp = appearance.avatar.dp
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val stallState by session.stallState.collectAsState()
    // AUDIT-H #2: what "Reply" is answering, and which bubble is briefly lit after jumping to it.
    var replyTo by remember { mutableStateOf<Pair<Long, String>?>(null) }
    var litRow by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(litRow) { if (litRow != null) { kotlinx.coroutines.delay(900); litRow = null } } // clock: how long a row stays lit
    // A different conversation has no reply in flight.
    LaunchedEffect(session) { replyTo = null; litRow = null }
    // What the page itself has to say (a call that could not start); the session's own notices come from [session].
    var pageNotice by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf(false) }
    val notices by session.notices.collectAsState()
    // Read-aloud stops when the chat leaves the screen or the app goes to the background (closeout review).
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val watch = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) ReadAloud.stop() }
        lifecycleOwner.lifecycle.addObserver(watch)
        onDispose { lifecycleOwner.lifecycle.removeObserver(watch); ReadAloud.stop() }
    }
    val degrade by session.degrade.collectAsState()
    // A question needs the room the keyboard takes.
    LaunchedEffect(degrade?.asksMain) { if (degrade?.asksMain == true) runCatching { focusManager.clearFocus() } }
    val jump = remember { mutableStateOf<Jump?>(null) }
    // VOICE-UI2 #1/#2: voice input (dictates into the draft) and the spoken conversation are two features with
    // two entries. Each is created here, and MicOwner is the single owner of the microphone between them.
    LaunchedEffect(Unit) { shortcutCfg = shortcutPrefs.snapshot() }
    val voiceScope = rememberCoroutineScope()
    var voiceBarOpen by remember { mutableStateOf(false) }
    // VOICE-WIRE: the call is a CallSession held outside the page (it runs in a foreground service and must survive
    // a rotation or the home screen). It owns the order — lease, permission, service, controller — and every exit
    // lands on its one idempotent end(); the page only draws it.
    val call = remember(session) { dev.pocketagent.appui.voice.CallHolder.get(ctx.applicationContext, session) }
    val callController by call.controller.collectAsState()
    fun endCall() { call.end() }
    val callMicAsk = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) call.start() else pageNotice = ctx.getString(R.string.voice_call_no_mic) }
    val callRefusal by dev.pocketagent.appui.voice.CallHolder.refusal.collectAsState()
    LaunchedEffect(callRefusal) {
        val r = callRefusal ?: return@LaunchedEffect
        dev.pocketagent.appui.voice.CallHolder.consumeRefusal()
        when (r) {
            // The entry is disabled while the bar holds the microphone, and a second tap is harmless: nothing to say.
            dev.pocketagent.appui.voice.CallSession.Refusal.MicrophoneBusy, dev.pocketagent.appui.voice.CallSession.Refusal.AlreadyRunning -> Unit
            dev.pocketagent.appui.voice.CallSession.Refusal.NoPermission -> pageNotice = ctx.getString(R.string.voice_call_no_mic)
            else -> pageNotice = ctx.getString(R.string.voice_call_failed)
        }
    }
    // M13: every cat moment goes through one policy — its own interval, a 30 s global cooldown, nothing while a task
    // runs, waits for the owner or a call is on, the owner's switch — so a joke never lands on top of real work.
    val delight = remember { dev.pocketagent.appui.mascot.DelightPrefs(dev.pocketagent.secrets.PrefsKeyValueStore(
        ctx.applicationContext.getSharedPreferences(dev.pocketagent.appui.mascot.DelightPrefs.PREFS, android.content.Context.MODE_PRIVATE))) }
    val delightSession = remember { java.util.UUID.randomUUID().toString() }
    val delightLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    fun delightFor(trigger: dev.pocketagent.appui.mascot.DelightTrigger): dev.pocketagent.appui.mascot.Delight? = delight.decide(
        dev.pocketagent.appui.mascot.DelightEvent(trigger),
        dev.pocketagent.appui.mascot.DelightGates(
            foreground = delightLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED),
            taskRunning = session.state.value.busy, waitingForOwner = session.state.value.waiting != null, inCall = callController != null,
            reduceMotion = reduce,
            lowBattery = ctx.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true,
            sessionId = delightSession,
        ),
        System.currentTimeMillis(),
    )
    // A whole-sentence joke ("喵", "are you a cat?"): the cat's face and motion answer at once, its line goes to the
    // screen reader, and the sentence is sent like any other so that what is said back is the model's own.
    val delightView = androidx.compose.ui.platform.LocalView.current
    fun playEgg(said: String) {
        val look = dev.pocketagent.appui.mascot.MascotLook.character
        val match = dev.pocketagent.appui.mascot.DelightMatcher.match(said) ?: return
        val face = if (match == dev.pocketagent.appui.mascot.DelightMatch.HeadPat) MascotState.Wave else delightFor(when (match) {
            dev.pocketagent.appui.mascot.DelightMatch.Meow -> dev.pocketagent.appui.mascot.DelightTrigger.Meow
            dev.pocketagent.appui.mascot.DelightMatch.CatQuestion -> dev.pocketagent.appui.mascot.DelightTrigger.CatQuestion
            dev.pocketagent.appui.mascot.DelightMatch.HighFive -> dev.pocketagent.appui.mascot.DelightTrigger.HighFive
            else -> dev.pocketagent.appui.mascot.DelightTrigger.Goodnight
        })?.mascotState ?: return
        easterEgg(said, zh, look)?.let { delightView.announceForAccessibility(it) }
        eggFace = face; pokeFace = face; pokes++
    }
    // M13: an indirect moment (setup finished, a name saved, the first live view, a look tried on) is the cat's face and
    // motion only — no new bubble in the room. Its line goes to the screen reader, the one place words help here.
    val delightScope = androidx.compose.runtime.rememberCoroutineScope()
    fun playDelight(trigger: dev.pocketagent.appui.mascot.DelightTrigger) {
        val d = delightFor(trigger) ?: return
        pokeFace = d.mascotState; pokes++
        d.text?.let { delightView.announceForAccessibility(ctx.getString(it.resourceFor(dev.pocketagent.appui.mascot.MascotLook.character))) }
        // The first live view picks the phone up, then uses it.
        if (trigger == dev.pocketagent.appui.mascot.DelightTrigger.FirstLiveFrame && !d.still) {
            val occurrence = pokes
            delightScope.launch {
                delay(250) // clock: which picture plays, not motion
                if (pokes == occurrence && pokeFace == d.mascotState && !session.state.value.busy && !reduceNow &&
                    delight.enabled && delightLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                ) {
                    pokeFace = MascotState.PhoneUse
                }
            }
        }
    }
    var ownerCompleted by remember(session) { mutableStateOf(ui.ownerCompletedTaskId) }
    LaunchedEffect(ui.ownerCompletedTaskId) {
        val finished = ui.ownerCompletedTaskId
        if (finished != null && finished != ownerCompleted) {
            playDelight(dev.pocketagent.appui.mascot.DelightTrigger.OwnerFinished)
        }
        ownerCompleted = finished
    }
    // A real save of the agent's name, from the settings page or a sentence (not the first read of it).
    var seenAgentName by remember { mutableStateOf(names.agent) }
    LaunchedEffect(names.agent) {
        if (names.agent != seenAgentName) { seenAgentName = names.agent; if (names.agent.isNotBlank()) playDelight(dev.pocketagent.appui.mascot.DelightTrigger.NameSaved) }
    }
    // The last thing blocking a task got fixed while the owner watched.
    val setupBlocked = blocking(missing).isNotEmpty()
    var wasBlocked by remember { mutableStateOf(setupBlocked) }
    LaunchedEffect(setupBlocked) { if (wasBlocked && !setupBlocked) playDelight(dev.pocketagent.appui.mascot.DelightTrigger.SetupDone); wasBlocked = setupBlocked }
    // One send path for the button and for the bar's "stop and send", so the two can never drift apart.
    var conversation by remember { mutableStateOf<Any>(session) }
    LaunchedEffect(ui.started, ui.rows.size) { if (ui.rows.isEmpty()) conversation = session }
    var preparingAttachments by remember { mutableStateOf(false) }
    var attachmentProblem by remember { mutableStateOf(false) }
    fun sendNow() {
        if (preparingAttachments) return
        feel.sent()
        // Spent by this send, whichever branch takes it.
        val runOnce = runOverride; runOverride = null
        if (draft.isNotBlank() || attachments.isNotEmpty()) {
            // Sending without answering the name question is an answer: it is not asked again.
            if (!names.asked) names.skip()
            if (attachments.isEmpty()) playEgg(draft.trim())
            store.record(draft); shortcutsVersion++
            val quoted = replyTo
            val text = draft.trim()
            val selected = attachments.toList()
            fun dispatch(outgoing: List<dev.pocketagent.agent.OutgoingAttachment>) {
                val before = session.state.value.rows.size
                session.send(text, dev.pocketagent.agent.RunOptions(runOnce, outgoing))
                val row = sentUserRow(session.state.value.rows, before)
                if (row != null && row.photos.isEmpty()) {
                    val thumbs = selected.mapNotNull { it.thumb.takeIf { _ -> it.kind == Attachment.Kind.Photo } }
                    if (thumbs.isNotEmpty()) pics[row.id] = thumbs
                }
                if (quoted != null && row != null) {
                    session.quoteLast(Quote(quoted.first, quoted.second.lines().first().take(80)))
                    if (replyTo == quoted) replyTo = null
                }
                if (draft.trim() == text) draft = ""
                attachments.removeAll(selected.toSet())
            }
            if (selected.isEmpty()) {
                dispatch(emptyList())
            } else {
                val selectedConversation = conversation
                val firstRow = session.state.value.rows.firstOrNull()
                preparingAttachments = true
                attachmentProblem = false
                ownerScope.launch {
                    try {
                        val outgoing = prepareOutgoingAttachments(ctx, selected)
                        if (conversation != selectedConversation || session.state.value.rows.firstOrNull() != firstRow) return@launch
                        if (outgoing == null) attachmentProblem = true else dispatch(outgoing)
                    } finally {
                        preparingAttachments = false
                    }
                }
            }
        }
    }
    // VOICE-UI2-FIX1 #8: dictation is bound to the conversation it began in. A new chat or a restored one changes
    // this, and a take that finishes afterwards is dropped instead of being sent into a different conversation.
    val voiceBar = remember {
        VoiceBar(
            context = ctx.applicationContext,
            scope = voiceScope,
            recorderFactory = { dev.pocketagent.voice.AudioRecordRecorder() },
            engine = { pcm -> dev.pocketagent.voice.VoiceInput(ctx.applicationContext).transcribe(pcm).text },
            // FIX1 #6: the bar hands over the final text once; merge here and assign — merging again would give
            // "hello hello world".
            onWords = { words, sendNow ->
                draft = mergeDraft(draft, words)
                // FIX1 #7: Stop-and-Send arrives while the session may have become busy. Sending would be refused
                // and the transcript lost, so keep the merged draft (and the attachments) for a second press.
                if (sendNow && (canQueue || !session.state.value.busy)) sendNow()
            },
            currentDraft = { draft },
            canSend = { canQueue || !session.state.value.busy },
            conversation = { conversation },
        )
    }
    // The runtime microphone prompt (FIX1 #3). A grant starts the take the tap asked for; a refusal is reported by
    // the bar itself when it is pressed again, with the Settings route only when Android will not prompt again.
    val micAsk = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) voiceBar.startGranted() else voiceBar.denyReported() }
    fun beginTake() {
        voiceBarOpen = true
        // FIX1 #3: ask Android first; only a real refusal (or a revoked grant) reaches the bar's own failure, and
        // only that one points at the system settings.
        if (voiceBar.startNeedsPermission()) micAsk.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    // AUDIT-H #5: where the audio goes, asked once.
    val voiceSettings = remember { dev.pocketagent.voice.VoiceSettings(dev.pocketagent.secrets.PrefsKeyValueStore(ctx.applicationContext.getSharedPreferences(dev.pocketagent.voice.VoiceSettings.PREFS, android.content.Context.MODE_PRIVATE))) }
    var asciiVoiceUi by remember(ctx) { mutableStateOf(VoiceUiStylePref.isAsciiInlineEnabled(ctx)) }
    var voiceWaveVariant by remember(ctx) { mutableStateOf(VoiceUiStylePref.waveVariant(ctx)) }
    DisposableEffect(ctx) {
        val vPrefs = ctx.applicationContext.getSharedPreferences(dev.pocketagent.voice.VoiceSettings.PREFS, android.content.Context.MODE_PRIVATE)
        val vListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == VoiceUiStylePref.KEY_ASCII_INLINE) {
                asciiVoiceUi = VoiceUiStylePref.isAsciiInlineEnabled(ctx)
            }
            if (key == null || key == VoiceUiStylePref.KEY_WAVE_VARIANT) {
                voiceWaveVariant = VoiceUiStylePref.waveVariant(ctx)
            }
        }
        vPrefs.registerOnSharedPreferenceChangeListener(vListener)
        onDispose { vPrefs.unregisterOnSharedPreferenceChangeListener(vListener) }
    }
    val liveCall = callController
    val callStartedAtMs = remember(liveCall) { System.currentTimeMillis() }
    val activeAudioRoute by call.audioRoute.collectAsState()
    val availableRoutes by call.availableAudioRoutes.collectAsState()
    val activeCallState: CallUi? = if (liveCall != null) {
        val st by liveCall.state.collectAsState()
        st
    } else null
    val activeCallMuted: Boolean = if (liveCall != null) {
        val mf = (liveCall as? FakeCallController)?.muted ?: (liveCall as? dev.pocketagent.appui.voice.RealCallController)?.muted
        val mv by (mf?.collectAsState() ?: remember { mutableStateOf(false) })
        mv
    } else false
    val inlineCallBinding: InlineVoiceCallBinding? = if (asciiVoiceUi && liveCall != null && activeCallState != null) {
        remember(liveCall, activeCallState, activeCallMuted, callStartedAtMs, activeAudioRoute, availableRoutes) {
            InlineVoiceCallBinding(
                state = activeCallState,
                level = { liveCall.level() },
                muted = activeCallMuted,
                startedAtMs = callStartedAtMs,
                audioRoute = activeAudioRoute,
                availableRoutes = availableRoutes,
                onToggleMute = { liveCall.mute() },
                onEnd = { endCall() },
                onRetryOrResume = {
                    (liveCall as? dev.pocketagent.appui.voice.RealCallController)?.resumeNextTurn() ?: liveCall.retry()
                },
                onBargeIn = { liveCall.bargeIn() },
                onSelectAudioRoute = { route -> call.setAudioRoute(route) },
            )
        }
    } else null
    val cloudNotice = remember { CloudNoticePrefs(ctx.applicationContext) }
    var cloudAsking by remember { mutableStateOf(false) }
    // FIX1 #2/#5: leaving, rotating or going to the background ends capture and the call, and releases the lease
    // directly and idempotently — never through a collector that is cancelled with the page.
    val voiceHold = remember(ctx, voiceScope) { VoiceHoldController(ctx.applicationContext, voiceScope) }
    LaunchedEffect(voiceHold.active) {
        if (voiceHold.active) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, voiceHold) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            // The bar dictates into a field that is no longer on screen, so it stops. The call does not: it is a
            // foreground service with its own notification, which is the way back and the way to end it.
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                voiceBar.abandon()
                voiceHold.cancel()
            }
        }
        lifecycle.addObserver(obs)
        onDispose {
            lifecycle.removeObserver(obs)
            // Dispose runs on rotation as well as on leaving; both must leave the microphone free.
            voiceBar.abandon()
            voiceHold.cancel()
            // A rotation keeps the call (the next page binds to the same one); leaving the app for good ends it.
            if (ctx.findActivity()?.isFinishing == true) call.end()
        }
    }
    // Kept as State, not unwrapped here: every use below reads them inside a draw or placement lambda, so the
    // flight and the pill fade never recompose this page. Only the two crossings that change what is composed
    // (are the pills there yet) are read while composing, through a derived flag.
    // AUDIT C9: with the keyboard up on home the greeting gives way (the picture takes its seat in the bar, as when
    // a chat starts) and the pills stay over the field, where a tap fills the draft. Derived, so the keyboard's own
    // slide does not recompose the page every frame.
    val simulatedIme = LocalSimulatedImeBottom.current
    val ime = WindowInsets.ime.union(WindowInsets(bottom = simulatedIme))
    val bottomStackInsets = WindowInsets.navigationBars.add(WindowInsets(bottom = FIELD_LIFT)).union(ime)
    val imeUp by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val flight = animateFloatAsState(if (home && !imeUp) 0f else 1f, if (reduce) snap() else HomeMotion.flight(), label = "flight")
    // feel: the pills come back once the picture is nearly home, and leave the moment a chat starts. Gated on the
    // flight's position (D6: nothing is queued, so toggling home and chat never stacks a wait), moved by a spring.
    var pillsWanted by remember { mutableStateOf(home) }
    LaunchedEffect(home, imeUp) {
        androidx.compose.runtime.snapshotFlow { HomeMotion.pillsWanted(home, imeUp, flight.value, pillsWanted) }.collect { pillsWanted = it }
    }
    val pills = animateFloatAsState(if (pillsWanted) 1f else 0f, if (reduce) snap() else HomeMotion.pills(), label = "pills")
    val capsuleWanted by remember(home) { derivedStateOf { HomeMotion.capsuleWanted(home, flight.value) } }
    val pillsShown by remember { derivedStateOf { pills.value > 0.01f } }
    val typedFade = animateFloatAsState(if (draft.isEmpty()) 1f else 0f, if (reduce) snap() else Physics.quick(), label = "pillsTyped")
    val pillsSeen = remember { derivedStateOf { pills.value * typedFade.value } }
    // The burst lives for 1.3 s and only while someone pokes the cat: a two-valued size keeps it out of the flight.
    val burstSide by remember { derivedStateOf { if (flight.value > .5f) HomeMotion.avatar else HomeMotion.homeAvatar } }
    val mood = ui.mood
    val working = mood == Mood.Working || mood == Mood.Thinking

    Box(Modifier.fillMaxSize()) {
        // The page's own origin (D9): read together with the anchors, so the drawer's translation cancels out.
        Box(Modifier.onGloballyPositioned { originRaw = it.positionInRoot() })
        // Everything glass may sample: the light and the conversation. Glass controls are siblings of this layer.
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            Box(Modifier.fillMaxSize().layerBackdrop(ground)) { HomeBackdrop(home = home, working = working, dark = t.dark) }
            // composerH is the bottom stack's own height; bottomStackInsets unions gesture bar + lift with IME so the last row clears both without double-padding.
            CompositionLocalProvider(LocalCardBackdrop provides ground, LocalLiveFrame provides liveFrame, LocalFix provides fix, LocalRunProgress provides ui.progress) { Conversation(ui, pics, jump = jump, topPad = with(density) { (barBottom + noticeH).toDp() } + Space.s, bottomPad = with(density) { (composerH + bottomStackInsets.getBottom(density)).toDp() } + Space.l,
                onReply = { id, text -> replyTo = id to text },
                // F4: a projected question owns its bubble; the session's own question card stays as the fallback.
                modelQuestion = waitingOwner?.takeIf { it.modelQuestion && projected?.question == null },
                onChoice = session::answerOwner,
                taskRuns = runCards.orEmpty(),
                runQuestion = projected?.question,
                runQuestionEnabled = projected?.question?.let {
                    runProjection != null && TaskRunProjection.answerable(projected, it.requestId, runNow)
                } == true,
                onAskAgain = { id ->
                    val r = session.retryFrom(id)
                    if (r is dev.pocketagent.agent.RetryFrom.Refused) pageNotice = ctx.getString(when (r.reason) {
                        dev.pocketagent.agent.RetryRefusal.Running -> R.string.retry_refused_running
                        dev.pocketagent.agent.RetryRefusal.NotAnOwnerMessage -> R.string.retry_refused_not_owner
                        dev.pocketagent.agent.RetryRefusal.Blank -> R.string.retry_refused_blank
                    })
                },
                onEditAndResend = { text -> draft = text; runCatching { focus.requestFocus() } },
                onSaveAsShortcut = { text -> store.record(text); store.record(text); shortcutsVersion++ },
                stallState = stallState,
                onResumeRun = { runId -> session.resumeRun(runId) },
                canResume = { runId -> session.canResumeRun(runId) },
                onRestartTask = { tk -> val p = tk.title; if (p.isNotBlank()) session.send(p) },
                onRunAnswer = { answer ->
                    val q = projected?.question
                    if (q != null && runProjection != null) {
                        runProjection.respond(TaskRunCommand.Answer(RunRequestKey(projected.runId, q.requestId), answer))
                    }
                },
            ) }
        }

        // Home page: greeting under the picture, pills over the message field.
        val rise = if (homePlace.isSpecified && topPlace.isSpecified) homePlace.y - topPlace.y else 0f
        HomeHeroLayer(
            home = home,
            barBottom = barBottom,
            noticeH = noticeH,
            composerH = composerH,
            rise = rise,
            reopened = reopened[0],
            reduce = reduce,
            flight = flight,
            // Release walk 11-29: suggestions fade once the owner types (as ChatGPT), so a two-line draft never shows
            // them squeezed under the ready card. Only their look changes: the layout (and the greeting) stays put.
            pills = pillsSeen,
            pillsShown = pillsShown,
            bottomStackInsets = bottomStackInsets,
            lang = lang,
            store = store,
            shortcutsVersion = shortcutsVersion,
            shortcutCfg = shortcutCfg,
            backdrop = backdrop,
            editing = editing != null,
            onHomeAnchor = { homeRaw = it },
            onPickShortcut = { picked ->
                if (typedFade.value > 0.5f) {
                    if (ShortcutTemplate.hasSlots(picked)) pendingTemplate = picked
                    else {
                        draft = mergeDraft(draft, picked)
                        runCatching { focus.requestFocus() }
                    }
                }
            },
            onShortcutAction = { s, edit ->
                if (edit) editing = s
                else {
                    store.forget(s.key)
                    shortcutsVersion++
                    forgottenUndoKey = s.key
                }
            },
        )

        // The status card's words: what it is doing, the model, how sending is approved.
        val ctxStatus = androidx.compose.ui.platform.LocalContext.current
        val statusWord = stringResource(when (mood) { Mood.Thinking, Mood.Working -> R.string.status_working; Mood.Waiting -> R.string.status_waiting; else -> if (blocking(missing).isNotEmpty()) R.string.status_not_ready else R.string.status_ready })
        val statusColor = when (mood) { Mood.Thinking, Mood.Working -> t.blue; Mood.Waiting -> t.amber; else -> if (blocking(missing).isNotEmpty()) t.amber else t.green }
        val statusSub = "${remember(missing) { ModelHub.of(ctxStatus).state.value.roles.main?.modelId.orEmpty() }} · ${stringResource(R.string.approval_every)}"
        TopBar(home, capsuleWanted, ui.busy, backdrop, onNew = { ReadAloud.stop(); onNew(); draft = "" }, onRename = { renameAsk++ },
            topPlace = { topRaw = it }, bottom = { barBottom = it }, onMenu = onMenu, status = Triple(statusWord, statusColor, statusSub),
            onLook = { playDelight(dev.pocketagent.appui.mascot.DelightTrigger.OutfitTry) })
        // VD-UI-ALIGN v1 A: on the home page the three things VD needs show as one ready card; in a conversation
        // the one-line notice keeps asking for whatever blocks a task.
        // F9: not drawn until the bar has been measured — on the first frame barBottom is 0 and the card sat under the
        // status bar for one frame before jumping down. It is still laid out, so its height is known by then.
        val seated = Modifier.graphicsLayer { alpha = if (barBottom > 0f) 1f else 0f }
        if (readyShown && !(home && imeUp)) ReadyCard(missing, fix, seated.padding(top = with(density) { barBottom.toDp() } + 4.dp).onGloballyPositioned { noticeH = it.size.height; issueH = it.size.height })
        // Gemini UI P0-1: in a conversation the notice hung under the bar as an opaque strip and cut the reply
        // scrolling behind it (a table sliced in half). It now sits in the bottom stack, over the field, with the
        // other strips; the list's bottom padding already follows that stack's height.
        if (!readyShown && (noticeH != 0 || issueH != 0)) { noticeH = 0; issueH = 0 }

        // The one picture of the agent: over the greeting at 80, in the bar at 56; one view all the way.
        // Laid out at its largest and scaled while drawing: the flight reads `flight` inside offset{} and
        // graphicsLayer{}, so the page (and the mascot's frame lookup) is composed once, not once per frame.
        if (homePlace.isSpecified && topPlace.isSpecified) {
            val big = avatarDp.dp
            val half = with(density) { big.toPx() / 2f }
            val from = homePlace
            val to = topPlace
            // A mood's one-shot (success, fail) plays once and then she idles: held, its last frame is a frozen picture.
            var moodPlayed by remember(mood) { mutableStateOf(false) }
            val moodFace = mood.mascot().let { if (it.once && moodPlayed) MascotState.Idle else it }
            // Device walk 11-28: with the keyboard up on the home page the greeting it sits over is under the keyboard,
            // so its anchor rose into the bar and the picture sat on the ready card. It steps aside until the keyboard goes.
            // UIAUDIT P0-2: it either flies or fades, never both. On the home page with the keyboard up it fades where it
            // is (picFlight stays home); everywhere else it flies exactly as the page's flight does. The page's derived
            // imeUp, so the keyboard's slide does not recompose this every frame.
            val heroAway by androidx.compose.animation.core.animateFloatAsState(if (home && imeUp) 0f else 1f, Physics.quick(), label = "heroAway")
            val picFlight = animateFloatAsState(if (home) 0f else 1f, if (reduce) snap() else HomeMotion.flight(), label = "picFlight")
            PocketPicture(pokeFace ?: moodFace, big, onFinished = { pokeFace = null; moodPlayed = true },
                modifier = Modifier
                    .graphicsLayer { alpha = heroAway }
                    .offset {
                        val k = picFlight.value
                        IntOffset((lerp(from.x, to.x, k) - half).roundToInt(), (lerp(from.y, to.y, k) - half).roundToInt())
                    }
                    .graphicsLayer {
                        val s = lerp(big.value, HomeMotion.avatar.value, picFlight.value) / big.value
                        scaleX = s; scaleY = s
                    }
                    // UIREVIEW a2: a faded-out cat (home, keyboard up) is not there to be poked.
                    .then(if (home && imeUp) Modifier else Modifier.pokeable(feel, reduce) { p ->
                        pokes++
                        when (p) {
                            Poke.Tap -> if (!working) pokeFace = MascotState.Tap
                            // Hearts and the nap are the cat's moments: the policy decides; otherwise it is an ordinary wave.
                            Poke.Burst -> delightFor(dev.pocketagent.appui.mascot.DelightTrigger.AvatarDoubleTap)
                                ?.let { hearts++; pokeFace = it.mascotState } ?: run { if (!working) pokeFace = MascotState.Wave }
                            Poke.Hold -> delightFor(dev.pocketagent.appui.mascot.DelightTrigger.AvatarHold)
                                ?.let { pokeFace = it.mascotState } ?: run { if (!working) pokeFace = MascotState.Wave }
                        }
                    }))
            HeartBurst(hearts, burstSide, Modifier.offset {
                val k = picFlight.value
                val h = with(density) { (burstSide * 2.4f).toPx() / 2f }
                IntOffset((lerp(from.x, to.x, k) - h).roundToInt(), (lerp(from.y, to.y, k) - h).roundToInt())
            })
        }

        // AUDIT C2 + IME union: sits FIELD_LIFT above the gesture bar at rest, and flush above the keyboard when IME opens (no double gap).
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(bottomStackInsets)
                .onGloballyPositioned { composerH = it.size.height }
                // The mic must keep receiving the drag until release, even while the panel covers the composer.
                .graphicsLayer { alpha = if (voiceHold.active) 0f else 1f },
        ) {
            // The card keeps what it showed while it leaves (ui.waiting is already null by then).
            val inlineConfirmWaiting = (activeCallState as? CallUi.Confirm)?.approve?.takeIf { asciiVoiceUi && liveCall != null }
            val effectiveWaiting: Waiting? = ui.waiting ?: inlineConfirmWaiting
            var shownWaiting by remember { mutableStateOf<Waiting?>(null) }
            if (effectiveWaiting != null) shownWaiting = effectiveWaiting
            AnimatedVisibility(
                effectiveWaiting != null,
                enter = expandVertically(Physics.fold(), expandFrom = Alignment.Bottom) + fadeIn(Physics.quick()),
                exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Bottom) + fadeOut(Physics.quick()),
            ) {
                CompositionLocalProvider(LocalCardBackdrop provides backdrop) {
                    when (val w = shownWaiting) {
                        is Waiting.Approve -> ApprovalCard(
                            w,
                            deny = {
                                if (asciiVoiceUi && liveCall != null && (activeCallState as? CallUi.Confirm)?.approve?.requestId == w.requestId) {
                                    liveCall.deny()
                                } else if ((session.state.value.waiting as? Waiting.Approve)?.requestId == w.requestId) {
                                    session.deny()
                                }
                            },
                            allow = {
                                if (asciiVoiceUi && liveCall != null && (activeCallState as? CallUi.Confirm)?.approve?.requestId == w.requestId) {
                                    liveCall.allow()
                                } else if ((session.state.value.waiting as? Waiting.Approve)?.requestId == w.requestId) {
                                    session.allow()
                                }
                            },
                            enabled = w.requestId == (effectiveWaiting as? Waiting.Approve)?.requestId,
                        )
                        Waiting.Handoff -> HandoffCard(session::dismissHandoff)
                        null -> {}
                    }
                }
            }
            // AUDIT-H #2: what the next send answers. It is a strip above the field, so the field keeps its place.
            // F4: an approval is its own card, above the owner strip, and it is a decision — not a question.
            // UIAUDIT P0-8: the card folds in and out with the stack and keeps its words (not its buttons) while leaving.
            var lastAsked by remember { mutableStateOf(projected) }
            if (projected?.approval != null) lastAsked = projected
            AnimatedVisibility(projected?.approval != null && runProjection != null,
                enter = expandVertically(Physics.fold(), expandFrom = Alignment.Bottom) + fadeIn(Physics.quick()),
                exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Bottom) + fadeOut(Physics.quick())) {
                val shownRun = lastAsked ?: return@AnimatedVisibility
                val approval = shownRun.approval ?: return@AnimatedVisibility
                val key = RunRequestKey(shownRun.runId, approval.requestId)
                val live = projected?.approval?.requestId == approval.requestId && TaskRunProjection.decidable(shownRun, approval.requestId, runNow)
                androidx.compose.runtime.key(key) {
                    ApprovalAskCard(
                        approval = approval,
                        live = live,
                        now = runNow,
                        onDecide = { allow -> runProjection?.respond(TaskRunCommand.Decide(key, allow)) },
                        onCancel = { runProjection?.respond(TaskRunCommand.Cancel(shownRun.runId)) },
                    )
                }
            }
            OwnerCard(waitingOwner?.takeUnless { it.modelQuestion }, handedOver,
                onTakeOver = { offMain { if (session.takeOver()) handedOver = true } },
                onHandled = { offMain { session.ownerHandled() } },
                onFinished = { offMain { session.ownerFinished() } },
                onSkip = { offMain { session.ownerSkipped() } },
                onCancel = { session.stop() },
                onOpenLive = { viewerOpen = true })
            DegradeCard(degrade, onAnswer = { yes -> session.answerDegrade(yes) }, onPair = { fix(Need.Pairing) })
            val undoMemory: (() -> Unit)? = ui.memoryUndoRowId?.takeUnless { ui.busy }?.let { receiptId ->
                { ownerScope.launch { if (session.undoMemory(receiptId)) playDelight(dev.pocketagent.appui.mascot.DelightTrigger.MemoryUndo) }; Unit }
            }
            if (!readyShown) IssueNotice(missing, fix, Modifier.padding(bottom = Space.s))
            NoticeStrips(notices + listOfNotNull(pageNotice?.let { dev.pocketagent.agent.SessionNotice(PAGE_NOTICE, dev.pocketagent.agent.SessionNoticeKind.COMMAND_NOT_DELIVERED, it) }),
                onDismiss = { id -> if (id == PAGE_NOTICE) pageNotice = null else session.dismissNotice(id) },
                onPair = { fix(Need.Pairing) }, onModel = { fix(Need.Model) }, onUndoMemory = undoMemory,
                onReviewSends = { session.reviewUnconfirmedSends() })
            NameAsk(!names.asked && !ui.started, onTell = { naming = true }, onSkip = names::skip)
            QueueTray(queued, onCancel = { session.cancelQueued(it) }, onClear = session::clearQueue,
                onEdit = { q -> if (session.cancelQueued(q.id)) { draft = if (draft.isBlank()) q.text else draft + "\n" + q.text; runCatching { focus.requestFocus() } } })
            // Memory was kept with nothing said about it (its notice is gone): the way back still stands here.
            // UIAUDIT P0-8: both arrive and leave on the fold spring instead of jumping the field; the reply keeps its
            // last excerpt while it folds away.
            val undoShown = undoMemory != null && notices.none { it.kind == dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT }
            var lastUndo by remember { mutableStateOf<(() -> Unit)?>(null) }
            if (undoMemory != null) lastUndo = undoMemory
            AnimatedVisibility(undoShown, enter = expandVertically(Physics.fold()) + fadeIn(Physics.quick()), exit = shrinkVertically(Physics.fold()) + fadeOut(Physics.quick())) {
                lastUndo?.let { MemoryUndoPill(onClick = it) }
            }
            var lastReply by remember { mutableStateOf("") }
            replyTo?.let { lastReply = it.second }
            AnimatedVisibility(replyTo != null, enter = expandVertically(Physics.fold()) + fadeIn(Physics.quick()), exit = shrinkVertically(Physics.fold()) + fadeOut(Physics.quick())) {
                ReplyPreviewStrip(excerpt = lastReply, onCancel = { replyTo = null })
            }
            forgottenUndoKey?.let { undoKey ->
                Row(
                    Modifier.padding(horizontal = Space.l, vertical = 4.dp).fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.row)).background(t.card)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(stringResource(R.string.shortcut_forgotten_undo), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.footnote))
                    dev.pocketagent.appui.ui.kit.MiodoActionPill(
                        text = stringResource(R.string.shortcut_undo),
                        icon = Glyph.Retry,
                        tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Tinted,
                        onClick = {
                            store.unforget(undoKey)
                            shortcutsVersion++
                            forgottenUndoKey = null
                        },
                    )
                }
            }
            BottomStatusStrip(busy = ui.busy, screenActual = screenStatus.actual, jump = jump.value, attachmentProblem = attachmentProblem)
            CompositionLocalProvider(LocalVoiceHoldController provides voiceHold) {
                Composer(draft, { draft = it }, busy = ui.busy, canQueue = canQueue, backdrop = backdrop,
                    waiting = waitingOwner != null || ui.waiting != null || degrade?.asksMain == true,
                    hintOverride = waitingOwner?.takeIf { WaitingForOwner.Action.Answer in it.actions }?.let { stringResource(R.string.owner_answer_hint) },
                    attachments = attachments, onAttach = { attachments.addAll(it.take(6 - attachments.size)) }, onRemove = { attachments.remove(it) },
                    focus = focus, screenActual = screenStatus.actual, onPair = { fix(Need.Pairing) },
                    send = { sendNow() }, sendWith = { m -> runOverride = m; sendNow() },
                    onSteer = { text ->
                        if (session.steer(text)) {
                            feel.sent()
                            draft = ""
                        } else if (canQueue) {
                            sendNow()
                        }
                    },
                    onQueue = { _ -> sendNow() },
                    onVoiceHoldGesture = {
                        if (!voiceBarOpen) {
                            if (needsCloudNotice(voiceSettings, cloudNotice.answered)) cloudAsking = true
                            else beginTake()
                        }
                    },
                    stop = session::stop,
                    // The field's own microphone turns the field into the bar in place (VOICE-UI2 #1).
                    talk = {
                        if (!voiceBarOpen) {
                            // AUDIT-H #5: the first cloud take says where the audio goes — once, before it starts. The
                            // card's own buttons start the take (or switch to on-device first).
                            if (needsCloudNotice(voiceSettings, cloudNotice.answered)) cloudAsking = true
                            else beginTake()
                        }
                    },
                    voiceBar = voiceBar,
                    onVoiceCall = {
                        if (!dev.pocketagent.appui.voice.CallSession.hasPermission(ctx)) callMicAsk.launch(android.Manifest.permission.RECORD_AUDIO)
                        else call.start()
                    },
                    voiceCallBusy = if (dev.pocketagent.appui.voice.MicOwner.shared.current == dev.pocketagent.appui.voice.MicOwner.Feature.Bar) stringResource(R.string.voice_call_busy) else null,
                    useAsciiVoiceCard = asciiVoiceUi,
                    voiceWaveVariant = voiceWaveVariant,
                    inlineCall = inlineCallBinding,
                )
            }
            VoiceHoldOverlay(
                controller = voiceHold,
                onSend = { text ->
                    draft = text
                    sendNow()
                },
                onKeep = { text ->
                    draft = mergeDraft(draft, text)
                    runCatching { focus.requestFocus() }
                },
                onError = { msg -> if (msg.isNotBlank()) pageNotice = msg },
                variant = voiceWaveVariant,
            )
            if (onGalleryNext != null) {
                dev.pocketagent.appui.ui.kit.MiodoActionPill(
                    text = stringResource(R.string.gallery_next),
                    onClick = onGalleryNext,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Tinted,
                )
            }
        }
        if (naming) NamesCard(first = true, backdrop) { naming = false }
        // VOICE-UI2 #2: the spoken conversation is a full-page panel over the chat. Opening it releases the
        // keyboard (the field is not needed there) and the chat keeps its draft and scroll position underneath;
        // the system back gesture ends the call, exactly like the red button.
        // VD mode (tt 2026-11-18, VD-UI-ALIGN v1): the agent's screen floats over the conversation while a task is
        // on it — draggable, collapsible to a capsule, opened full screen with a tap. Not over the voice panel, which
        // shows its own.
        val liveTask = ui.rows.lastOrNull { it is dev.pocketagent.agent.Row.Task } as? dev.pocketagent.agent.Row.Task
        // A frame (each step's picture) or the video stream is enough: the window must not wait for one when the other is there.
        val liveOn = (liveFrame != null || liveStream != null) && liveTask != null &&
            (liveTask.state == dev.pocketagent.agent.TaskState.Running || liveTask.state == dev.pocketagent.agent.TaskState.NeedsYou)
        LaunchedEffect(liveOn) { if (!liveOn) viewerOpen = false }
        // M13: the first time the owner watched it work. Said when that task ends — never on top of the task.
        var watchedLive by remember { mutableStateOf(false) }
        LaunchedEffect(liveOn) { if (liveOn) watchedLive = true }
        LaunchedEffect(ui.busy, watchedLive) { if (!ui.busy && watchedLive) { watchedLive = false; playDelight(dev.pocketagent.appui.mascot.DelightTrigger.FirstLiveFrame) } }
        // The overlay was tapped from another app: open straight into the viewer.
        val openAsked by dev.pocketagent.appui.LiveRequests.open.collectAsState()
        LaunchedEffect(openAsked, liveOn) { if (openAsked) { if (liveOn) viewerOpen = true; dev.pocketagent.appui.LiveRequests.open.value = false } }
        val liveStatus = liveTask?.let { tk ->
            LiveStatus(
                step = (tk.steps.lastOrNull { it.state != dev.pocketagent.agent.StepState.Done } ?: tk.steps.lastOrNull())?.text,
                needsYou = tk.state == dev.pocketagent.agent.TaskState.NeedsYou || ui.waiting != null,
            )
        }
        if (liveOn && !viewerOpen && (callController == null || asciiVoiceUi) && liveStatus != null) FloatingLive(
            liveFrame, liveStream, liveStatus, onOpen = { viewerOpen = true },
            topInset = with(density) { (barBottom + if (missing.isEmpty()) 0 else issueH).toDp() } + 4.dp,
            bottomInset = with(density) { (composerH + bottomStackInsets.getBottom(density)).toDp() },
            compact = imeUp,
        )
        if (viewerOpen && liveStatus != null && liveTask != null) {
            BackHandler { viewerOpen = false }
            LiveViewer(liveFrame, liveStream, ui.progress?.app ?: liveTask.app, liveStatus, onClose = { viewerOpen = false },
                onStop = { session.stop(); viewerOpen = false }, onTakeOver = { offMain { if (session.takeOver()) handedOver = true }; viewerOpen = false },
                onReview = { viewerOpen = false })
        }
        if (cloudAsking) CloudNoticeCard(
            onContinue = { cloudNotice.answered = true; cloudAsking = false; beginTake() },
            onUseOnDevice = {
                runCatching { voiceSettings.mode = dev.pocketagent.voice.VoiceMode.OnDevice }
                cloudNotice.answered = true; cloudAsking = false; beginTake()
            },
            onCancel = { cloudAsking = false },
        )
        val live = liveCall
        var callMinimized by remember(live) { mutableStateOf(false) }
        if (!asciiVoiceUi && live != null && activeCallState != null) {
            if (callMinimized) {
                VoiceCallMinimizedBar(
                    state = activeCallState,
                    startedAtMs = callStartedAtMs,
                    muted = activeCallMuted,
                    onRestore = { callMinimized = false },
                    onToggleMute = { live.mute() },
                    onEnd = { endCall() },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = with(density) { (barBottom).toDp().coerceAtLeast(56.dp) }),
                )
            } else {
                BackHandler { callMinimized = true }
                VoiceCallPanel(
                    state = activeCallState,
                    level = { live.level() },
                    muted = activeCallMuted,
                    onMute = { live.mute() },
                    onEnd = { endCall() },
                    onAllow = { live.allow() },
                    onDeny = { live.deny() },
                    onRetry = { live.retry() },
                    modifier = Modifier.fillMaxSize(),
                    frame = if (liveOn) liveFrame else null,
                    stream = if (liveOn) liveStream else null,
                    onMinimize = { callMinimized = true },
                    audioRoute = activeAudioRoute,
                    availableRoutes = availableRoutes,
                    onSelectAudioRoute = { route -> call.setAudioRoute(route) },
                )
            }
        }
        val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
        val scopePrompt = ui.crossApp?.takeIf { it.state == CrossAppPrompt.State.AwaitingOwner }
        if (scopePrompt != null) key(scopePrompt.requestId) {
            LaunchedEffect(Unit) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
            CrossAppScopeDialog(
                scopePrompt,
                onApprove = { session.approveCrossApp(it) },
                onDecline = { session.denyCrossApp(it) },
            )
        }
        LaunchedEffect(callController, asciiVoiceUi) {
            val c = callController ?: return@LaunchedEffect
            c.state.collect {
                if (it is CallUi.Finished && (it.line.isBlank() || (asciiVoiceUi && it.line == "对话已结束。"))) {
                    endCall()
                }
            }
        }
        LaunchedEffect(live != null) {
            if (live != null) {
                // The call needs no field: clear focus and hide the keyboard *explicitly* (freeFocus alone leaves the
                // IME up at 2x font, where it covered the panel's own controls).
                runCatching { focusManager.clearFocus() }
                keyboard?.hide()
            }
        }
        // The bar releases the microphone when its phase closes (sent, deleted, or failed), so the call entry
        // becomes usable again without the page being recreated.
        LaunchedEffect(voiceBar.phase) { if (voiceBar.phase == null) voiceBarOpen = false }
        pendingTemplate?.let { tpl ->
            TaskFillDialog(
                template = tpl,
                onConfirm = { filled ->
                    pendingTemplate = null
                    draft = mergeDraft(draft, filled)
                    runCatching { focus.requestFocus() }
                },
                onFillAndSend = { filled ->
                    pendingTemplate = null
                    draft = filled
                    sendNow()
                },
                onDismiss = { pendingTemplate = null },
            )
        }
        editing?.let { s -> ShortcutEditor(s, (shortcuts(lang) + knownApps).distinctBy { it.pkg }, lang.startsWith("zh"), backdrop, onSave = { sentence, pkg -> store.edit(s.key, sentence, pkg); shortcutsVersion++ }, onClose = { editing = null }) }
    }
}

// TopBar & RoundGlassButton extracted to ChatTopBar.kt; Conversation/shownRows/sentUserRow extracted to ConversationList.kt;
// Jump/JumpToBottom extracted to ChatOverlays.kt; Bubble/Rising/Dropping extracted to MessageBubble.kt (F9 P1/P2).

/** The name in a reply to "what should I call you": "叫我 tt" / "我是tt" / "Call me tt" / "tt". Null when it reads like a request instead. */
/**
 * A shortcut tapped while something is already typed appends to it instead of replacing it (AUDIT
 * C7): the owner's draft is never silently thrown away. A blank draft simply becomes the sentence.
 */
internal fun mergeDraft(draft: String, picked: String): String {
    val existing = draft.trim()
    if (existing.isEmpty()) return picked
    if (existing.contains(picked)) return draft
    val separator = if (existing.last().isLetterOrDigit() || existing.last() == '。' || existing.last() == '.') " " else ""
    return draft.trimEnd() + separator + picked
}

/** The page's own notice among the session's, whose ids count up from one. */
private const val PAGE_NOTICE = -1L

/** Gap between the gesture bar and the field (tt 2026-11-18: a little higher than the first 12 dp). */
internal val FIELD_LIFT = Space.xxl

/** How the page saves the open conversation right away (a reply's quote), where the host has storage. */
val LocalSaveChat = androidx.compose.runtime.compositionLocalOf<(() -> Unit)?> { null }

/** The activity behind a Compose context, through any wrappers (a themed context is not the activity itself). */
private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
