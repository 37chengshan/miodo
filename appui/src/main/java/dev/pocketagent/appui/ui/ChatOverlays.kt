package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import com.kyant.backdrop.Backdrop
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.kit.StatusLine
import dev.pocketagent.appui.ui.kit.StatusLineKind

/** Going back to the newest row: whether something new is there, and how. */
internal class Jump(val unseen: Boolean, val go: () -> Unit)

/**
 * Simulated IME height for Robolectric layout & screenshot tests; 0.dp in production so real
 * [androidx.compose.foundation.layout.WindowInsets.ime] is always authoritative.
 */
internal val LocalSimulatedImeBottom = compositionLocalOf { 0.dp }

/**
 * F9 P1/P2: extracted from Chat.kt — floating jump-to-bottom control anchored cleanly above the bottom stack
 * (H13: never overlaps task cards or Ask cards), using semantic Tint + Elevation tokens.
 */
@Composable
internal fun JumpToBottom(
    visible: Boolean,
    unseen: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val t = tint
    var label by remember { mutableStateOf(false) }
    if (visible) label = unseen
    AnimatedVisibility(
        visible,
        modifier,
        enter = fadeIn(Physics.quick()) + scaleIn(Physics.pop(), initialScale = .6f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.5f, 1f)), // kubai popover origin: from the field below
        exit = fadeOut(Physics.quick()) + scaleOut(Physics.quick(), targetScale = .6f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.5f, 1f)),
    ) {
        Row(
            Modifier.shadow(Elevation.card, CircleShape, ambientColor = Color.Black.copy(alpha = Elevation.floatingAlpha), spotColor = Color.Black.copy(alpha = Elevation.floatingAlpha))
                .clip(CircleShape)
                .background(t.card)
                .border(0.5.dp, t.line, CircleShape)
                .heightIn(min = Space.x4)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.jump_bottom), onClick = onClick)
                .padding(horizontal = if (label) 16.dp else 15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(Glyph.ArrowUp, t.label, Modifier.graphicsLayer { rotationZ = 180f }, size = IconSize.medium, weight = IconStroke.regular)
            if (label) {
                Spacer(Modifier.width(6.dp))
                BasicText(
                    stringResource(R.string.jump_new),
                    style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

/**
 * F9 P2: extracted from Chat.kt — quoted reply strip anchored directly above Composer with a 3dp brand bar
 * and a full 48dp dismiss touch target.
 */
@Composable
internal fun ReplyPreviewStrip(
    excerpt: String,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tint
    val shape = RoundedCornerShape(Radius.row)
    val cancelCd = stringResource(R.string.reply_cancel)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = COMPOSER_EDGE)
            .clip(shape)
            .background(t.card)
            .then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, shape))
            .heightIn(min = Space.x4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.align(Alignment.CenterVertically).width(3.dp).height(36.dp).background(t.blue))
        Column(
            Modifier.weight(1f).padding(start = Space.m, top = Space.s, bottom = Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.xxs),
        ) {
            BasicText(
                stringResource(R.string.reply_to),
                style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
            )
            BasicText(
                excerpt.lines().first().take(80),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
            )
        }
        Box(
            Modifier.size(Space.x4).clip(CircleShape)
                .clickable(role = Role.Button, onClick = onCancel)
                .semantics { contentDescription = cancelCd },
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.small, weight = IconStroke.regular)
        }
    }
}

/**
 * F9 P2: extracted from Chat.kt — bottom utility row combining the active-screen status line and JumpToBottom.
 */
@Composable
internal fun BottomStatusStrip(
    busy: Boolean,
    screenActual: dev.pocketagent.agent.ScreenActual?,
    jump: Jump?,
    attachmentProblem: Boolean,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            val label = when (screenActual) {
                dev.pocketagent.agent.ScreenActual.Virtual -> R.string.mode_now_virtual
                dev.pocketagent.agent.ScreenActual.Main -> R.string.mode_now_main
                else -> null
            }
            if (busy && label != null) {
                StatusLine(
                    text = stringResource(label),
                    kind = StatusLineKind.Info,
                    modifier = Modifier.padding(bottom = Space.xs),
                )
            }
        }
        JumpToBottom(
            visible = jump != null,
            unseen = jump?.unseen == true,
            modifier = Modifier.padding(end = COMPOSER_EDGE, bottom = Space.xs),
        ) { jump?.go?.invoke() }
    }
    if (attachmentProblem) {
        StatusLine(
            text = stringResource(R.string.plus_read_failed),
            kind = StatusLineKind.Failed,
        )
    }
}

/**
 * F9 P2: extracted from Chat.kt — standalone memory-undo pill shown above Composer when a memory
 * was saved silently (no active MEMORY_RESULT notice strip).
 */
@Composable
internal fun MemoryUndoPill(onClick: () -> Unit) {
    val t = tint
    Box(
        Modifier.padding(horizontal = COMPOSER_EDGE).heightIn(min = Space.x4).clip(CircleShape).background(t.card)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            stringResource(R.string.memory_undo_action),
            style = TextStyle(color = t.blueText, fontSize = IosType.footnote),
        )
    }
}

/**
 * F9 P2: extracted from Chat.kt — centered home hero (mascot anchor + greeting) and bottom-anchored
 * shortcut pills. Keeps [flight] and [pills] reads inside graphicsLayer{} to avoid per-frame recomposition.
 */
@Composable
internal fun HomeHeroLayer(
    home: Boolean,
    barBottom: Float,
    noticeH: Int,
    composerH: Int,
    rise: Float,
    reopened: Boolean,
    reduce: Boolean,
    flight: State<Float>,
    pills: State<Float>,
    pillsShown: Boolean,
    bottomStackInsets: WindowInsets,
    lang: String,
    store: ShortcutStore,
    shortcutsVersion: Int,
    shortcutCfg: ShortcutPrefs.Config,
    backdrop: Backdrop,
    editing: Boolean,
    onHomeAnchor: (Offset) -> Unit,
    onPickShortcut: (String) -> Unit,
    onShortcutAction: (Shortcut, Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val heroSeat = remember { floatArrayOf(0f, 0f) }
    var homeHeroH by remember { mutableIntStateOf(0) }
    var homePillsH by remember { mutableIntStateOf(0) }
    if (home) { heroSeat[0] = barBottom + noticeH; heroSeat[1] = composerH.toFloat() }
    BoxWithConstraints(
        Modifier.fillMaxSize().padding(
            top = with(density) { heroSeat[0].toDp() },
            bottom = with(density) { heroSeat[1].toDp() },
        ),
    ) {
        val baseInset = (maxHeight.value * 0.34f).coerceIn(24f, 240f).dp
        // Motion fix: keep a stable pills height estimate even while pillsShown is false during the chat->home
        // flight, so homePlace never jumps mid-flight when pills arrive (eliminating new_chat velocity reversals).
        val estimatedPillsH = with(density) { (shortcutCfg.rows * 46).dp.roundToPx() }
        val stablePillsH = if (homePillsH > 0) homePillsH else estimatedPillsH
        val pillsBlock = with(density) { (stablePillsH + WindowInsets.navigationBars.getBottom(density)).toDp() } + FIELD_LIFT + Space.m
        val room = maxHeight - pillsBlock - with(density) { homeHeroH.toDp() } - Space.s
        val measured = homeHeroH > 0
        val greetingFits = !measured || room >= 0.dp
        val pictureRoom = maxHeight - pillsBlock - HomeMotion.homeAvatar - Space.xs
        val inset = when {
            !measured -> baseInset
            greetingFits -> (room * 0.52f).coerceIn(Space.l, 260.dp)
            else -> (pictureRoom / 2).coerceIn(Space.m, baseInset)
        }
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier.align(Alignment.TopCenter).padding(top = inset, start = Space.xxl, end = Space.xxl).onSizeChanged { homeHeroH = it.height },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Box(
                    Modifier.padding(bottom = Space.xs).size(HomeMotion.homeAvatar).onGloballyPositioned {
                        onHomeAnchor(it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f))
                    },
                )
                Box(
                    Modifier.graphicsLayer {
                        val k = flight.value
                        alpha = if (reopened || !greetingFits) 0f else 1f - k
                        translationY = if (reduce) 0f else -rise * k
                    },
                ) { HomeGreeting() }
            }

            if (pillsShown) Box(
                Modifier.align(Alignment.BottomCenter)
                    .windowInsetsPadding(bottomStackInsets)
                    .padding(bottom = Space.m)
                    .graphicsLayer {
                        val k = pills.value
                        alpha = k
                        translationY = if (reduce) 0f else (1f - k) * 14.dp.toPx()
                    }
                    .onSizeChanged { homePillsH = it.height },
            ) {
                val examples = remember(lang) { shortcuts(lang) }
                val shown = remember(lang, shortcutsVersion, shortcutCfg) {
                    val all = store.pills(examples, knownApps)
                    arrangeShortcuts(all, effectiveOrder(shortcutCfg.order, all), shortcutCfg.hidden, shortcutCfg.autoSuggest, store.rank(examples, knownApps))
                }
                val covered = dev.pocketagent.appui.glass.LocalCovered.current
                ShortcutRows(
                    shown,
                    backdrop,
                    running = home && !reduce && !editing && !covered,
                    pick = onPickShortcut,
                    rows = shortcutCfg.rows,
                    perRow = shortcutCfg.perRow,
                    act = onShortcutAction,
                )
            }
        }
    }
}

