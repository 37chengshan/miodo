package dev.pocketagent.appui.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.mascot.MascotState

/**
 * F9 P1/P2: extracted from Chat.kt — floating liquid-glass top bar and agent status/look popover.
 */
@Composable
internal fun RoundGlassButton(
    glyph: Glyph,
    label: String,
    backdrop: Backdrop,
    dim: Boolean = false,
    onClick: () -> Unit,
) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    Box(
        // iOS 26 glass buttons swell under the finger rather than sink (the glass's own press; a scale layer over it loses the lens).
        Modifier.size(HomeMotion.button)
            .liquidGlass(backdrop, CircleShape, film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, swell = 1.1f)
            .chromeEdge(CircleShape)
            .clickable(source, null, enabled = !dim, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph, t.label.copy(alpha = if (dim) .55f else 1f), size = IconSize.regular)
    }
}

/** Floating liquid-glass ChatTopBar: two round glass buttons at the sides, the picture and name capsule between them. */
@Composable
internal fun TopBar(
    home: Boolean,
    capsule: Boolean,
    busy: Boolean,
    backdrop: Backdrop,
    onNew: () -> Unit,
    onRename: () -> Unit,
    topPlace: (Offset) -> Unit,
    bottom: (Float) -> Unit,
    onMenu: () -> Unit,
    status: Triple<String, Color, String>,
    onLook: () -> Unit = {},
) {
    val t = tint
    val haptics = LocalHapticFeedback.current
    val landing = animateFloatAsState(if (capsule) 1f else 0f, HomeMotion.landing(), label = "landing")
    // Composed as soon as it starts arriving; the fade and scale are read while drawing.
    val landed by remember { derivedStateOf { landing.value > 0.01f } }
    Box(
        Modifier.fillMaxWidth()
            // No veil: the bar is clear liquid glass and the chat shows through it while scrolling (tt 11-28).
            .statusBarsPadding()
            .padding(
                start = Space.l,
                end = Space.l,
                top = if (capsule) 0.dp else Space.xs,
                bottom = if (capsule) 2.dp else Space.s,
            )
            .onGloballyPositioned { bottom(it.positionInRoot().y + it.size.height) },
    ) {
        // Side glass buttons sit cleanly at the top edge, separated from the centred mascot anchor.
        Row(Modifier.fillMaxWidth().padding(top = (HomeMotion.avatar - HomeMotion.button) / 2)) {
            RoundGlassButton(Glyph.Menu, stringResource(R.string.cd_conversations), backdrop) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onMenu()
            }
            Spacer(Modifier.weight(1f))
            RoundGlassButton(Glyph.Compose, stringResource(R.string.new_chat), backdrop, dim = busy) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onNew()
            }
        }
        // The 72 dp character with its glass name capsule underneath, as on the build tt accepted on the phone
        // (mika-port Chat.kt before d584cd0f); tapping the picture or the name opens the name menu.
        var menu by remember { mutableStateOf(false) }
        Column(
            Modifier.align(Alignment.TopCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // UIAUDIT P0-3: the avatar's tap had no indication and no tick, so it was the one silent control up here.
            val topView = androidx.compose.ui.platform.LocalView.current
            Box(
                Modifier.size(HomeMotion.avatar)
                    .onGloballyPositioned {
                        topPlace(it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f))
                    }
                    .then(
                        if (landed) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.cd_names),
                            ) { dev.pocketagent.appui.glass.tick(topView); menu = !menu }
                        } else Modifier
                    ),
            ) {
                NameMenu(
                    status = status,
                    onDismiss = { menu = false },
                    rename = { menu = false; onRename() },
                    visible = menu,
                    onLook = onLook,
                    ctxApp = LocalContext.current.applicationContext,
                )
            }
            Box(Modifier.heightIn(min = 24.dp).graphicsLayer { val k = landing.value; alpha = k; scaleX = 0.9f + 0.1f * k; scaleY = scaleX }) {
                if (landed) BasicText(
                    agentName(),
                    Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.cd_names)) { menu = !menu }
                        .liquidGlass(backdrop, RoundedCornerShape(50), film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.caption, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Compact single-row ChatTopBar component (also used by navigation/look tests, <= 52dp bar height). */
@Composable
fun ChatTopBar(
    title: String,
    onBack: () -> Unit,
    onOpenDrawer: () -> Unit,
    onOpenLook: () -> Unit,
    backdrop: Backdrop? = null,
) {
    val t = tint
    Row(
        Modifier.testTag("chat_top_bar")
            .fillMaxWidth()
            .statusBarsPadding()
            .heightIn(max = 52.dp)
            .padding(horizontal = Space.l, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundGlassButton(Glyph.Menu, stringResource(R.string.cd_conversations), backdrop ?: com.kyant.backdrop.backdrops.rememberLayerBackdrop()) {
            onOpenDrawer()
        }
        Box(Modifier.weight(1f).padding(horizontal = Space.s), contentAlignment = Alignment.Center) {
            BasicText(
                title,
                Modifier.clickable(role = Role.Button, onClick = onOpenLook)
                    .liquidGlass(backdrop, RoundedCornerShape(50), film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold),
            )
        }
        RoundGlassButton(Glyph.Back, stringResource(R.string.cd_back), backdrop ?: com.kyant.backdrop.backdrops.rememberLayerBackdrop(), onClick = onBack)
    }
}

/** Tapping the name: status summary, Edit Name, and Change Look. */
@Composable
internal fun NameMenu(
    status: Triple<String, Color, String>,
    onDismiss: () -> Unit,
    rename: () -> Unit,
    visible: Boolean,
    ctxApp: android.content.Context,
    onLook: () -> Unit = {},
) {
    val look = remember(ctxApp) { LookPrefs(ctxApp) }
    var currentLook by remember(look) { mutableStateOf(look.look) }
    androidx.compose.runtime.DisposableEffect(ctxApp) {
        val prefs = ctxApp.getSharedPreferences("pocket_agent_look", android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            currentLook = look.look
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val onPick = onLook
    val t = tint
    val density = LocalDensity.current
    val gap = with(density) { Space.s.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val shape = RoundedCornerShape(Radius.card)
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    MenuPopup(
        visible = visible,
        onDismissRequest = onDismiss,
        reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion(),
        origin = TransformOrigin(.5f, 0f),
        positioner = positionedAt { anchor, _, _, popup ->
            IntOffset(anchor.center.x - popup.width / 2, anchor.bottom + gap - padPx)
        },
    ) {
        Box(Modifier.padding(shadowPad)) {
            Column(
                Modifier.width(228.dp)
                    .softMenuShadow(Radius.card, t.dark)
                    .clip(shape)
                    .background(if (t.dark) t.card else t.card.copy(alpha = .97f))
                    .border(0.5.dp, rimColor, shape)
                    .padding(vertical = 5.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(Space.s).clip(CircleShape).background(status.second))
                        Spacer(Modifier.width(Space.s))
                        BasicText(status.first, style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
                    }
                    BasicText(
                        status.third,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
                    )
                }
                Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().height(0.5.dp).background(t.line))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = rename)
                        .padding(horizontal = 18.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(stringResource(R.string.name_edit), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                    GlyphIcon(Glyph.Pencil, t.secondaryLabel, size = IconSize.small, weight = IconStroke.regular)
                }
                Box(Modifier.padding(horizontal = 18.dp).fillMaxWidth().height(0.5.dp).background(t.line))
                Box {
                    var picking by remember { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(role = Role.Button) { picking = !picking }
                                .padding(horizontal = 18.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            BasicText(stringResource(R.string.name_look), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                            GlyphIcon(Glyph.Palette, t.secondaryLabel, size = IconSize.small, weight = IconStroke.regular)
                        }
                        if (picking) {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = Space.xs)) {
                                LOCALE_LOOKS.forEach { s ->
                                    val on = currentLook == s
                                    Row(
                                        Modifier.fillMaxWidth().clickable(role = Role.Button) { look.look = s; currentLook = s; onPick() }.padding(vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PocketPicture(s, Space.xxl)
                                        BasicText(lookName(s, ctxApp), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                                        if (on) GlyphIcon(Glyph.Check, t.blue, size = IconSize.compact)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The looks 换形象 offers: states this build already ships, so every entry really changes the cat. */
val LOCALE_LOOKS = listOf(MascotState.Idle, MascotState.Peek, MascotState.Wave, MascotState.Thinking, MascotState.Sleep, MascotState.Working)

internal fun lookName(s: MascotState, context: android.content.Context? = null): String {
    val isZh = (context?.resources?.configuration?.locales?.get(0)?.language
        ?: java.util.Locale.getDefault().language).startsWith("zh")
    return when (s) {
        MascotState.Idle -> if (isZh) "日常待机" else "Idle"
        MascotState.Peek -> if (isZh) "探头张望" else "Peek"
        MascotState.Wave -> if (isZh) "挥手问好" else "Wave"
        MascotState.Thinking -> if (isZh) "托腮思考" else "Thinking"
        MascotState.PhonePickup, MascotState.PhoneUse -> if (isZh) "手机协作" else "Phone"
        MascotState.Working -> if (isZh) "专注干活" else "Working"
        MascotState.Sleep -> if (isZh) "安静小憩" else "Sleep"
        else -> s.name
    }
}
