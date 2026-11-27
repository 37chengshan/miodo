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
    var draft by remember { mutableStateOf(initialDraft) }
    /** A run mode for the next send only (long press on Send); null uses the stored setting. */
    var runOverride by remember { mutableStateOf<dev.pocketagent.agent.RunMode?>(null) }
    val attachments = remember { mutableStateListOf<Attachment>() }
    // Words shared from another app land in the field, after anything already typed, and the field takes focus.
    val shared by dev.pocketagent.appui.SharedIn.pending.collectAsState()
    LaunchedEffect(shared) {
        val s = shared ?: return@LaunchedEffect
        draft = dev.pocketagent.appui.SharedIn.merge(draft, s)
        dev.pocketagent.appui.SharedIn.pending.value = null
    }
    val names = LocalNames.current
    var renameAsk by remember { mutableIntStateOf(0) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val renamePrefix = stringResource(R.string.rename_prefix)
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
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val store = remember { ShortcutStore(ctx.applicationContext) }
    val shortcutPrefs = remember { ShortcutPrefs(ctx.applicationContext) }
    // AUDIT-G: the settings page writes these; the version below is bumped there too, so the pills follow.
    var shortcutCfg by remember { mutableStateOf(shortcutPrefs.snapshot()) }
    var shortcutsVersion by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<Shortcut?>(null) }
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
    val cloudNotice = remember { CloudNoticePrefs(ctx.applicationContext) }
    var cloudAsking by remember { mutableStateOf(false) }
    // FIX1 #2/#5: leaving, rotating or going to the background ends capture and the call, and releases the lease
    // directly and idempotently — never through a collector that is cancelled with the page.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            // The bar dictates into a field that is no longer on screen, so it stops. The call does not: it is a
            // foreground service with its own notification, which is the way back and the way to end it.
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) voiceBar.abandon()
        }
        lifecycle.addObserver(obs)
        onDispose {
            lifecycle.removeObserver(obs)
            // Dispose runs on rotation as well as on leaving; both must leave the microphone free.
            voiceBar.abandon()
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
    val ime = WindowInsets.ime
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
            // composerH is the field alone; under it sit the gesture bar and 12 dp (C2), so the last row clears both.
            CompositionLocalProvider(LocalCardBackdrop provides ground, LocalLiveFrame provides liveFrame, LocalFix provides fix, LocalRunProgress provides ui.progress) { Conversation(ui, pics, jump = jump, topPad = with(density) { (barBottom + noticeH).toDp() } + 8.dp, bottomPad = with(density) { (composerH + WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)).toDp() } + FIELD_LIFT + 16.dp,
                onReply = { id, text -> replyTo = id to text },
                // F4: a projected question owns its bubble; the session's own question card stays as the fallback.
                modelQuestion = waitingOwner?.takeIf { it.modelQuestion && projected?.question == null },
                onChoice = session::answerOwner,
                taskRuns = runCards.orEmpty(),
                runQuestion = projected?.question,
                runQuestionEnabled = projected?.question?.let {
                    runProjection != null && TaskRunProjection.answerable(projected, it.requestId, runNow)
                } == true,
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
        // Walkthrough 11-21 (recorded at 24 fps): sending swaps the home ready card for the one-line notice and empties
        // the field, and following both moved the greeting (and the picture's starting point) a card's height in the
        // first frame of the flight. The greeting leaves from the seat it had on home. A plain holder, not state: the
        // reads below already recompose on home, and nothing should recompose for the seat itself.
        val heroSeat = remember { floatArrayOf(0f, 0f) }
        var homeHeroH by remember { mutableIntStateOf(0) }
        var homePillsH by remember { mutableIntStateOf(0) }
        if (home) { heroSeat[0] = barBottom + noticeH; heroSeat[1] = composerH.toFloat() }
        BoxWithConstraints(Modifier.fillMaxSize().padding(top = with(density) { heroSeat[0].toDp() }, bottom = with(density) { heroSeat[1].toDp() })) {
            val baseInset = (maxHeight.value * 0.29f - 72f).coerceIn(24f, 112f).dp
            // F9 (2x text, emulator walk 11-27): a tall ready card and two thick pill rows left the greeting under the
            // pills. The picture and greeting give up their top margin first, and the greeting hides only if even that
            // is not enough. The pills' block is measured without the keyboard, so opening it never moves the greeting.
            val pillsBlock = with(density) { (homePillsH + WindowInsets.navigationBars.getBottom(density)).toDp() } + FIELD_LIFT + 12.dp
            val room = maxHeight - pillsBlock - with(density) { homeHeroH.toDp() } - 8.dp
            val measured = pillsShown && homePillsH > 0 && homeHeroH > 0
            val greetingFits = !measured || room >= 0.dp
            // Without the greeting, the picture sits midway in the space left rather than against the card above.
            val pictureRoom = maxHeight - pillsBlock - HomeMotion.homeAvatar - 4.dp
            val inset = when {
                !measured -> baseInset
                greetingFits -> room.coerceIn(0.dp, baseInset)
                else -> (pictureRoom / 2).coerceIn(12.dp, baseInset)
            }
            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier.align(Alignment.TopCenter).padding(top = inset, start = 24.dp, end = 24.dp).onSizeChanged { homeHeroH = it.height },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // The measuring box stays outside the moved layer: a position read through the layer that this
                    // same read decides (rise -> translationY) settles into a two-value flip that recomposed this
                    // whole page on every frame, for as long as the chat was open.
                    Box(Modifier.padding(bottom = 4.dp).size(HomeMotion.homeAvatar).onGloballyPositioned { homeRaw = it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f) })
                    Box(Modifier.graphicsLayer { val k = flight.value; alpha = if (reopened[0] || !greetingFits) 0f else 1f - k; translationY = if (reduce) 0f else -rise * k }) { HomeGreeting() }
                }

                // Anchored to the bottom, not pushed down by the greeting: with the keyboard up there is no room for both.
                // composerH is the field alone; with the keyboard up the field rides on it, so the pills do too. Only the
                // pills: padding the whole page would move the greeting (and the picture's start) as the keyboard opens.
                // Same space under it as the field has (gesture bar + 12 dp, or the keyboard), then 12 dp: about 20 dp of air
                // above the capsule (tt 11-18: the pills sat on it).
                if (pillsShown) Box(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars.add(WindowInsets(bottom = FIELD_LIFT)).union(WindowInsets.ime)).padding(bottom = 12.dp).graphicsLayer { val k = pills.value; alpha = k; translationY = if (reduce) 0f else (1f - k) * 14.dp.toPx() }.onSizeChanged { homePillsH = it.height }) {
                    val examples = remember(lang) { shortcuts(lang) }
                    // AUDIT-G: the owner's rows, per-row count, order, hidden set and the recommend switch.
                    // `pills` (not `examples`) because the owner's own shortcuts and their edits live in the store;
                    // `rank` is that same list reordered by use, which is the recommendation.
                    val shown = remember(lang, shortcutsVersion, shortcutCfg) {
                        val all = store.pills(examples, knownApps)
                        arrangeShortcuts(all, effectiveOrder(shortcutCfg.order, all), shortcutCfg.hidden, shortcutCfg.autoSuggest, store.rank(examples, knownApps))
                    }
                    ShortcutRows(shown, backdrop, running = home && !reduce && editing == null, pick = { draft = mergeDraft(draft, it) },
                        rows = shortcutCfg.rows, perRow = shortcutCfg.perRow,
                        act = { s, edit -> if (edit) editing = s else { store.forget(s.key); shortcutsVersion++ } })
                }
            }
        }

        // The status card's words: what it is doing, the model, how sending is approved.
        val ctxStatus = androidx.compose.ui.platform.LocalContext.current
        val statusWord = stringResource(when (mood) { Mood.Thinking, Mood.Working -> R.string.status_working; Mood.Waiting -> R.string.status_waiting; else -> if (blocking(missing).isNotEmpty()) R.string.status_not_ready else R.string.status_ready })
        val statusColor = when (mood) { Mood.Thinking, Mood.Working -> t.blue; Mood.Waiting -> t.amber; else -> if (blocking(missing).isNotEmpty()) t.amber else t.green }
        val statusSub = "${remember(missing) { ModelPrefs(ctxStatus).model }} · ${stringResource(R.string.approval_every)}"
        TopBar(home, capsuleWanted, ui.busy, backdrop, onNew = { onNew(); draft = "" }, onRename = { renameAsk++ },
            topPlace = { topRaw = it }, bottom = { barBottom = it }, onMenu = onMenu, status = Triple(statusWord, statusColor, statusSub),
            onLook = { playDelight(dev.pocketagent.appui.mascot.DelightTrigger.OutfitTry) })
        // VD-UI-ALIGN v1 A: on the home page the three things VD needs show as one ready card; in a conversation
        // the one-line notice keeps asking for whatever blocks a task.
        // F9: not drawn until the bar has been measured — on the first frame barBottom is 0 and the card sat under the
        // status bar for one frame before jumping down. It is still laid out, so its height is known by then.
        val seated = Modifier.graphicsLayer { alpha = if (barBottom > 0f) 1f else 0f }
        if (readyShown) ReadyCard(missing, fix, seated.padding(top = with(density) { barBottom.toDp() } + 4.dp).onGloballyPositioned { noticeH = it.size.height; issueH = it.size.height })
        else IssueNotice(missing, fix, seated.padding(top = with(density) { barBottom.toDp() } + 4.dp).onGloballyPositioned { noticeH = it.size.height; issueH = it.size.height })
        if (blocking(missing).isEmpty() && !readyShown && noticeH != 0) noticeH = 0

        // The one picture of the agent: over the greeting at 80, in the bar at 56; one view all the way.
        // Laid out at its largest and scaled while drawing: the flight reads `flight` inside offset{} and
        // graphicsLayer{}, so the page (and the mascot's frame lookup) is composed once, not once per frame.
        if (homePlace.isSpecified && topPlace.isSpecified) {
            val big = HomeMotion.homeAvatar
            val half = with(density) { big.toPx() / 2f }
            val from = homePlace
            val to = topPlace
            // A mood's one-shot (success, fail) plays once and then she idles: held, its last frame is a frozen picture.
            var moodPlayed by remember(mood) { mutableStateOf(false) }
            val moodFace = mood.mascot().let { if (it.once && moodPlayed) MascotState.Idle else it }
            PocketPicture(pokeFace ?: moodFace, big, onFinished = { pokeFace = null; moodPlayed = true },
                modifier = Modifier
                    .offset {
                        val k = flight.value
                        IntOffset((lerp(from.x, to.x, k) - half).roundToInt(), (lerp(from.y, to.y, k) - half).roundToInt())
                    }
                    .graphicsLayer {
                        val s = lerp(HomeMotion.homeAvatar.value, HomeMotion.avatar.value, flight.value) / HomeMotion.homeAvatar.value
                        scaleX = s; scaleY = s
                    }
                    .pokeable(feel, reduce) { p ->
                        pokes++
                        when (p) {
                            Poke.Tap -> if (!working) pokeFace = MascotState.Tap
                            // Hearts and the nap are the cat's moments: the policy decides; otherwise it is an ordinary wave.
                            Poke.Burst -> delightFor(dev.pocketagent.appui.mascot.DelightTrigger.AvatarDoubleTap)
                                ?.let { hearts++; pokeFace = it.mascotState } ?: run { if (!working) pokeFace = MascotState.Wave }
                            Poke.Hold -> delightFor(dev.pocketagent.appui.mascot.DelightTrigger.AvatarHold)
                                ?.let { pokeFace = it.mascotState } ?: run { if (!working) pokeFace = MascotState.Wave }
                        }
                    })
            HeartBurst(hearts, burstSide, Modifier.offset {
                val k = flight.value
                val h = with(density) { (burstSide * 2.4f).toPx() / 2f }
                IntOffset((lerp(from.x, to.x, k) - h).roundToInt(), (lerp(from.y, to.y, k) - h).roundToInt())
            })
        }

        // AUDIT C2: 12 dp on top of the gesture bar (tt 11-18: sat too low next to it); a phone that hides the bar still gets 12 + 8.
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.add(WindowInsets(bottom = FIELD_LIFT))).imePadding().onGloballyPositioned { composerH = it.size.height }) {
            // The card keeps what it showed while it leaves (ui.waiting is already null by then).
            var shownWaiting by remember { mutableStateOf<Waiting?>(null) }
            if (ui.waiting != null) shownWaiting = ui.waiting
            // BCD-D D2: the card slid in behind the field but its height was there from the first frame, so the
            // field jumped up by ~200 dp instead of moving. It now takes its height from nothing and gives it back
            // the same way (motion-recipes §7: a fold has no transform equivalent, so height is the one layout
            // property that moves, and it is kept short).
            AnimatedVisibility(
                ui.waiting != null,
                enter = expandVertically(Physics.fold(), expandFrom = Alignment.Bottom) + fadeIn(Physics.quick()),
                exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Bottom) + fadeOut(Physics.quick()),
            ) {
                CompositionLocalProvider(LocalCardBackdrop provides backdrop) {
                    when (val w = shownWaiting) {
                        is Waiting.Approve -> ApprovalCard(
                            w,
                            deny = { if ((session.state.value.waiting as? Waiting.Approve)?.requestId == w.requestId) session.deny() },
                            allow = { if ((session.state.value.waiting as? Waiting.Approve)?.requestId == w.requestId) session.allow() },
                            enabled = w.requestId == (ui.waiting as? Waiting.Approve)?.requestId,
                        )
                        Waiting.Handoff -> HandoffCard(session::dismissHandoff)
                        null -> {}
                    }
                }
            }
            // AUDIT-H #2: what the next send answers. It is a strip above the field, so the field keeps its place.
            // F4: an approval is its own card, above the owner strip, and it is a decision — not a question.
            projected?.approval?.let { approval ->
                if (runProjection != null) {
                    val key = RunRequestKey(projected.runId, approval.requestId)
                    val live = TaskRunProjection.decidable(projected, approval.requestId, runNow)
                    androidx.compose.runtime.key(key) {
                        ApprovalAskCard(
                            approval = approval,
                            live = live,
                            now = runNow,
                            onDecide = { allow -> runProjection.respond(TaskRunCommand.Decide(key, allow)) },
                            onCancel = { runProjection.respond(TaskRunCommand.Cancel(projected.runId)) },
                        )
                    }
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
            NoticeStrips(notices + listOfNotNull(pageNotice?.let { dev.pocketagent.agent.SessionNotice(PAGE_NOTICE, dev.pocketagent.agent.SessionNoticeKind.COMMAND_NOT_DELIVERED, it) }),
                onDismiss = { id -> if (id == PAGE_NOTICE) pageNotice = null else session.dismissNotice(id) },
                onPair = { fix(Need.Pairing) }, onModel = { fix(Need.Model) }, onUndoMemory = undoMemory)
            NameAsk(!names.asked && !ui.started, onTell = { naming = true }, onSkip = names::skip)
            QueueTray(queued, onCancel = { session.cancelQueued(it) }, onClear = session::clearQueue,
                onEdit = { q -> if (session.cancelQueued(q.id)) { draft = if (draft.isBlank()) q.text else draft + "\n" + q.text; runCatching { focus.requestFocus() } } })
            // Memory was kept with nothing said about it (its notice is gone): the way back still stands here.
            if (undoMemory != null && notices.none { it.kind == dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT }) Box(
                Modifier.padding(horizontal = COMPOSER_EDGE).heightIn(min = 48.dp).clip(CircleShape).background(t.card)
                    .clickable(role = Role.Button, onClick = undoMemory).padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) { BasicText(stringResource(R.string.memory_undo_action), style = TextStyle(color = t.blueText, fontSize = IosType.footnote)) }
            replyTo?.let { (id, text) ->
                // AUDIT-H-FIX1 #3: the same width as the field (16 dp in, which is the Composer's own padding),
                // a 3 dp brand bar instead of an arrow that read as "send", and a full 48 dp target for ×.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                        .background(t.card)
                        .then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)))
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // `fillMaxHeight` inside a Row with no bounded height measured as the *page*: the bar ran down
                    // the whole screen. `matchParentSize` on a Box-backed strip is the same idea, bounded by the row.
                    Box(Modifier.align(Alignment.CenterVertically).width(3.dp).height(36.dp).background(t.blue))
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        BasicText(stringResource(R.string.reply_to), style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
                        BasicText(text.lines().first().take(80), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                    }
                    Box(Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(role = Role.Button) { replyTo = null }
                        .semantics { contentDescription = ctx.getString(R.string.reply_cancel) }, contentAlignment = Alignment.Center) {
                        GlyphIcon(Glyph.Cross, t.secondaryLabel, size = 14.dp, weight = 2.2.dp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    val label = when (screenStatus.actual) {
                        dev.pocketagent.agent.ScreenActual.Virtual -> R.string.mode_now_virtual
                        dev.pocketagent.agent.ScreenActual.Main -> R.string.mode_now_main
                        else -> null
                    }
                    if (ui.busy && label != null) BasicText(stringResource(label),
                        Modifier.padding(start = COMPOSER_EDGE, bottom = 4.dp),
                        style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote))
                }
                JumpToBottom(visible = jump.value != null, unseen = jump.value?.unseen == true, modifier = Modifier.padding(end = COMPOSER_EDGE, bottom = 4.dp)) { jump.value?.go?.invoke() }
            }
            if (attachmentProblem) BasicText(stringResource(R.string.plus_read_failed),
                Modifier.padding(horizontal = COMPOSER_EDGE), style = TextStyle(color = tint.red, fontSize = IosType.footnote))
            Composer(draft, { draft = it }, busy = ui.busy, canQueue = canQueue, backdrop = backdrop,
                waiting = waitingOwner != null || ui.waiting != null || degrade?.asksMain == true,
                hintOverride = waitingOwner?.takeIf { WaitingForOwner.Action.Answer in it.actions }?.let { stringResource(R.string.owner_answer_hint) },
                attachments = attachments, onAttach = { attachments.addAll(it.take(6 - attachments.size)) }, onRemove = { attachments.remove(it) },
                focus = focus, screenActual = screenStatus.actual, onPair = { fix(Need.Pairing) },
                send = { sendNow() }, sendWith = { m -> runOverride = m; sendNow() },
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
                // Its own entry, never the same control: this one opens a full spoken call (VOICE-UI2 #2).
                onVoiceCall = {
                    // FIX1 #1: the decision is synchronous and here, not in a later effect. A queued tap that runs
                    // after the bar took the microphone is refused rather than starting a silent call.
                    // Android's permission is asked first; CallSession takes the lease synchronously in start().
                    if (!dev.pocketagent.appui.voice.CallSession.hasPermission(ctx)) callMicAsk.launch(android.Manifest.permission.RECORD_AUDIO)
                    else call.start()
                },
                // Disabled, saying why, only while the bar really holds the microphone.
                voiceCallBusy = if (dev.pocketagent.appui.voice.MicOwner.shared.current == dev.pocketagent.appui.voice.MicOwner.Feature.Bar) stringResource(R.string.voice_call_busy) else null,
                )
            if (onGalleryNext != null) {
                BasicText(stringResource(R.string.gallery_next), Modifier.align(Alignment.CenterHorizontally).clickable { onGalleryNext() }.padding(8.dp),
                    style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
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
        if (liveOn && !viewerOpen && callController == null && liveStatus != null) FloatingLive(
            liveFrame, liveStream, liveStatus, onOpen = { viewerOpen = true },
            topInset = with(density) { (barBottom + if (missing.isEmpty()) 0 else issueH).toDp() } + 4.dp,
            // The field rides on the keyboard, and the window above it: over the field it covered Send and Stop.
            bottomInset = with(density) { (composerH + WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)).toDp() } + FIELD_LIFT,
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
        )
        val live = callController
        if (live != null) {
            val callState by live.state.collectAsState()
            val mutedFlow = (live as? FakeCallController)?.muted ?: (live as? dev.pocketagent.appui.voice.RealCallController)?.muted
            val muted by mutedFlow?.collectAsState() ?: remember { mutableStateOf(false) }
            BackHandler { endCall() }
            VoiceCallPanel(
                state = callState, level = { live.level() }, muted = muted,
                onMute = { live.mute() }, onEnd = { endCall() },
                onAllow = { live.allow() }, onDeny = { live.deny() }, onRetry = { live.retry() },
                modifier = Modifier.fillMaxSize(), frame = if (liveOn) liveFrame else null, stream = if (liveOn) liveStream else null,
            )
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
        // A completed turn stays on screen (its result and its live-region announcement need to be readable);
        // only Back or the red button dismisses it. A *failed* turn has nothing left to read.
        LaunchedEffect(callController) {
            val c = callController ?: return@LaunchedEffect
            c.state.collect { if (it is CallUi.Finished && it.line.isBlank()) endCall() }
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
        editing?.let { s -> ShortcutEditor(s, (shortcuts(lang) + knownApps).distinctBy { it.pkg }, lang.startsWith("zh"), backdrop, onSave = { sentence, pkg -> store.edit(s.key, sentence, pkg); shortcutsVersion++ }, onClose = { editing = null }) }
    }
}

@Composable
private fun RoundGlassButton(glyph: Glyph, label: String, backdrop: Backdrop, dim: Boolean = false, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    Box(
        // iOS 26 glass buttons swell under the finger rather than sink (the glass's own press; a scale layer over it loses the lens).
        Modifier.size(HomeMotion.button).liquidGlass(backdrop, CircleShape, film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, swell = 1.1f)
            .chromeEdge(CircleShape)
            .clickable(source, null, enabled = !dim, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, t.label.copy(alpha = if (dim) .35f else 1f), size = 20.dp) }
}

/** iOS ChatTopBar: two round glass buttons at the sides, the picture and the name in a glass capsule between them. */
@Composable
private fun TopBar(home: Boolean, capsule: Boolean, busy: Boolean, backdrop: Backdrop, onNew: () -> Unit, onRename: () -> Unit, topPlace: (Offset) -> Unit, bottom: (Float) -> Unit,
    onMenu: () -> Unit, status: Triple<String, Color, String>, onLook: () -> Unit = {}) {
    val t = tint
    val haptics = LocalHapticFeedback.current
    val landing = animateFloatAsState(if (capsule) 1f else 0f, HomeMotion.landing(), label = "landing")
    // Composed as soon as it starts arriving; the fade and scale are read while drawing.
    val landed by remember { derivedStateOf { landing.value > 0.01f } }
    Box(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 4.dp)
        .onGloballyPositioned { bottom(it.positionInRoot().y + it.size.height) }) {
        Row(Modifier.fillMaxWidth().padding(top = (HomeMotion.avatar - HomeMotion.button) / 2)) {
            RoundGlassButton(Glyph.Menu, stringResource(R.string.cd_conversations), backdrop) { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); onMenu() }
            Spacer(Modifier.weight(1f))
            RoundGlassButton(Glyph.Compose, stringResource(R.string.new_chat), backdrop, dim = busy) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); onNew()
            }
        }
        Column(Modifier.align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(HomeMotion.avatar).onGloballyPositioned { topPlace(it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f)) })
            var menu by remember { mutableStateOf(false) }
            Box(Modifier.heightIn(min = 24.dp).graphicsLayer { val k = landing.value; alpha = k; scaleX = 0.9f + 0.1f * k; scaleY = scaleX }) {
                NameMenu(status, onDismiss = { menu = false }, rename = { menu = false; onRename() }, visible = menu, onLook = onLook, ctxApp = androidx.compose.ui.platform.LocalContext.current.applicationContext)
                if (landed) BasicText(agentName(),
                    Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.cd_names)) { menu = !menu }.liquidGlass(backdrop, RoundedCornerShape(50), film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.caption, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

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

@Composable
private fun Conversation(
    ui: AgentUiState, pics: Map<Long, List<androidx.compose.ui.graphics.ImageBitmap>>,
    topPad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp,
    /** Set while the list is away from its end; the button itself stands in the field's own row, over nothing (H13). */
    jump: MutableState<Jump?>,
    // AUDIT-H: the bubble's own actions come from the page (session, history), the list work stays here.
    onReply: (Long, String) -> Unit = { _, _ -> },
    modelQuestion: WaitingForOwner? = null,
    onChoice: (Int, String) -> Unit = { _, _ -> },
    /** F4: projected cards keyed by task row, and the run question that has pills under its own bubble. */
    taskRuns: Map<Long, TaskRunCard> = emptyMap(),
    runQuestion: RunQuestion? = null,
    runQuestionEnabled: Boolean = false,
    onRunAnswer: (String) -> Unit = {},
) {
    val list = rememberLazyListState()
    val rows = ui.rows
    // Rows that had their entrance (BCD-D D7). `played` used to be filled by the rows themselves, from a
    // SideEffect inside the item, and an item that never got composed (it sat outside the viewport, or was
    // scrolled out before its turn) was therefore never marked: scrolling back composed it from scratch and
    // replayed its entrance, which reads as a jump to the end. The decision is made here, once, when a row id
    // first arrives; each entrance keeps its Animatable per id, so a re-composition never replays either.
    // What is drawn (and what "the bottom" is): see [shownRows].
    val shown = remember(rows) { shownRows(rows) }
    // Only the newest task can show the live window's last picture; older results in the chat have none.
    val lastTaskId = rows.lastOrNull { it is Row.Task }?.id
    val played = remember { HashSet<Long>().apply { rows.forEach { add(it.id) } } }
    val fresh = remember { HashSet<Long>() }
    run {
        val new = rows.map { it.id }.filter { it !in played }
        // A batch of new rows at once is a reopened chat, which is simply there.
        if (new.size > 2) played += new else { played += new; fresh += new }
    }
    val scope = rememberCoroutineScope()
    // AUDIT-H #2: which bubble was jumped to, lit for a moment so the eye can find it.
    var litRow by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(litRow) { if (litRow != null) { kotlinx.coroutines.delay(900); litRow = null } } // clock: how long a row stays lit
    var wasAtBottom by remember { mutableStateOf(true) }
    fun jumpToQuote(id: Long) {
        val i = rows.indexOfFirst { it.id == id }
        // 11-22 (OCR): a jump that cannot leave the bottom (a short thread) must not stop following new rows.
        if (i >= 0) { wasAtBottom = false; scope.launch { list.animateScrollToItem(i); wasAtBottom = !list.canScrollForward }; litRow = id }
    }
    // Follow new rows only while you are at the bottom or just sent something; reading back keeps its place
    // and a "new message" button appears instead.
    val atBottom by remember { derivedStateOf { !list.canScrollForward } }
    var unseen by remember { mutableStateOf(false) }
    // 11-22: only the owner's own drag leaves the bottom. A card folding in under the field grows bottomPad frame by
    // frame; each frame pushed the list off the bottom for an instant, that was read as "reading back", and the
    // rest of the fold left the newest row (the reason the card is there) under the card.
    val dragged by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(atBottom, dragged) {
        when {
            atBottom -> { unseen = false; wasAtBottom = true }
            dragged -> wasAtBottom = false
            // Rows also grow in place (a bubble's text, a card's steps) with no new row and no padding change, so no
            // other effect follows them: someone who was at the bottom is kept there.
            wasAtBottom && shown.isNotEmpty() && !list.isScrollInProgress -> list.animateScrollToItem(shown.size)
        }
    }
    // Walkthrough 11-20: the keyboard raises the floor (bottomPad follows it), and the newest reply was left under
    // the field. Read before this frame's layout moves the list: someone at the bottom stays at the bottom.
    val stickToBottom = wasAtBottom
    LaunchedEffect(bottomPad) { if (stickToBottom && shown.isNotEmpty()) list.scrollToItem(shown.size) }
    // A send is found by its own line, not by the tail of the list: the thought row is appended in the same
    // state update, so `rows.last() is Row.User` is already false by the time the effect runs and the message
    // you just sent would stay offscreen (and, with the thought filtered out, its photo with it).
    val lastUserId = rows.lastOrNull { it is Row.User }?.id
    // Seeded with the conversation as it is now, so reopening a chat is not mistaken for a send.
    var seenUserId by remember { mutableStateOf(lastUserId) }
    /** A send, until something else moves the view: the one event that scrolls even from further up. */
    var justSent by remember { mutableStateOf(false) }
    // A7 (vivo 11-23): a reopened chat (a batch of rows at once) lands at its end in one step; animating there scrolled
    // the whole conversation past the eye, the "jolt" on opening.
    var seenSize by remember { mutableIntStateOf(shown.size) }
    LaunchedEffect(shown.size, ui.thinking, lastUserId) {
        val sent = lastUserId != null && lastUserId != seenUserId
        val batch = shown.size - seenSize > 2
        seenUserId = lastUserId
        seenSize = shown.size
        justSent = sent
        if (shown.isEmpty()) return@LaunchedEffect
        if (batch && !sent) { list.scrollToItem(shown.size); wasAtBottom = true; return@LaunchedEffect }
        // sent: always. A new row: only if you were already at the bottom.
        if (sent || wasAtBottom) list.animateScrollToItem(shown.size) else unseen = true
    }
    // A live thought grows in place, which changes neither the row count nor `thinking`: without following its
    // text the view would stop one line above what is being written, for someone watching it arrive.
    val liveLen = (rows.lastOrNull { it is Row.Thought } as? Row.Thought)?.takeIf { it.endedAt == null }?.text?.length
    val liveActivity = (rows.lastOrNull { it is Row.Task } as? Row.Task)?.activity?.lastOrNull()?.id
    LaunchedEffect(liveLen, liveActivity) {
        // Animate again for every new state of the same row: the effect is keyed on the text length.
        if ((liveLen != null || liveActivity != null) && shown.isNotEmpty() && (justSent || wasAtBottom)) {
            justSent = false
            list.animateScrollToItem(shown.size)
        }
    }
    Box(Modifier.fillMaxSize()) {
    // vibedesign 012 §1: a run of bubbles from one sender is a group — 4 dp apart inside it, 16 dp between groups —
    // and 012 §3 / 015 h: the thread moves as one, every row following its new place on its own spring when a row
    // arrives, leaves or grows, so nothing jumps.
    val reduce = rememberReducedMotion()
    val sides = remember(shown) { shown.map { bubbleSide(it) } }
    // tt 11-23: the picture and the glass buttons float over the thread, which scrolls on underneath them (it used to
    // be faded out before it reached the bar, so the bar read as a wall). Only a soft top edge stays (iOS's scroll
    // edge): gone under the status bar, half there behind the buttons, whole from the bar's lower edge. A mask, so
    // the light behind shows through, and the glass refracts what passes under it.
    val statusTop = WindowInsets.statusBars.getTop(LocalDensity.current).toFloat()
    LazyColumn(Modifier.fillMaxSize()
        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val bar = (topPad.toPx() - 8.dp.toPx()).coerceAtLeast(statusTop + 1f)
            drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(
                0f to Color.Transparent, (statusTop / bar) to Color.Transparent, ((statusTop + bar) / 2f / bar) to Color.Black.copy(alpha = .3f), 1f to Color.Black,
                startY = 0f, endY = bar), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
        },
        state = list, contentPadding = PaddingValues(top = topPad, bottom = bottomPad, start = 16.dp, end = 16.dp)) {
        itemsIndexed(shown, key = { _, it -> it.id }) { i, row ->
            val side = sides[i]
            val joinAbove = side != null && sides.getOrNull(i - 1) == side
            val joinBelow = side != null && sides.getOrNull(i + 1) == side
            val gap = when {
                i == 0 -> 0.dp
                joinAbove -> GROUP_GAP
                // A reply belongs to the thinking that produced it.
                row is Row.Assistant && shown[i - 1] is Row.Thought -> 8.dp
                else -> BETWEEN_GROUPS
            }
            Box(Modifier
                .animateItem(fadeInSpec = null, fadeOutSpec = null,
                    placementSpec = if (reduce) null else spring(0.86f, THREAD_STIFFNESS, androidx.compose.ui.unit.IntOffset.VisibilityThreshold))
                .padding(top = gap)) {
            when (row) {
                is Row.User -> Rising(row.id, fresh = System.currentTimeMillis() - row.at < 600) {
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        if (row.photos.isNotEmpty()) OutgoingPictures(row.photos)
                        else pics[row.id]?.let { Pictures(it) }
                        if (row.text.isNotBlank()) Bubble(
                            row.text, outgoing = true, joinAbove = joinAbove, joinBelow = joinBelow,
                            quote = row.quote, highlighted = litRow == row.id,
                            onReply = { onReply(row.id, row.text) },
                            onQuoteTap = { id -> jumpToQuote(id) },
                        )
                    }
                }
                is Row.Assistant -> Dropping(row.id, fresh = row.id in fresh) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Bubble(
                            row.text, outgoing = false, joinAbove = joinAbove, joinBelow = joinBelow, quote = row.quote, highlighted = litRow == row.id,
                            onReply = { onReply(row.id, row.text) },
                            onQuoteTap = { id -> jumpToQuote(id) },
                        )
                        if (runQuestion != null && row.id == runQuestion.askerRowId &&
                            row.text == runQuestion.modelWords) {
                            // F4: the pills belong to the bubble that asked, and a closed question's pills do nothing.
                            ModelAnswerChoices(runQuestion.options, enabled = runQuestionEnabled, choose = onRunAnswer)
                        } else if (modelQuestion != null && row.id == rows.lastOrNull { it is Row.Assistant }?.id &&
                            row.text == modelQuestion.detail?.trim()) {
                            ModelAnswerChoices(modelQuestion.choices) { onChoice(modelQuestion.waitKey, it) }
                        }
                    }
                }
                is Row.Task -> TaskCard(
                    row, lastFrame = if (row.id == lastTaskId) LocalLiveFrame.current else null, fresh = row.id in fresh,
                    projected = taskRuns[row.id],
                )
                is Row.Thought -> ThoughtRow(row.text, row.startedAt, row.endedAt)
            }
            }
        }
        // A session that sends no thought row of its own still shows a live one with the time only (THINK).
        item(key = "thinking") {
            val since = remember(ui.thinking) { System.currentTimeMillis() }
            val ownRow = rows.any { it is Row.Thought && it.endedAt == null }
            AnimatedVisibility(ui.thinking && !ownRow, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick())) {
                Box(Modifier.padding(top = BETWEEN_GROUPS)) { ThoughtRow("", since, null) }
            }
        }
    }
    val away = !atBottom && shown.isNotEmpty()
    LaunchedEffect(away, unseen) { jump.value = if (away) Jump(unseen) { scope.launch { list.animateScrollToItem(shown.size) } } else null }
    }
}

/** Going back to the newest row: whether something new is there, and how. */
internal class Jump(val unseen: Boolean, val go: () -> Unit)

/** A small round button over the field when you have scrolled up; a blue dot when something new arrived below. */
@Composable
private fun JumpToBottom(visible: Boolean, unseen: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val t = tint
    // BCD-D D8: `unseen` clears the moment the list is back at the bottom — which is exactly when this button
    // leaves — so the "new" label and its extra padding vanished first and the pill was still fading after that.
    // What it showed when it was last visible is what it leaves with.
    var label by remember { mutableStateOf(false) }
    if (visible) label = unseen
    AnimatedVisibility(visible, modifier, enter = fadeIn(Physics.quick()) + androidx.compose.animation.scaleIn(Physics.pop(), initialScale = .6f),
        exit = fadeOut(Physics.quick()) + androidx.compose.animation.scaleOut(Physics.quick(), targetScale = .6f)) {
        // FIX3 ③: an opaque ground (the card colour is fully opaque in both modes) plus a hairline, so the pill
        // reads as a button even when it floats over a task card's text.
        Row(Modifier.shadow(10.dp, CircleShape, ambientColor = Color.Black.copy(alpha = .12f), spotColor = Color.Black.copy(alpha = .12f)).clip(CircleShape)
            .background(if (t.dark) Color(0xFF2C2C2E) else Color.White).border(0.5.dp, t.line, CircleShape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.jump_bottom), onClick = onClick).padding(horizontal = if (label) 14.dp else 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            GlyphIcon(Glyph.ArrowUp, t.label, Modifier.graphicsLayer { rotationZ = 180f }, size = 18.dp)
            if (label) { Spacer(Modifier.width(6.dp)); BasicText(stringResource(R.string.jump_new), style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold)) }
        }
    }
}

/**
 * Your words rise into place (vibedesign 012 §4, the solid material): from 40 dp below, scale 0.9 → 1 on the rise
 * spring (2.5 Hz, ζ 0.91), faded in over the first third of the way (alpha follows position, not time). Grown from the bubble's own bottom corner on your side, so it
 * reads as coming out of the field. Reduced motion keeps only the fade.
 */
@Composable
private fun Rising(id: Long, fresh: Boolean, content: @Composable () -> Unit) {
    // Only a message just sent rises; one that scrolls back into view (or was there at launch) is simply there.
    val p = remember(id) { Animatable(if (fresh) 0f else 1f) }
    LaunchedEffect(id) { p.animateTo(1f, Physics.rise()) }
    val reduce = rememberReducedMotion()
    Box(Modifier.graphicsLayer {
        val k = p.value
        alpha = (k / FADE_IN_SHARE).coerceIn(0f, 1f)
        if (!reduce) {
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
            translationY = (1f - k) * 40.dp.toPx()
            scaleX = 0.9f + 0.1f * k; scaleY = scaleX
        }
    }) { content() }
}

/**
 * A reply opens where the thinking was (012 §5): from its top corner on the cat's side to its full size on the smooth
 * spring (1.8 Hz, ζ 1, about half a second), faded in over the first third of the way. A scale, not a size change, so the text is laid out once
 * and never rewraps while it opens (spec MO4: not typed out letter by letter). Reduced motion keeps only the fade.
 */
@Composable
private fun Dropping(id: Long, fresh: Boolean, content: @Composable () -> Unit) {
    val p = remember(id) { Animatable(if (fresh) 0f else 1f) }
    LaunchedEffect(id) { p.animateTo(1f, Physics.smooth()) }
    val reduce = rememberReducedMotion()
    Box(Modifier.graphicsLayer {
        val k = p.value
        alpha = (k / FADE_IN_SHARE).coerceIn(0f, 1f)
        if (!reduce) {
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
            scaleX = 0.92f + 0.08f * k; scaleY = scaleX
        }
    }) { content() }
}

/** Who a row speaks for, for grouping: only bubbles group; a task card or a thought stands on its own. */
private fun bubbleSide(row: Row): Boolean? = when (row) {
    is Row.User -> if (row.text.isNotBlank()) true else null
    is Row.Assistant -> false
    else -> null
}

private val GROUP_GAP = 4.dp
private val BETWEEN_GROUPS = 16.dp
/** 012 §3, solid: response 0.42 s → stiffness (2π / 0.42)² ≈ 224, damping 0.86. */
private const val THREAD_STIFFNESS = 224f
/** A row is fully opaque once it has covered this share of its way in (was 120 ms of a 380 ms tween ≈ 0.32). */
private const val FADE_IN_SHARE = 0.32f
/** vibedesign 004: radii on the 4 dp grid. The outer corner, where a group's bubbles meet, and the tail. */
private val BUBBLE_R = 20.dp
private val JOIN_R = 8.dp
private val TAIL_R = 4.dp

/** MessageBubble: yours in the brand blue with the small corner bottom-right, the agent's in a white bubble with a soft shadow. */
@Composable
/**
 * One bubble (AUDIT-H #1/#2). A long press opens the menu (Reply / Copy / Select text / Share); a reply carries the
 * line it answers, which taps through to the original. A single tap is deliberately *not* clickable: it used to be
 * an empty `onClick`, a button that announced itself and did nothing.
 */
private fun Bubble(
    text: String, outgoing: Boolean,
    /** 012 §1: the neighbours from the same sender, so the corners where they meet close and only the last has a tail. */
    joinAbove: Boolean = false, joinBelow: Boolean = false,
    quote: Quote? = null,
    onReply: (() -> Unit)? = null,
    onQuoteTap: ((Long) -> Unit)? = null,
    highlighted: Boolean = false,
) {
    val t = tint
    // The sender's side: closed to JOIN_R where the group continues, the tail (TAIL_R) only at the group's end; the far
    // side stays fully round. Reshaped over 200 ms when a message joins or leaves the group (012 §1).
    val near = if (joinAbove) JOIN_R else BUBBLE_R
    val nearBottom = if (joinBelow) JOIN_R else TAIL_R
    val topNear by androidx.compose.animation.core.animateDpAsState(near, Physics.quick(), label = "rTop")
    val bottomNear by androidx.compose.animation.core.animateDpAsState(nearBottom, Physics.quick(), label = "rBottom")
    val shape = if (outgoing) RoundedCornerShape(BUBBLE_R, topNear, bottomNear, BUBBLE_R) else RoundedCornerShape(topNear, BUBBLE_R, BUBBLE_R, bottomNear)
    val haptics = LocalHapticFeedback.current
    val clip = androidx.compose.ui.platform.LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    // Held: the bubble sinks a little; let go after the long press and the bar and menu are there.
    val sink by animateFloatAsState(if (menu) 0.96f else 1f, spring(0.6f, 700f), label = "sink")
    val hl by animateFloatAsState(if (highlighted) 1f else 0f, if (highlighted) Physics.quick() else Physics.smooth(), label = "hl")
    // The bubble's own rectangle, so the menu can align to it and the dim can leave it lit.
    var bubbleAt by remember { mutableStateOf<androidx.compose.ui.unit.IntRect?>(null) }
    val densityNow = LocalDensity.current
    val dpPx: (androidx.compose.ui.unit.Dp) -> Int = { with(densityNow) { it.roundToPx() } }
    val actions = remember(text, onReply) {
        BubbleActions(
            reply = onReply,
            copy = { clip.setText(androidx.compose.ui.text.AnnotatedString(text)); haptics.performHapticFeedback(HapticFeedbackType.Confirm) },
            selectText = onReply,   // the composer is the selection surface; Reply focuses it with the text quoted
            share = { runCatching { val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text); ctxStart(i) } },
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
        if (outgoing) Spacer(Modifier.width(60.dp))
        // Where the bubble is on screen, so the menu can align to it and the dim can leave exactly this bubble lit
        // (AUDIT-H-FIX1 #1/#4).
        Box(Modifier.onGloballyPositioned { c ->
            // AUDIT-H-FIX2: the *window* coordinates, because the scrim is drawn inside a popup whose origin is the
            // window's — page coordinates cut the hole at the wrong place and lifted a neighbour instead.
            // Screen coordinates on both sides (see MenuScrim): the bubble's rect and the scrim's origin are then
            // in the same frame whatever the window insets are.
            val o = c.localToScreen(androidx.compose.ui.geometry.Offset.Zero)
            bubbleAt = androidx.compose.ui.unit.IntRect(
                o.x.toInt(), o.y.toInt(), (o.x + c.size.width).toInt(), (o.y + c.size.height).toInt(),
            )
        }) {
        Box {
        // The dim: everything but this bubble, at 8 % in light and 30 % in dark.
        MenuScrim(menu, bubbleAt, cornerDp = BUBBLE_R.value, dark = t.dark) { menu = false }
        // The menu below the bubble, same edge, content width.
        if (onReply != null || actions.copy != null) MenuPopup(
            visible = menu,
            onDismissRequest = { menu = false },
            origin = androidx.compose.ui.graphics.TransformOrigin(if (outgoing) 1f else 0f, 0f),
            positioner = positionedAt { anchor, window, _, popup ->
                val b = bubbleAt
                val left = b?.left ?: anchor.left
                val right = b?.right ?: anchor.right
                val top = b?.top ?: anchor.top
                val bottom = b?.bottom ?: anchor.bottom
                val edge = if (outgoing) right - popup.width else left
                val x = edge.coerceIn(dpPx(MENU_EDGE), (window.width - popup.width - dpPx(MENU_EDGE)).coerceAtLeast(dpPx(MENU_EDGE)))
                // Under the bubble unless it would leave the screen, then above it.
                val under = bottom + dpPx(8.dp)
                val y = if (under + popup.height <= window.height) under else (top - popup.height - dpPx(8.dp)).coerceAtLeast(0)
                IntOffset(x, y)
            },
        ) { BubbleMenu(actions, onDismiss = { menu = false }) }
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            // AUDIT-H #2: the quoted line, above the words it answers. A tap goes back to it.
            if (quote != null) {
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp)).background(if (outgoing) Color.White.copy(alpha = .22f) else t.fill)
                        .then(if (onQuoteTap != null) Modifier.clickable(role = Role.Button) { onQuoteTap(quote.id) } else Modifier)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GlyphIcon(Glyph.ArrowUp, if (outgoing) Color.White.copy(alpha = .8f) else t.blueText, Modifier.graphicsLayer { rotationZ = 180f }, size = 11.dp, weight = 2.dp)
                    BasicText(quote.excerpt, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = TextStyle(color = if (outgoing) Color.White.copy(alpha = .85f) else t.secondaryLabel, fontSize = IosType.footnote))
                }
                Spacer(Modifier.height(4.dp))
            }
            Box {
                BasicText(if (outgoing) androidx.compose.ui.text.AnnotatedString(text) else formatAssistantText(text),
                    Modifier.graphicsLayer { scaleX = sink; scaleY = sink }
                        // TalkBack: the long press is an action, not a gesture to discover.
                        .semantics { if (outgoing || onReply != null) customActions = accessibilityActions(actions, { menu = false }) }
                        .combinedClickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null,
                            onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true }, onClick = {})
                        .widthIn(max = if (outgoing) 320.dp else 600.dp)
                        .then(if (outgoing) Modifier.clip(shape).background(t.blue) else Modifier.solidCard(shape))
                        .then(if (hl > 0f) Modifier.background(t.blueSoft.copy(alpha = hl * .9f), shape) else Modifier)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    style = TextStyle(color = if (outgoing) Color.White else t.label, fontSize = IosType.body, lineHeight = IosType.body * 1.3f))
            }
        }
        }
        }
        if (!outgoing) Spacer(Modifier.width(60.dp))
    }
}

/** The capsule's own share sheet needs a context; kept here so the menu lambda stays short. */
private var shareApp: ((android.content.Intent) -> Unit)? = null
private fun ctxStart(i: android.content.Intent) { shareApp?.invoke(i) }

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

/** Photos sent with a message, over its bubble on the right: one large, or a row of squares. */
@Composable
private fun OutgoingPictures(photos: List<dev.pocketagent.agent.OutgoingAttachment>) {
    val images by androidx.compose.runtime.produceState(
        emptyList<androidx.compose.ui.graphics.ImageBitmap>(), photos,
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            photos.take(6).mapNotNull { photo ->
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }
                android.graphics.BitmapFactory.decodeByteArray(photo.bytes, 0, photo.bytes.size, opts)?.asImageBitmap()
            }
        }
    }
    if (images.isNotEmpty()) Pictures(images)
}

@Composable
private fun Pictures(pics: List<androidx.compose.ui.graphics.ImageBitmap>) {
    val shape = RoundedCornerShape(16.dp)
    if (pics.size == 1) {
        val p = pics[0]
        androidx.compose.foundation.Image(p, null, Modifier.widthIn(max = 220.dp).heightIn(max = 280.dp).aspectRatio(p.width.toFloat() / p.height.coerceAtLeast(1)).clip(shape), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
    } else Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        pics.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { thumb ->
                    androidx.compose.foundation.Image(thumb, null,
                        Modifier.size(if (pics.size == 2) 112.dp else 72.dp).clip(shape),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                }
            }
        }
    }
}

/** Tapping the name: Edit Name (asks in the message field), Change Look (later). */
@Composable
private fun NameMenu(status: Triple<String, Color, String>, onDismiss: () -> Unit, rename: () -> Unit, visible: Boolean, ctxApp: android.content.Context, onLook: () -> Unit = {}) {
    // AUDIT-H #4: the cat's look is a preference, so the picker reads it directly.
    val look = remember { LookPrefs(ctxApp) }
    val onPick = onLook
    val t = tint
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    MenuPopup(
        visible = visible,
        onDismissRequest = onDismiss,
        // It hangs off the capsule's bottom edge: the panel grows out of the name, not out of its own middle.
        origin = androidx.compose.ui.graphics.TransformOrigin(.5f, 0f),
        positioner = positionedAt { anchor, _, _, popup -> IntOffset(anchor.center.x - popup.width / 2, anchor.bottom + gap) },
    ) {
        Column(Modifier.width(220.dp)
            .shadow(18.dp, RoundedCornerShape(20.dp), ambientColor = Color.Black.copy(alpha = .12f), spotColor = Color.Black.copy(alpha = .12f))
            .clip(RoundedCornerShape(20.dp)).background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f)).padding(vertical = 5.dp)) {
            // Status card (merged spec #13): the state word, the model, how sending is approved. Nothing to tap.
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(status.second))
                    Spacer(Modifier.width(8.dp))
                    BasicText(status.first, style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
                }
                BasicText(status.third, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
            }
            Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().height(0.5.dp).background(t.line))
            BasicText(stringResource(R.string.name_edit), Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = rename).padding(horizontal = 18.dp, vertical = 11.dp),
                style = TextStyle(color = t.label, fontSize = IosType.body))
            // AUDIT-H #4 (B5): 换形象 really changes the cat. It picks among the states this build already ships,
            // so the choice is honest — no asset that is not here, and no "coming soon" chip.
            Box {
                var picking by remember { mutableStateOf(false) }
                BasicText(stringResource(R.string.name_look), Modifier.fillMaxWidth().clickable(role = Role.Button) { picking = !picking }.padding(horizontal = 18.dp, vertical = 11.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.body))
                if (picking) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)) {
                        LOCALE_LOOKS.forEach { s ->
                            val on = look.look == s
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { look.look = s; onPick() }.padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PocketPicture(s, 24.dp)
                                BasicText(lookName(s), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                                if (on) GlyphIcon(Glyph.Check, t.blue, size = 16.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The assistant's reply as shown: paired `**…**` becomes bold (M05 — "当前 Wi-Fi 是 **HBNU**" showed its asterisks).
 *
 * Only that one mark, on purpose: no links, no HTML, no tool markup. A `**` without a partner, an empty pair or
 * a pair spanning a line break stays literal, so a broken reply reads as typed. Copy uses the raw text, not this.
 */
internal fun formatAssistantText(raw: String): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        var i = 0
        while (i < raw.length) {
            val open = raw.indexOf("**", i)
            val close = if (open < 0) -1 else raw.indexOf("**", open + 2)
            val inner = if (close < 0) null else raw.substring(open + 2, close)
            if (open < 0 || close < 0 || inner.isNullOrBlank() || '\n' in inner) {
                if (open < 0 || close < 0) { append(raw.substring(i)); break }
                append(raw.substring(i, open + 2)); i = open + 2; continue
            }
            append(raw.substring(i, open))
            withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inner) }
            i = close + 2
        }
    }

/** Gap between the gesture bar and the field (tt 2026-11-18: a little higher than the first 12 dp). */
private val FIELD_LIFT = 24.dp

/** How the page saves the open conversation right away (a reply's quote), where the host has storage. */
val LocalSaveChat = androidx.compose.runtime.compositionLocalOf<(() -> Unit)?> { null }

/** The looks 换形象 offers: states this build already ships, so every entry really changes the cat. */
val LOCALE_LOOKS = listOf(MascotState.Idle, MascotState.Peek, MascotState.Wave, MascotState.Thinking, MascotState.Sleep, MascotState.Working)

private fun lookName(s: MascotState): String = when (s) {
    MascotState.Idle -> "Idle"
    MascotState.Peek -> "Peek"
    MascotState.Wave -> "Wave"
    MascotState.Thinking -> "Thinking"
    MascotState.PhonePickup, MascotState.PhoneUse -> "Phone"
    MascotState.Working -> "Working"
    MascotState.Sleep -> "Sleep"
    else -> s.name
}

/** The activity behind a Compose context, through any wrappers (a themed context is not the activity itself). */
private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}
