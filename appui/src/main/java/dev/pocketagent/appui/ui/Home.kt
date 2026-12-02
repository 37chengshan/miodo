package dev.pocketagent.appui.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import android.graphics.drawable.Drawable
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import dev.pocketagent.appui.ui.kit.MiodoButton
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.Mascot
import dev.pocketagent.appui.mascot.MascotState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.foundation.border
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/*
 * Home page and the flight into the conversation, ported from Poki iOS `Chat/HomeView.swift` (AGPL-3.0):
 * same sizes (picture 80 on home, 56 in the bar, buttons 48), same timings (flight .smooth 0.35 s, pills
 * fade/sink 14 and come back after the picture, name capsule after the picture; here springs gated on the flight's
 * position, see [HomeMotion]) and the same greeting type (Semibold 28, tracking -0.6, no gap between the lines).
 * Changed: our character instead of the bear; Android app icons; marquee re-implemented (Compose).
 */
object HomeMotion {
    val avatar = 72.dp
    val homeAvatar = 104.dp
    val button = 44.dp
    /**
     * The picture's flight between home and the bar: SwiftUI .smooth(0.35 s), a critically damped spring at 2.86 Hz
     * (stiffness 322). ζ 1 because the picture lands in a ring that must not be overshot.
     */
    fun <T> flight(): AnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 322f)

    /**
     * iOS waited 300 ms before the pills came back and the name capsule landed. Here the wait is a position, not a
     * time: the pills return once the picture has flown [pillsBackAt] of the way home, the capsule lands once it has
     * flown [capsuleAt] of the way up. Nothing is queued, so a retarget mid-flight never stacks a wait (D6), and a
     * faster or slower flight keeps the same choreography.
     */
    const val pillsBackAt = 0.25f
    const val capsuleAt = 0.8f
    /**
     * Home with the keyboard up keeps its pills over the field (AUDIT C9); coming back from a chat they wait for the
     * picture. Once out on home they stay out ([showing]), so dropping the keyboard does not make them blink while
     * the picture settles back down.
     */
    fun pillsWanted(home: Boolean, imeUp: Boolean, flight: Float, showing: Boolean = false): Boolean =
        home && (imeUp || showing || flight <= pillsBackAt)
    fun capsuleWanted(home: Boolean, flight: Float): Boolean = !home && flight >= capsuleAt
    /** Both move on the pop spring (small things arriving and leaving). */
    fun pills(): AnimationSpec<Float> = Physics.pop()
    fun landing(): AnimationSpec<Float> = Physics.pop()
    /** Pills move in dp per second; positive goes left. */
    const val topSpeed = 20f
    const val bottomSpeed = -18f
}

/** The round picture: our character on the pale portrait ground, cut at the chest like the bear. [still] = first frame only. */
@Composable
fun PocketPicture(state: MascotState, side: Dp, modifier: Modifier = Modifier, still: Boolean = false, onFinished: () -> Unit = {}) {
    val t = tint
    Box(
        modifier.size(side)
            .shadow(if (t.dark) 8.dp else 7.dp, CircleShape, ambientColor = t.blue.copy(alpha = .35f), spotColor = t.blue.copy(alpha = if (t.dark) .35f else .18f))
            .clip(CircleShape).background(t.portrait),
        contentAlignment = Alignment.TopCenter,
    ) {
        MascotBust(state, side, still, onFinished)
    }
}

/** The character zoomed and pushed down (per look, see [MascotCharacter.bustScale]) so a round frame cuts it at the chest. */
@Composable
fun MascotBust(state: MascotState, side: Dp, still: Boolean = false, onFinished: () -> Unit = {}) {
    val c = dev.pocketagent.appui.mascot.MascotLook.character
    Mascot(state, Modifier.requiredSize(side * c.bustScale).offset(y = side * c.bustDrop), description = "", still = still, onFinished = onFinished)
}

/** The greeting for the time of day (iOS HomeGreeting: morning from 5, afternoon from 11, evening from 18, late from 23). */
@Composable
fun HomeGreeting(modifier: Modifier = Modifier) {
    val t = tint
    val hour = remember { LocalTime.now().hour }
    val hello = stringResource(when (hour) { in 5..10 -> R.string.hello_morning; in 11..17 -> R.string.hello_afternoon; in 18..22 -> R.string.hello_evening; else -> R.string.hello_late })
    val ask = stringResource(R.string.home_ask, agentName())
    val user = LocalNames.current.user
    val greeting = if (user.isBlank()) hello else stringResource(when (hour) { in 5..10 -> R.string.hello_morning_named; in 11..17 -> R.string.hello_afternoon_named; in 18..22 -> R.string.hello_evening_named; else -> R.string.hello_late_named }, user)
    val style = TextStyle(fontSize = IosType.greeting, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.6f / 28f).em, textAlign = TextAlign.Center, lineHeight = 34.sp2())
    Column(modifier.semantics(mergeDescendants = true) { heading() }, horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(greeting, style = style.copy(color = t.greetingInk), maxLines = 2)
        BasicText(ask, style = style.copy(color = t.greetingSoft))
    }
}

private fun Int.sp2() = androidx.compose.ui.unit.TextUnit(this.toFloat(), androidx.compose.ui.unit.TextUnitType.Sp)

data class Shortcut(val pkg: String, val app: String, val action: String, val prompt: String, val brand: Long,
                    val key: String = ShortcutStore.normalize(prompt), val edited: Boolean = false) {
    val sentence: String get() = prompt
}

/** Every app a pill can name, both languages: the examples' apps. */
val knownApps: List<Shortcut> by lazy { (shortcuts("zh") + shortcuts("en")).distinctBy { it.pkg } }

fun shortcuts(lang: String): List<Shortcut> = if (lang.startsWith("zh")) listOf(
    Shortcut("com.tencent.mm", "微信", "发消息", "用微信发一条消息给{联系人}：{内容}", 0xFF07C160),
    Shortcut("com.taobao.taobao", "淘宝", "查物流", "打开淘宝，看看我最近一单的物流到哪了", 0xFFFF5000),
    Shortcut("com.dianping.v1", "大众点评", "找附近餐厅", "用大众点评找附近评分高的餐厅", 0xFFFF6633),
    Shortcut("com.sankuai.meituan.takeoutnew", "美团外卖", "点外卖", "打开美团外卖，帮我看看附近有什么好吃的", 0xFFFFC300),
    Shortcut("com.xunmeng.pinduoduo", "拼多多", "查订单", "打开拼多多，看看我的订单到哪了", 0xFFE02E24),
    Shortcut("com.xingin.xhs", "小红书", "搜攻略", "在小红书搜一下攻略：{关键词}", 0xFFFF2442),
    Shortcut("com.taobao.idlefish", "闲鱼", "看我的闲置", "打开闲鱼，看看我发布的闲置有没有新消息", 0xFFFFDA00),
    Shortcut("com.jingdong.app.mall", "京东", "查价格", "在京东查一下价格：{商品}", 0xFFE1251B),
    Shortcut("com.baidu.BaiduMap", "百度地图", "导航回家", "打开百度地图，导航回家", 0xFF3385FF),
    Shortcut("com.autonavi.minimap", "高德地图", "查路线", "打开高德地图，查一下路线，目的地是{目的地}", 0xFF0091FF),
) else listOf(
    Shortcut("com.Slack", "Slack", "Message teammate", "In Slack, tell {teammate} {message}", 0xFF4A154B),
    Shortcut("com.google.android.apps.messaging", "Messages", "Text someone", "In Messages, text {contact} {message}", 0xFF1A73E8),
    Shortcut("com.ubercab", "Uber", "Book a ride home", "In Uber, book a ride home", 0xFF000000),
    Shortcut("com.starbucks.mobilecard", "Starbucks", "Order my usual coffee", "In Starbucks, order my usual coffee", 0xFF00704A),
    Shortcut("com.google.android.keep", "Keep", "Add milk to my list", "In Keep, add milk to my list", 0xFFFBBC04),
    Shortcut("com.instagram.android", "Instagram", "Post today’s photo", "In Instagram, post today’s photo", 0xFFE1306C),
)

/** System Settings under the package names ROMs ship it as. */
internal fun isSettingsPackage(pkg: String): Boolean =
    pkg == "com.android.settings" || pkg.endsWith(".settings") && (pkg.startsWith("com.vivo") || pkg.startsWith("com.iqoo") || pkg.startsWith("com.miui") || pkg.startsWith("com.coloros") || pkg.startsWith("com.oplus") || pkg.startsWith("com.huawei") || pkg.startsWith("com.samsung"))

private class CachedIcon(val bitmap: ImageBitmap?)

private object AppIconCache {
    private val cache = ConcurrentHashMap<String, CachedIcon>()
    fun get(key: String): CachedIcon? = cache[key]
    fun put(key: String, bitmap: ImageBitmap?): ImageBitmap? {
        cache[key] = CachedIcon(bitmap)
        return bitmap
    }
}

/** The brand callers pass when they know nothing about the app. */
const val UNKNOWN_APP_BRAND = 0xFF0177FDL

/** The app's own icon when installed; otherwise a brand-coloured tile with its first letter. */
@Composable
fun AppIcon(pkg: String, name: String, brand: Long, size: Dp, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }.coerceAtLeast(1)
    val cacheKey = "$pkg@$px"
    val cached = remember(cacheKey) { AppIconCache.get(cacheKey) }
    var icon by remember(cacheKey) { mutableStateOf(cached?.bitmap) }
    // Motion fix: load & rasterise installed app icons off Main and share them across marquee copies,
    // eliminating the 100-160 ms main-thread PackageManager stall when returning to home (new_chat).
    LaunchedEffect(cacheKey) {
        if (cached != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            runCatching<Drawable> { ctx.packageManager.getApplicationIcon(pkg) }
                .getOrNull()?.toBitmap(px, px)?.asImageBitmap()
        }
        icon = AppIconCache.put(cacheKey, loaded)
    }
    val shape = RoundedCornerShape(size * 0.225f)
    if (icon != null) Image(BitmapPainter(icon!!), null, modifier.size(size).clip(shape))
    // M05: a Settings task whose icon cannot be read gets a gear, not the first letter of "设置" on a brand tile.
    else if (isSettingsPackage(pkg)) Box(modifier.size(size).clip(shape).background(Color(0xFF8E8E93)), contentAlignment = Alignment.Center) {
        GlyphIcon(Glyph.Gear, Color.White, size = size * 0.6f)
    }
    // An app that is not installed and has no name or brand of its own (the default blue) gets a neutral Lucide window,
    // not a blank blue square.
    else if (name.isBlank() || brand == UNKNOWN_APP_BRAND) Box(modifier.size(size).clip(shape).background(tint.tertiaryFill), contentAlignment = Alignment.Center) {
        GlyphIcon(Glyph.AppWindow, tint.secondaryLabel, size = size * 0.6f)
    }
    else Box(modifier.size(size).clip(shape).background(Color(brand)), contentAlignment = Alignment.Center) {
        // F9: the letter is sized to the tile, not to the text scale — at 2x font a caption-sized letter overflowed the
        // fixed 20dp tile and was cut. Dp.toSp() divides out the font scale, so it stays 55 % of the tile.
        val letter = with(LocalDensity.current) { (size * 0.55f).toSp() }
        BasicText(name.take(1), style = TextStyle(color = if (brand == 0xFFFFDA00 || brand == 0xFFFFC300 || brand == 0xFFFBBC04) Color(0xFF222222) else Color.White, fontSize = letter, fontWeight = FontWeight.Bold))
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ShortcutPill(s: Shortcut, backdrop: Backdrop?, pick: (String) -> Unit, act: ((Shortcut, Boolean) -> Unit)?, onMenu: (Boolean) -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val view = androidx.compose.ui.platform.LocalView.current
    var menu by remember { mutableStateOf(false) }
    Box {
    Row(
        Modifier.heightIn(min = 38.dp)
            .then(if (t.dark) Modifier.liquidGlass(backdrop, RoundedCornerShape(50), film = Color.White.copy(alpha = .04f), innerRim = Color.White.copy(alpha = .06f), highlight = null, lensHeight = 10.dp, lensAmount = 12.dp, interactive = false)
                // Light mode sits on plain white (tt 2026-11-18): each shortcut is its own card, tinted with its app's colour.
                else Modifier.brandCard(Color(s.brand), RoundedCornerShape(50)))
            .combinedClickable(source, indication = null, role = Role.Button,
                onLongClick = if (act != null) ({ haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); menu = true; onMenu(true) }) else null) { dev.pocketagent.appui.glass.tick(view); pick(s.prompt) }
            .padding(start = 9.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .semantics { contentDescription = s.app + ", " + s.action },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (s.pkg.isEmpty()) PocketPicture(MascotState.Idle, 20.dp) else AppIcon(s.pkg, s.app, s.brand, 20.dp)
        Row(Modifier.widthIn(max = 260.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (s.app.isNotEmpty()) BasicText(s.app, maxLines = 1, style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
            BasicText(s.action, maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = t.label.copy(alpha = .7f), fontSize = IosType.subheadline))
        }
    }
    if (act != null) PillMenu(menu = menu, onDismiss = { menu = false; onMenu(false) }, edit = { menu = false; act(s, true) }, forget = { menu = false; act(s, false) })
    }
}

/** Long press on a pill: Edit, Forget — a small card above the pill. */
@Composable
private fun PillMenu(menu: Boolean, onDismiss: () -> Unit, edit: () -> Unit, forget: () -> Unit) {
    val t = tint
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    MenuPopup(
        visible = menu,
        onDismissRequest = onDismiss,
        reduceMotion = rememberReducedMotion(),
        // Above the pill and level with its left edge: it grows out of the pill it belongs to.
        origin = androidx.compose.ui.graphics.TransformOrigin(0f, 1f),
        positioner = positionedAt { anchor, window, _, popup ->
            val minX = -padPx
            val maxX = (window.width - popup.width + padPx).coerceAtLeast(minX)
            IntOffset((anchor.left - padPx).coerceIn(minX, maxX), (anchor.top - popup.height + padPx - gap).coerceAtLeast(0))
        },
    ) {
        val shape = RoundedCornerShape(Radius.card)
        Box(Modifier.padding(shadowPad)) {
            Column(
                Modifier.width(204.dp)
                    .softMenuShadow(Radius.card, t.dark)
                    .clip(shape)
                    .background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f))
                    .border(0.5.dp, rimColor, shape)
                    .padding(vertical = 4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = edit)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.shortcut_edit), Modifier.weight(1f),
                        style = TextStyle(color = t.label, fontSize = IosType.body))
                    GlyphIcon(Glyph.Pencil, t.secondaryLabel, size = IconSize.small, weight = IconStroke.regular)
                }
                Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = forget)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.shortcut_forget), Modifier.weight(1f),
                        style = TextStyle(color = t.redInk, fontSize = IosType.body))
                    GlyphIcon(Glyph.Cross, t.redInk, size = IconSize.small, weight = IconStroke.regular)
                }
            }
        }
    }
}

/**
 * One row that goes by on its own, slowly and without an end, and that a finger drags (iOS `Marquee`, after
 * nainamaharjan/MarqueeSwiftUI, MIT: speed eases toward target with velocity += (target - velocity) * dt * 3;
 * content laid out several times over and the position wraps by one content width). Ends fade over 52 dp, the only
 * fade on the rows (UIREVIEW3: a second one on [ShortcutRows] still left half a pill showing at the sides).
 */
@Composable
private fun Marquee(speed: Float, start: Dp, running: Boolean, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    var offset by remember { mutableFloatStateOf(with(density) { start.toPx() }) }
    var width by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    // A finger resting on a pill holds the row still, so a long press lands on the pill it began on.
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var velocity = 0f
        var last = 0L
        val target = with(density) { speed.dp.toPx() }
        while (true) withFrameNanos { now -> // ambient: marquee clock
            if (last != 0L) {
                val dt = ((now - last) / 1e9f).coerceAtMost(0.1f)
                if (held) velocity = 0f else velocity += ((if (dragging) 0f else target) - velocity) * dt * 3f
                if (!dragging && !held) offset += velocity * dt
                if (width > 0f) offset = ((offset % width) + width) % width
            }
            last = now
        }
    }
    val fade = with(density) { 52.dp.toPx() }
    val pageBg = tint.page
    // Copies sit side by side and the position wraps by one copy width, so the row needs ceil(viewport / copy) + 1
    // of them to cover the viewport at every wrap offset — two on a phone, not a fixed three. A copy's width is only
    // known after measuring, so the count starts at two and is corrected from the measure pass (once per width).
    var copies by remember { mutableIntStateOf(2) }
    Layout(
        content = { repeat(copies) { Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(end = 8.dp)) { content() } } },
        modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp).clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); held = true
                    do { val e = awaitPointerEvent(PointerEventPass.Initial) } while (e.changes.any { it.pressed })
                    held = false
                }
            }
            .pointerInput(Unit) { detectHorizontalDragGestures(onDragStart = { dragging = true }, onDragEnd = { dragging = false }, onDragCancel = { dragging = false }) { _, dx -> offset -= dx } }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val edge = (fade / size.width.coerceAtLeast(1f)).coerceIn(0.01f, 0.25f)
                drawRect(
                    Brush.horizontalGradient(
                        0f to Color.Transparent,
                        edge * 0.45f to Color.Black.copy(alpha = 0.4f),
                        edge to Color.Black,
                        1f - edge to Color.Black,
                        1f - edge * 0.45f to Color.Black.copy(alpha = 0.4f),
                        1f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
                // Soft page-tinted edge veil guarantees smooth edge fading in both light and dark modes.
                drawRect(
                    Brush.horizontalGradient(
                        0f to pageBg,
                        edge * 0.85f to Color.Transparent,
                        1f - edge * 0.85f to Color.Transparent,
                        1f to pageBg,
                    ),
                )
            },
    ) { measurables, constraints ->
        val ps = measurables.map { it.measure(constraints.copy(minWidth = 0, maxWidth = Int.MAX_VALUE)) }
        val w = ps.first().width
        width = w.toFloat()
        if (w > 0) {
            val need = (ceil(constraints.maxWidth.toFloat() / w).toInt() + 1).coerceAtLeast(2)
            if (need != copies) copies = need
        }
        layout(constraints.maxWidth, ps.first().height) {
            // Copies sit still at whole-copy steps; the scroll is a layer translation read in the draw phase. No
            // relayout per frame, and the position is sub-pixel: rounding it to whole pixels made a slow row step
            // 0-1-0-1 px a frame on a 120 Hz screen, which reads as judder.
            ps.forEachIndexed { i, p -> p.placeWithLayer(i * w, 0) { translationX = -offset } }
        }
    }
}

/**
 * The home page's pills over the message field, laid out as AUDIT-G's settings say: [rows] rows (1–3) of
 * [shortcutRows]'s split, the first row carrying the marquee's own start offset so it scrolls from the left edge.
 * The first row is the one that moves fastest (it used to be "the larger half").
 */
@Composable
fun ShortcutRows(
    list: List<Shortcut>, backdrop: Backdrop?, running: Boolean, pick: (String) -> Unit,
    rows: Int = 2, perRow: Int = 0,
    act: ((Shortcut, Boolean) -> Unit)? = null,
) {
    // The rows stand still while a pill's menu is open, so the menu stays over its pill.
    var menuOpen by remember { mutableStateOf(false) }
    val running = running && !menuOpen
    val act = act?.let { a -> { s: Shortcut, edit: Boolean -> menuOpen = false; a(s, edit) } }
    val split = remember(list, rows, perRow) { shortcutRows(list, rows, perRow) }
    // F3 (11-29): a pill cut mid-word at the screen's side read as overflow; each row's Marquee fades its own ends.
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        split.forEachIndexed { i, row ->
            Marquee(if (i == 0) HomeMotion.topSpeed else HomeMotion.bottomSpeed, if (i == 0) 64.dp else 0.dp, running) {
                row.forEach { ShortcutPill(it, backdrop, pick, act) { menuOpen = it } }
            }
        }
    }
}

/** Standalone horizontal shortcut bar supporting empty state fallback, tap, and long-press forget. */
@Composable
fun ShortcutsBar(
    shortcuts: List<Shortcut>,
    onSelect: (Shortcut) -> Unit,
    onForget: (Shortcut) -> Unit = {},
    backdrop: Backdrop? = null,
) {
    if (shortcuts.isEmpty()) return
    ShortcutRows(
        list = shortcuts,
        backdrop = backdrop,
        running = false,
        pick = { prompt ->
            shortcuts.firstOrNull { it.prompt == prompt }?.let(onSelect)
        },
        rows = 1,
        act = { s, edit -> if (!edit) onForget(s) },
    )
}

/** A shortcut card on white: a light wash of the app's colour, a matching hairline, a soft lift. */
internal fun Modifier.brandCard(brand: Color, shape: androidx.compose.ui.graphics.Shape): Modifier =
    this.shadow(3.dp, shape, ambientColor = brand.copy(alpha = .25f), spotColor = brand.copy(alpha = .25f))
        .clip(shape)
        .background(brand.copy(alpha = .10f).compositeOver(Color.White))
        .border(1.dp, brand.copy(alpha = .24f), shape)

/**
 * Dialog that fills `{slot}` placeholders in a shortcut prompt before inserting or sending.
 * Automatically requests focus on the first slot input when shown.
 */
@Composable
fun TaskFillDialog(
    template: String,
    onConfirm: (String) -> Unit = {},
    onFill: ((String) -> Unit)? = null,
    onFillAndSend: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val t = tint
    val slots = remember(template) { ShortcutTemplate.slots(template) }
    val values = remember(template) { mutableStateMapOf<String, String>() }
    val firstFocus = remember { FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val allFilled = slots.all { values[it].orEmpty().isNotBlank() }
    val insertHandler: (String) -> Unit = onFill ?: onConfirm

    LaunchedEffect(template) {
        if (slots.isNotEmpty()) {
            runCatching { firstFocus.requestFocus() }
            keyboard?.show()
        }
    }

    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(Radius.card)
        Column(
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(t.card)
                .padding(Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            BasicText(
                androidx.compose.ui.res.stringResource(R.string.shortcut_fill_title),
                style = TextStyle(color = t.label, fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
            )
            BasicText(
                template,
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
            )
            slots.forEachIndexed { index, slot ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BasicText(slot, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption, fontWeight = FontWeight.Medium))
                    Box(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(Radius.row))
                            .background(t.fill)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        SoftField(
                            value = values[slot].orEmpty(),
                            onValueChange = { values[slot] = it },
                            modifier = if (index == 0) Modifier.fillMaxWidth().focusRequester(firstFocus) else Modifier.fillMaxWidth(),
                            hint = androidx.compose.ui.res.stringResource(R.string.shortcut_fill_missing, slot),
                            hintColor = t.homePlaceholder,
                            singleLine = true,
                            textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                imeAction = if (index == slots.lastIndex) androidx.compose.ui.text.input.ImeAction.Done else androidx.compose.ui.text.input.ImeAction.Next,
                            ),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MiodoButton(
                    text = androidx.compose.ui.res.stringResource(R.string.shortcut_fill_cancel),
                    leadingIcon = dev.pocketagent.appui.ui.Glyph.Cross,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    groundOverride = t.tertiaryFill,
                    inkOverride = t.label,
                )
                if (onFillAndSend != null) {
                    MiodoButton(
                        text = androidx.compose.ui.res.stringResource(R.string.shortcut_fill_insert),
                        leadingIcon = dev.pocketagent.appui.ui.Glyph.Plus,
                        onClick = { insertHandler(ShortcutTemplate.fill(template, values)) },
                        modifier = Modifier.weight(1f),
                        enabled = allFilled,
                        groundOverride = t.tertiaryFill,
                        inkOverride = t.label,
                    )
                    MiodoButton(
                        text = androidx.compose.ui.res.stringResource(R.string.shortcut_fill_confirm),
                        leadingIcon = dev.pocketagent.appui.ui.Glyph.Check,
                        onClick = { onFillAndSend(ShortcutTemplate.fill(template, values)) },
                        modifier = Modifier.weight(1.2f),
                        enabled = allFilled,
                    )
                } else {
                    MiodoButton(
                        text = androidx.compose.ui.res.stringResource(R.string.shortcut_fill_confirm),
                        leadingIcon = dev.pocketagent.appui.ui.Glyph.Check,
                        onClick = { insertHandler(ShortcutTemplate.fill(template, values)) },
                        modifier = Modifier.weight(1.2f),
                        enabled = allFilled,
                    )
                }
            }
        }
    }
}
