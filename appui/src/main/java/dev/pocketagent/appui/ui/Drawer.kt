package dev.pocketagent.appui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.CoroutineStart
import dev.pocketagent.appui.R
import kotlin.math.roundToInt
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.ui.kit.MiodoEmptyState
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.history.ChatStorage
import dev.pocketagent.agent.history.MemoryChatStorage
import dev.pocketagent.agent.history.StoredChat
import kotlinx.coroutines.launch
import java.util.Calendar

/** Pre-allocated corner shapes (0..28 dp) so DrawerHost's graphicsLayer never allocates per animation frame. */
private val DRAWER_CARD_SHAPES = Array(29) { RoundedCornerShape(it.dp) }

/*
 * The conversations drawer (merged spec #9, written from the behaviour, not ported): the list lies under
 * the chat; opening slides the chat away to the end and lets it shrink a little, so the list shows beside
 * it. Grouped by day, newest first; long press for Delete (no swipe inside the drawer). Settings live at
 * the bottom. Tap or drag the chat back to close.
 */

data class SavedChat(val id: Long, val title: String, val at: Long, val rows: List<Row>)

/** What happened to a "new chat" / "open chat" / "delete chat" request; the UI turns it into words. */
enum class ChatAction { Done, RunningNeedsStop }

/**
 * The conversation list, now saved on the phone (B3): it survives a rotation, a theme change and a
 * restart, and picking an entry really reopens its rows in the engine session.
 *
 * Nothing here may cancel a running task. Starting a new chat, opening another one or deleting the
 * current one while a task runs returns [ChatAction.RunningNeedsStop]; the caller asks the owner
 * first (B9), and only then calls the same method with `confirmed = true`.
 */
class Chats(
    private val storage: ChatStorage = MemoryChatStorage(),
    /** The wall clock, injectable so a test can land two constructions in the same millisecond on purpose. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    val list = mutableStateListOf<SavedChat>()
    val pinnedIds = mutableStateSetOf<Long>()
    val archivedIds = mutableStateSetOf<Long>()
    private var lastRemovedChat: SavedChat? = null
    private var lastArchivedId: Long? = null

    /**
     * Ids are local to this list, and the wall clock is not enough: two conversations started in the same
     * millisecond would share an id, and `open`/`delete` would then act on the wrong one (measured: a confirmed
     * delete left the list untouched because it matched the previous chat). Strictly increasing instead.
     */
    private var lastId = 0L

    private fun nextId(): Long {
        lastId = maxOf(now(), lastId + 1)
        return lastId
    }

    /** Which conversation is open; 0 until the saved list is read, then an id no saved conversation can have. */
    var current by mutableLongStateOf(0L); private set

    init {
        // A restart shows yesterday's list, and nothing is open yet (the session starts empty): the
        // owner taps a conversation to reopen it. Marking the newest as open would make that tap a
        // no-op and hide why the screen is empty.
        runCatching { storage.load() }.getOrDefault(emptyList()).forEach {
            // Lists saved before 11-20 still hold greeting-only conversations; they go here too (see keep()).
            if (it.rows.isNotEmpty() && it.rows.all { r -> r is Row.Assistant }) { if (it.id > lastId) lastId = it.id; return@forEach }
            list.add(SavedChat(it.id, it.title, it.at, it.rows))
            // A reopened id must never be handed out again to a new conversation.
            if (it.id > lastId) lastId = it.id
        }
        // Minted *after* the list is read, and this is load-bearing: minting before it meant `current` could
        // equal a stored id whenever the app started in the millisecond that conversation was saved. `open` then
        // read it as "already open" and answered Done without restoring a row — the empty screen behind
        // ChatsTest:139. An id above `lastId` is never one of the saved conversations, so the guard only fires
        // for the chat that really is open.
        current = nextId()
    }

    /** Serializes and writes off the UI thread, so a large history cannot freeze a drawer tap. */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "chat-history-writer").apply { isDaemon = true }
    }

    /** Writes the list out (best effort: a failure to persist never breaks the UI). */
    private fun persist() {
        val snapshot = list.map { StoredChat(it.id, it.title, it.at, it.rows) }
        writer.execute { runCatching { storage.save(snapshot) } }
    }

    /** Blocks until every queued write finished (tests; the app never needs to wait). */
    fun flushWrites() {
        val done = java.util.concurrent.CountDownLatch(1)
        writer.execute { done.countDown() }
        done.await(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Keeps the open conversation in the list (only once something was said in it). */
    fun keep(session: AgentSession) {
        if (!session.started) return
        val rows = session.rows.toList()
        // Only our own lines (the greeting, a name ask) is a conversation nobody had: listing it would fill the
        // drawer with identical "嗨，我是喵办…" rows (walkthrough 11-20).
        if (rows.all { it is Row.Assistant }) return
        val title = rows.firstNotNullOfOrNull { (it as? Row.User)?.text?.takeIf(String::isNotBlank) }
            ?: rows.firstNotNullOfOrNull { (it as? Row.Assistant)?.text } ?: return
        val i = list.indexOfFirst { it.id == current }
        // Nothing new since it was last kept (a reopened chat, a second save on leave): its time and place stay.
        if (i >= 0 && list[i].rows == rows) return
        val saved = SavedChat(current, title.lines().first().take(60), System.currentTimeMillis(), rows)
        if (i >= 0) list.removeAt(i)
        list.add(0, saved)
        persist()
    }

    /**
     * A new conversation. While a task runs this refuses unless [confirmed], so the caller can ask
     * the owner first instead of resetting a running task (B9).
     */
    fun startNew(session: AgentSession, confirmed: Boolean = false): ChatAction {
        if (!confirmed && session.busy) return ChatAction.RunningNeedsStop
        keep(session)
        session.reset()
        current = nextId()
        persist()
        return ChatAction.Done
    }

    /** Opens a saved conversation; refuses to replace a running one unless [confirmed] (B9). */
    fun open(session: AgentSession, chat: SavedChat, confirmed: Boolean = false): ChatAction {
        if (chat.id == current) return ChatAction.Done
        if (!confirmed && session.busy) return ChatAction.RunningNeedsStop
        keep(session)
        if (!session.restore(chat.rows)) return ChatAction.RunningNeedsStop
        current = chat.id
        persist()
        return ChatAction.Done
    }

    /** Deletes a conversation; deleting the open one starts a fresh chat (asked first while running). */
    fun delete(session: AgentSession, chat: SavedChat, confirmed: Boolean = false): ChatAction {
        val isCurrent = chat.id == current
        if (isCurrent && !confirmed && session.busy) return ChatAction.RunningNeedsStop
        lastRemovedChat = chat
        pinnedIds.remove(chat.id)
        archivedIds.remove(chat.id)
        list.removeAll { it.id == chat.id }
        if (isCurrent) {
            session.reset()
            current = nextId()
        }
        persist()
        return ChatAction.Done
    }

    fun isPinned(chatId: Long): Boolean = chatId in pinnedIds

    fun togglePin(chat: SavedChat) {
        if (chat.id in pinnedIds) pinnedIds.remove(chat.id) else pinnedIds.add(chat.id)
    }

    fun rename(chat: SavedChat, title: String) {
        val cleaned = title.trim().take(60)
        if (cleaned.isEmpty()) return
        val idx = list.indexOfFirst { it.id == chat.id }
        if (idx >= 0) {
            list[idx] = list[idx].copy(title = cleaned)
            persist()
        }
    }

    fun archive(chat: SavedChat) {
        archivedIds.add(chat.id)
        lastArchivedId = chat.id
    }

    fun undoArchive(chatId: Long? = lastArchivedId): Boolean {
        val target = chatId ?: return false
        val removed = archivedIds.remove(target)
        if (lastArchivedId == target) lastArchivedId = null
        return removed
    }

    fun undoDelete(): Boolean {
        val restored = lastRemovedChat ?: return false
        lastRemovedChat = null
        if (list.none { it.id == restored.id }) {
            list.add(0, restored)
            persist()
        }
        return true
    }
}

internal data class DrawerSection(val key: String, val label: String, val items: List<SavedChat>)

internal fun drawerSectionedChats(
    chats: List<SavedChat>,
    query: String,
    pinnedIds: Set<Long>,
    archivedIds: Set<Long>,
    activeRunningChatId: Long?,
    activeLabel: String,
    pinnedLabel: String,
    todayLabel: String,
    yesterdayLabel: String,
    earlierLabel: String,
    dayOf: (Long) -> String = { at -> dayLabel(at, todayLabel, yesterdayLabel, earlierLabel) },
): List<DrawerSection> {
    val q = query.trim()
    val visible = chats.asSequence()
        .filter { it.id !in archivedIds }
        .filter { c ->
            q.isEmpty() || c.title.contains(q, ignoreCase = true) || c.rows.any { row ->
                when (row) {
                    is Row.User -> row.text.contains(q, ignoreCase = true)
                    is Row.Assistant -> row.text.contains(q, ignoreCase = true)
                    is Row.Task -> row.title.contains(q, ignoreCase = true) || row.app.contains(q, ignoreCase = true)
                    is Row.Thought -> false
                }
            }
        }
        .toList()
    if (visible.isEmpty()) return emptyList()
    val out = mutableListOf<DrawerSection>()
    val active = activeRunningChatId?.let { id -> visible.filter { it.id == id } }.orEmpty()
    if (active.isNotEmpty()) out += DrawerSection("active", activeLabel, active)
    val activeSet = active.map { it.id }.toSet()
    val pinned = visible.filter { it.id in pinnedIds && it.id !in activeSet }
    if (pinned.isNotEmpty()) out += DrawerSection("pinned", pinnedLabel, pinned)
    val pinnedSet = pinned.map { it.id }.toSet()
    visible.filter { it.id !in activeSet && it.id !in pinnedSet }
        .groupBy { dayOf(it.at) }
        .forEach { (day, items) -> out += DrawerSection("day-$day", day, items) }
    return out
}

/** Drawer progress 0..1 lives in an Animatable so a drag can hold it anywhere and let go into a spring. */
@Composable
fun DrawerHost(
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    panel: @Composable () -> Unit,
    initialProgress: Float? = null,
    content: @Composable () -> Unit,
) {
    val t = tint
    val p = remember { Animatable(initialProgress ?: if (open) 1f else 0f) }
    val scope = rememberCoroutineScope()
    val reduce = rememberReducedMotion()
    // A flick hands its speed to the spring that finishes it (progress units per second).
    var flingV by remember { mutableFloatStateOf(0f) }
    val settle = remember { Physics.drawer(0.0005f) }
    var seeded by remember { mutableStateOf(initialProgress != null) }
    LaunchedEffect(open, reduce) {
        if (seeded) { seeded = false; return@LaunchedEffect }
        val velocity = flingV
        flingV = 0f
        val target = if (open) 1f else 0f
        if (reduce) p.snapTo(target) else p.animateTo(target, settle, velocity)
    }
    if (open) BackHandler { onOpen(false) }
    // Paint the full host backdrop with t.page so the 18% strip beside the 82%-wide DrawerPanel
    // never leaks a brighter window background when the chat card scales and slides right.
    BoxWithConstraints(Modifier.fillMaxSize().background(t.page)) {
        val reach = constraints.maxWidth * 0.82f
        val tracker = remember { androidx.compose.ui.input.pointer.util.VelocityTracker() }
        var travelled by remember { mutableFloatStateOf(0f) }
        // Where the finger has put it, kept here because snapTo lands a frame later than the next event.
        var held by remember { mutableFloatStateOf(0f) }
        // The gesture outlives recompositions: read the latest open state, not the one it started with.
        val isOpen by rememberUpdatedState(open)
        val setOpen by rememberUpdatedState(onOpen)
        val reduced by rememberUpdatedState(reduce)
        fun release() {
            // Positions inside this layer move with it, so the speed is taken from the summed drag, not from x.
            val v = tracker.calculateVelocity().x / reach
            // feel: open or shut is where the drawer would coast to (x + v·0.5 s), so a short flick still carries it,
            // a flick the wrong way brings it back, and a still release at halfway is decided by position alone.
            val target = Physics.project(held, v) > 0.5f
            if (target != isOpen) {
                flingV = v
                setOpen(target)
            } else {
                scope.launch {
                    val endpoint = if (target) 1f else 0f
                    if (reduced) p.snapTo(endpoint) else p.animateTo(endpoint, settle, v)
                }
            }
        }
        val drag = Modifier
            // Pull the chat right from anywhere to open, left to close; grabbing it mid-spring catches it.
            // Lists and the shortcut marquee take their own drags first.
            .pointerInput(reach) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        tracker.resetTracking()
                        travelled = 0f
                        held = if (reduced) { if (isOpen) 1f else 0f } else p.value
                        scope.launch(start = CoroutineStart.UNDISPATCHED) { p.stop() }
                    },
                    onDragEnd = { release() },
                    onDragCancel = { release() },
                ) { ch, dx ->
                    ch.consume(); travelled += dx
                    tracker.addPosition(ch.uptimeMillis, androidx.compose.ui.geometry.Offset(travelled, 0f))
                    held = (held + dx / reach).coerceIn(0f, 1f)
                    // Undispatched: the snap lands now, so it can never arrive after (and cancel) the release spring.
                    if (!reduced) scope.launch(start = CoroutineStart.UNDISPATCHED) { p.snapTo(held) }
                }
            }
        // The panel is composed even while it is closed (it has to be there to be dragged in), so tell everything
        // inside it that it is off screen: its pictures then hold one frame instead of decoding, and its glass
        // stops watching for a finger. Progress is a draw-time value here, never read while composing the panel.
        val panelShowing by remember(open, reduce) { derivedStateOf { open || (!reduce && p.value > 0.001f) } }
        val focusManager = LocalFocusManager.current
        var wasPanelShowing by remember { mutableStateOf(panelShowing) }
        // U11: closing the drawer releases focus from its search field so the keyboard never lingers on home.
        LaunchedEffect(panelShowing) {
            if (!panelShowing && wasPanelShowing) runCatching { focusManager.clearFocus() }
            wasPanelShowing = panelShowing
        }
        val coveredAbove = LocalCovered.current
        val panelOnTop = reduce && open
        val dismissLabel = stringResource(R.string.cd_back)
        // With motion off, put the drawer on top so its entries remain tappable without moving the chat.
        Box(
            Modifier.fillMaxSize().zIndex(if (panelOnTop) 1f else 0f).then(drag).graphicsLayer {
                alpha = if (reduce) { if (open) 1f else 0f } else p.value.coerceIn(0f, 1f)
                translationX = if (reduce) 0f else -(1f - p.value) * 24.dp.toPx()
            }.focusProperties { canFocus = panelShowing }
                .then(if (!panelShowing) Modifier.clearAndSetSemantics { } else Modifier),
        ) {
            if (panelOnTop) Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.24f))
                    .clickable(remember { MutableInteractionSource() }, null, onClickLabel = dismissLabel) { onOpen(false) },
            )
            CompositionLocalProvider(LocalCovered provides (coveredAbove || !panelShowing)) { panel() }
        }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer {
                    val k = if (reduce) 0f else p.value.coerceIn(0f, 1f)
                    translationX = reach * k
                    val s = 1f - 0.06f * k; scaleX = s; scaleY = s
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                    val r = (28f * k).roundToInt().coerceIn(0, 28)
                    shape = DRAWER_CARD_SHAPES[r]; clip = r > 0
                }
                .then(if (panelOnTop) Modifier.semantics { hideFromAccessibility() } else Modifier)
                .then(drag),
        ) {
            // Pause background animations (marquee, mascot) while the chat card is slid aside under the drawer.
            val chatCovered by remember(open, reduce, coveredAbove, panelOnTop) {
                derivedStateOf { coveredAbove || panelOnTop || (!reduce && (open || p.value > 0.02f)) }
            }
            CompositionLocalProvider(LocalCovered provides chatCovered) { content() }
            val handle by remember(open, reduce) { derivedStateOf { !reduce && (open || p.value > 0.01f) } }
            if (handle) {
                // P1-8: the progress is read only while drawing, so the drag does not recompose this every frame.
                val veilColor = Color.Black.copy(alpha = if (t.dark) 0.20f else 0.08f)
                val lineColor = t.line
                Box(
                    Modifier.fillMaxSize()
                        .graphicsLayer { alpha = p.value.coerceIn(0f, 1f) }
                        .drawBehind {
                            val r = androidx.compose.ui.geometry.CornerRadius((28 * p.value.coerceIn(0f, 1f)).dp.toPx())
                            drawRoundRect(veilColor, cornerRadius = r)
                            drawRoundRect(lineColor, cornerRadius = r, style = androidx.compose.ui.graphics.drawscope.Stroke(0.5.dp.toPx()))
                        }
                        .clickable(remember { MutableInteractionSource() }, null, onClickLabel = dismissLabel) { onOpen(false) }
                        .semantics { contentDescription = dismissLabel },
                )
            }
        }
    }
}

@Composable
fun DrawerPanel(chats: Chats, onPick: (SavedChat) -> Unit, onNew: () -> Unit, onDelete: (SavedChat) -> Unit, onSettings: () -> Unit, onSchedules: () -> Unit = {}) {
    val t = tint
    val haptics = LocalHapticFeedback.current
    val reduce = rememberReducedMotion()
    val today = stringResource(R.string.drawer_today); val yesterday = stringResource(R.string.drawer_yesterday); val earlier = stringResource(R.string.drawer_earlier)
    val activeLabel = stringResource(R.string.drawer_section_active)
    val pinnedLabel = stringResource(R.string.drawer_section_pinned)
    var searchQuery by remember { mutableStateOf("") }
    var renamingChat by remember { mutableStateOf<SavedChat?>(null) }
    var undoNotice by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val archivedMsg = stringResource(R.string.drawer_archived_undo)
    val deletedMsg = stringResource(R.string.drawer_deleted_undo)
    val undoWord = stringResource(R.string.shortcut_undo)
    LaunchedEffect(undoNotice) {
        if (undoNotice != null) {
            kotlinx.coroutines.delay(5000) // clock: 5s undo bar timeout
            undoNotice = null
        }
    }
    val sessionBusy = dev.pocketagent.appui.SessionHolder.session?.busy == true
    val activeRunningId = if (sessionBusy) chats.current else null
    val sections by remember(chats, searchQuery, activeRunningId, today, yesterday, earlier, activeLabel, pinnedLabel) {
        derivedStateOf {
            drawerSectionedChats(
                chats = chats.list.toList(),
                query = searchQuery,
                pinnedIds = chats.pinnedIds.toSet(),
                archivedIds = chats.archivedIds.toSet(),
                activeRunningChatId = activeRunningId,
                activeLabel = activeLabel,
                pinnedLabel = pinnedLabel,
                todayLabel = today,
                yesterdayLabel = yesterday,
                earlierLabel = earlier,
            )
        }
    }
    renamingChat?.let { target ->
        var draftTitle by remember(target.id) { mutableStateOf(target.title) }
        androidx.compose.ui.window.Dialog(onDismissRequest = { renamingChat = null }) {
            val shape = RoundedCornerShape(Radius.card)
            Column(Modifier.fillMaxWidth().clip(shape).background(t.card).padding(Space.xl), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                BasicText(stringResource(R.string.drawer_rename), style = TextStyle(color = t.label, fontSize = 18.sp, fontWeight = FontWeight.SemiBold))
                Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(Radius.row)).background(t.fill).padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    SoftField(draftTitle, { draftTitle = it }, Modifier.fillMaxWidth(), hint = target.title, hintColor = t.homePlaceholder, singleLine = true, textStyle = TextStyle(color = t.label, fontSize = IosType.body))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    dev.pocketagent.appui.ui.kit.MiodoButton(stringResource(R.string.shortcut_fill_cancel), { renamingChat = null }, Modifier.weight(1f), groundOverride = t.tertiaryFill, inkOverride = t.label, leadingIcon = Glyph.Cross)
                    dev.pocketagent.appui.ui.kit.MiodoButton(stringResource(R.string.drawer_rename), { chats.rename(target, draftTitle); renamingChat = null }, Modifier.weight(1f), enabled = draftTitle.isNotBlank(), leadingIcon = Glyph.Pencil)
                }
            }
        }
    }
    Column(Modifier.fillMaxHeight().fillMaxWidth(0.82f).background(t.page).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(stringResource(R.string.cd_conversations), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = 22.sp, fontWeight = FontWeight.Bold))
            val newLabel = stringResource(R.string.new_chat)
            Box(Modifier.size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClickLabel = newLabel, onClick = onNew)
                .semantics { contentDescription = newLabel }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Compose, t.label, size = IconSize.regular, weight = IconStroke.regular)
            }
        }
        // Drawer search box
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().heightIn(min = 40.dp)
                .clip(RoundedCornerShape(Radius.row)).background(t.fill).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlyphIcon(Glyph.Search, t.secondaryLabel, size = IconSize.small)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                SoftField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    hint = stringResource(R.string.drawer_search_hint),
                    hintColor = t.homePlaceholder,
                    singleLine = true,
                    textStyle = TextStyle(color = t.label, fontSize = IosType.subheadline),
                )
            }
            if (searchQuery.isNotEmpty()) {
                val clearCd = stringResource(R.string.drawer_search_clear)
                Box(Modifier.size(24.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = clearCd) { searchQuery = "" }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.nano)
                }
            }
        }
        // tt 11-23: scheduled tasks are their own place beside the conversations, not a row deep in settings.
        val plans = dev.pocketagent.appui.SessionHolder.session?.scheduled?.plans?.collectAsState()?.value?.triggers?.size ?: 0
        Row(
            Modifier.padding(horizontal = 12.dp).fillMaxWidth().heightIn(min = Space.x4).clip(RoundedCornerShape(Radius.image))
                .clickable(role = Role.Button, onClick = onSchedules).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(Glyph.Clock, t.label, size = IconSize.regular, weight = IconStroke.regular)
            Spacer(Modifier.width(12.dp))
            BasicText(stringResource(R.string.schedules_title), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
            if (plans > 0) BasicText(plans.toString(), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body))
            GlyphIcon(Glyph.Chevron, t.tertiaryLabel, Modifier.padding(start = 6.dp), size = IconSize.small, weight = IconStroke.regular)
        }
        Box(Modifier.padding(horizontal = 20.dp, vertical = 6.dp).fillMaxWidth().height(0.5.dp).background(t.line))
        if (chats.list.isEmpty()) {
            MiodoEmptyState(
                message = stringResource(R.string.drawer_empty),
                modifier = Modifier.weight(1f),
                leading = { PocketPicture(MascotState.Sleep, 88.dp) },
            )
        } else if (sections.isEmpty()) {
            MiodoEmptyState(
                message = stringResource(R.string.drawer_empty_search),
                modifier = Modifier.weight(1f),
            )
        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            sections.forEach { section ->
                item(key = "h-${section.key}") {
                    BasicText(section.label, Modifier.animateItem(placementSpec = if (reduce) null else spring()).padding(start = 10.dp, top = 14.dp, bottom = 6.dp), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
                }
                items(section.items, key = { it.id }) { c ->
                    var menu by remember { mutableStateOf(false) }
                    val on = c.id == chats.current
                    val pinned = chats.isPinned(c.id)
                    Box(Modifier.animateItem(fadeInSpec = Physics.quick(), placementSpec = if (reduce) null else Physics.pop(androidx.compose.ui.unit.IntOffset(1, 1)), fadeOutSpec = Physics.quick())) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(if (on) t.blue.copy(alpha = if (t.dark) .18f else .08f) else Color.Transparent)
                                .combinedClickable(onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true }) { onPick(c) }
                                .padding(horizontal = 10.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val titleStyle = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                            val timeStyle = TextStyle(color = t.tertiaryLabel, fontSize = IosType.footnote)
                            if (section.key == "active") {
                                Box(Modifier.padding(end = 8.dp).size(8.dp).clip(CircleShape).background(t.blue))
                            }
                            if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.5f) Column(Modifier.weight(1f)) {
                                BasicText(c.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = titleStyle)
                                BasicText(clock(c.at), Modifier.padding(top = 2.dp), style = timeStyle)
                            } else {
                                BasicText(c.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = titleStyle)
                                BasicText(clock(c.at), Modifier.padding(start = 8.dp), style = timeStyle)
                            }
                        }
                        val menuDensity = androidx.compose.ui.platform.LocalDensity.current
                        val menuShadowPad = 24.dp
                        val menuPadPx = with(menuDensity) { menuShadowPad.roundToPx() }
                        val menuRim = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
                        MenuPopup(
                            visible = menu,
                            onDismissRequest = { menu = false },
                            reduceMotion = reduce,
                            origin = androidx.compose.ui.graphics.TransformOrigin(1f, .5f),
                            positioner = positionedAt { anchor, _, _, popup ->
                                IntOffset(anchor.right - popup.width + menuPadPx, anchor.top + (anchor.height - popup.height) / 2)
                            },
                        ) {
                            val shape = RoundedCornerShape(Radius.card)
                            Box(Modifier.padding(menuShadowPad)) {
                                Column(
                                    Modifier.width(176.dp)
                                        .softMenuShadow(Radius.card, t.dark)
                                        .clip(shape)
                                        .background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f))
                                        .border(0.5.dp, menuRim, shape)
                                        .padding(vertical = 4.dp),
                                ) {
                                    @Composable
                                    fun DrawerMenuRow(label: String, icon: Glyph, destructive: Boolean = false, first: Boolean = false, onClick: () -> Unit) {
                                        if (!first) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
                                        val ink = if (destructive) t.redInk else t.label
                                        Row(
                                            Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                                .clickable(role = Role.Button, enabled = menu, onClick = onClick)
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            BasicText(label, Modifier.weight(1f), style = TextStyle(color = ink, fontSize = IosType.body))
                                            GlyphIcon(icon, if (destructive) t.redInk else t.secondaryLabel, size = IconSize.small, weight = IconStroke.regular)
                                        }
                                    }
                                    DrawerMenuRow(stringResource(if (pinned) R.string.drawer_unpin else R.string.drawer_pin), Glyph.Pin, first = true) {
                                        menu = false; chats.togglePin(c)
                                    }
                                    DrawerMenuRow(stringResource(R.string.drawer_rename), Glyph.Pencil) {
                                        menu = false; renamingChat = c
                                    }
                                    DrawerMenuRow(stringResource(R.string.drawer_archive), Glyph.Archive) {
                                        menu = false
                                        chats.archive(c)
                                        undoNotice = archivedMsg to { chats.undoArchive(c.id); undoNotice = null }
                                    }
                                    DrawerMenuRow(stringResource(R.string.drawer_delete), Glyph.Cross, destructive = true) {
                                        menu = false
                                        val willConfirm = c.id == chats.current && sessionBusy
                                        onDelete(c)
                                        if (!willConfirm) {
                                            undoNotice = deletedMsg to { chats.undoDelete(); undoNotice = null }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        undoNotice?.let { (msg, undo) ->
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.row)).background(t.card)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(msg, Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.footnote))
                dev.pocketagent.appui.ui.kit.MiodoActionPill(
                    text = undoWord,
                    onClick = undo,
                    tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Tinted,
                    icon = Glyph.Retry,
                )
            }
        }
        Box(Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(0.5.dp).background(t.line))
        // AUDIT B2: only the picture and the gear are buttons; the name between them is a label, not a target.
        val settingsLabel = stringResource(R.string.settings)
        // R (UIREVIEW3): the picture keeps 36dp, the finger gets 48dp; the row's padding gives back the 6dp so nothing moves.
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = onSettings)
                .semantics { contentDescription = settingsLabel }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(t.portrait)) { PocketPicture(MascotState.Idle, 36.dp, still = true) }
            }
            Spacer(Modifier.width(4.dp))
            BasicText(agentName(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium))
            Box(Modifier.size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = onSettings).semantics { contentDescription = settingsLabel },
                contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Gear, t.secondaryLabel, size = IconSize.regular, weight = IconStroke.regular) }
        }
    }
}

private fun clock(at: Long, locale: java.util.Locale = java.util.Locale.getDefault()): String =
    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, locale).format(java.util.Date(at))

private fun dayLabel(at: Long, today: String, yesterday: String, earlier: String): String {
    fun day(ms: Long) = Calendar.getInstance().apply { timeInMillis = ms }.let { it.get(Calendar.YEAR) * 400 + it.get(Calendar.DAY_OF_YEAR) }
    val d = day(System.currentTimeMillis()) - day(at)
    return when (d) { 0 -> today; 1 -> yesterday; else -> earlier }
}
