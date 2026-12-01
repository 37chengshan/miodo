package dev.pocketagent.appui.ui

import androidx.compose.ui.text.withStyle
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.mascot.MascotState

/*
 * AUDIT-H #3: Settings → 外观. Theme mode (follow the system / light / dark), the accent dot, and the picture's
 * size — with a live preview above the controls, so the choice is visible before leaving the page.
 *
 * Everything here goes through the same tokens the rest of the app uses: the page stays #EDEFF3 in light, the
 * cards stay white, and the dark mode stays the app's own glass. Nothing picks up another app's palette.
 */

/** Which theme the owner wants. [System] follows the phone; the other two pin it. */
enum class ThemeMode(val id: String) { System("system"), Light("light"), Dark("dark") }

/** The accents a dot can mean. The first is the app's own brand blue; the rest are hues, not another app's. */
enum class Accent(val id: String, val light: Long, val dark: Long) {
    Blue("blue", 0xFF0177FD, 0xFF4C9DFF),
    Green("green", 0xFF1FB86A, 0xFF3BD07F),
    Purple("purple", 0xFF7B5BF5, 0xFFA991FF),
    Orange("orange", 0xFFF2801F, 0xFFFFA45C),
    Pink("pink", 0xFFE8457C, 0xFFFF7AA5),
}

/** How big the picture is on the home screen. */
enum class AvatarSize(val id: String, val dp: Int) { Small("small", 64), Regular("regular", 80), Large("large", 96) }

/** Stored appearance preferences: the three choices above, and nothing else. */
class AppearancePrefs(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // M04: the theme can also be changed by saying so (the settings port writes the same file), so the page's
    // holder keeps its own snapshot of the store and follows it. Reads inside a composition therefore refresh
    // without a relaunch; the setter keeps the page's own behaviour (write the store, and the state in step).
    private val modeState = mutableStateOf(readMode())
    private val accentState = mutableStateOf(readAccent())
    private val avatarState = mutableStateOf(readAvatar())

    var mode: ThemeMode
        get() = modeState.value
        set(v) { modeState.value = v; prefs.edit().putString(K_MODE, v.id).apply() }

    var accent: Accent
        get() = accentState.value
        set(v) { accentState.value = v; prefs.edit().putString(K_ACCENT, v.id).apply() }

    var avatar: AvatarSize
        get() = avatarState.value
        set(v) { avatarState.value = v; prefs.edit().putString(K_AVATAR, v.id).apply() }

    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { changed, _ ->
        if (changed !== prefs) return@OnSharedPreferenceChangeListener
        modeState.value = readMode()
        accentState.value = readAccent()
        avatarState.value = readAvatar()
    }

    init { prefs.registerOnSharedPreferenceChangeListener(listener) }

    private fun readMode(): ThemeMode =
        runCatching { ThemeMode.entries.first { it.id == prefs.getString(K_MODE, null) } }.getOrDefault(ThemeMode.System)
    private fun readAccent(): Accent =
        runCatching { Accent.entries.first { it.id == prefs.getString(K_ACCENT, null) } }.getOrDefault(Accent.Blue)
    private fun readAvatar(): AvatarSize =
        runCatching { AvatarSize.entries.first { it.id == prefs.getString(K_AVATAR, null) } }.getOrDefault(AvatarSize.Regular)

    /** Whether the page should be dark, given what the phone currently says. */
    fun dark(systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.System -> systemDark
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }

    companion object {
        /** Shared with the settings port; one spelling, so the two cannot point at different files. */
        const val PREFS = "pocket_agent_look"
        const val K_MODE = "mode"
        const val K_ACCENT = "accent"
        const val K_AVATAR = "avatar"
    }
}

@Composable
internal fun AppearancePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { AppearancePrefs(ctx) }
    var mode by remember { mutableStateOf(prefs.mode) }
    var accent by remember { mutableStateOf(prefs.accent) }
    var avatar by remember { mutableStateOf(prefs.avatar) }
    var reasoningMode by remember { mutableStateOf(ReasoningDisplayMode.read(ctx)) }
    // The cat's little surprises (M13): the same switch the planner's delight.enabled writes.
    val delight = remember { dev.pocketagent.appui.mascot.DelightPrefs(dev.pocketagent.secrets.PrefsKeyValueStore(
        ctx.applicationContext.getSharedPreferences(dev.pocketagent.appui.mascot.DelightPrefs.PREFS, Context.MODE_PRIVATE))) }
    var delightOn by remember { mutableStateOf(delight.enabled) }
    val activeDark = tint.dark
    val dark = when (mode) { ThemeMode.System -> activeDark; ThemeMode.Light -> false; ThemeMode.Dark -> true }

    GroupedPage(stringResource(R.string.call_settings_appearance), onBack) {
        // The preview: a real (tiny) conversation in the chosen theme, not a mock image.
        AppearancePreview(dark = dark, accent = accent, avatar = avatar)

        // Which character lives in the box. Offered only once a second one is packed, so the page never shows a
        // choice of one. Each tile is the character itself (still frame); the ring says which one is chosen.
        val looks = remember { dev.pocketagent.appui.mascot.MascotLook.available(ctx) }
        if (looks.size >= 2) Section(header = stringResource(R.string.look_character)) {
            val chosen = dev.pocketagent.appui.mascot.MascotLook.character
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                looks.forEach { c ->
                    val on = c == chosen
                    val name = stringResource(characterName(c))
                    Column(Modifier.weight(1f).clickable(role = Role.Button) { dev.pocketagent.appui.mascot.MascotLook.set(ctx, c) }
                        .semantics(mergeDescendants = true) { selected = on }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(68.dp).clip(RoundedCornerShape(Radius.group)).background(tint.portrait)
                            .then(if (on) Modifier.border(2.5.dp, tint.blue, RoundedCornerShape(Radius.group)) else Modifier)) {
                            dev.pocketagent.appui.mascot.Mascot(MascotState.Idle, Modifier.fillMaxSize().padding(Space.xs),
                                description = name, still = true, character = c)
                        }
                        BasicText(name, Modifier.padding(top = 6.dp), maxLines = 1,
                            style = TextStyle(color = if (on) tint.label else tint.secondaryLabel, fontSize = IosType.footnote,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal))
                    }
                }
            }
        }

        Section(header = stringResource(R.string.look_mode), footer = stringResource(R.string.look_mode_footer)) {
            // kubai 020 (11-29): three-way picks are a segmented switch, not three rows with a tick.
            Box(Modifier.padding(Space.m)) {
                Tabs(ThemeMode.entries.map { m -> stringResource(when (m) { ThemeMode.System -> R.string.look_follow_system; ThemeMode.Light -> R.string.look_light; ThemeMode.Dark -> R.string.look_dark }) },
                    ThemeMode.entries.indexOf(mode)) { i -> val m = ThemeMode.entries[i]; mode = m; prefs.mode = m }
            }
        }

        Section(header = stringResource(R.string.look_accent)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Accent.entries.forEach { a ->
                    val on = a == accent
                    Box(
                        Modifier.size(34.dp).clip(CircleShape).background(Color(if (dark) a.dark else a.light))
                            .then(if (on) Modifier.border(3.dp, tint.label.copy(alpha = .55f), CircleShape) else Modifier)
                            .clickable(role = Role.Button) { accent = a; prefs.accent = a }
                            .semantics {
                                contentDescription = a.id
                                selected = on
                            },
                        contentAlignment = Alignment.Center,
                    ) { if (on) GlyphIcon(Glyph.Check, Color.White, size = IconSize.medium, weight = IconStroke.bold) }
                }
            }
        }

        Section(header = stringResource(R.string.look_avatar), footer = stringResource(R.string.look_avatar_footer)) {
            Box(Modifier.padding(Space.m)) {
                Tabs(AvatarSize.entries.map { s -> stringResource(when (s) { AvatarSize.Small -> R.string.look_avatar_small; AvatarSize.Regular -> R.string.look_avatar_regular; AvatarSize.Large -> R.string.look_avatar_large }) },
                    AvatarSize.entries.indexOf(avatar)) { i -> val s = AvatarSize.entries[i]; avatar = s; prefs.avatar = s }
            }
        }

        Section(header = stringResource(R.string.look_reasoning_mode), footer = stringResource(R.string.look_reasoning_mode_footer)) {
            Box(Modifier.padding(Space.m)) {
                Tabs(
                    ReasoningDisplayMode.entries.map { rm ->
                        stringResource(
                            when (rm) {
                                ReasoningDisplayMode.SingleLineTicker -> R.string.look_reasoning_stream
                                ReasoningDisplayMode.Expanded -> R.string.look_reasoning_expanded
                                ReasoningDisplayMode.Compact -> R.string.look_reasoning_compact
                            },
                        )
                    },
                    ReasoningDisplayMode.entries.indexOf(reasoningMode).coerceAtLeast(0),
                ) { i ->
                    val next = ReasoningDisplayMode.entries[i]
                    reasoningMode = next
                    ReasoningDisplayMode.write(ctx, next)
                }
            }
        }

        Section(footer = stringResource(R.string.look_delight_footer)) {
            val toggle = { delightOn = !delightOn; delight.enabled = delightOn }
            SettingRow(stringResource(R.string.look_delight), chevron = false, last = true, onClick = toggle,
                trailing = { SwitchDot(delightOn, stringResource(R.string.look_delight), toggle) })
        }
    }
}

/**
 * A small conversation that follows the three choices as they are tapped: page colour, a bubble in the chosen
 * accent, and the picture at the chosen size. It reads the same tokens as the real page.
 */
@Composable
private fun AppearancePreview(dark: Boolean, accent: Accent, avatar: AvatarSize) {
    val t = Tint(dark)
    val brand = Color(if (dark) accent.dark else accent.light)
    Column(
        Modifier.fillMaxWidth().padding(top = Space.l).clip(RoundedCornerShape(Radius.group)).background(t.page)
            .border(1.dp, t.line, RoundedCornerShape(Radius.group)).padding(Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            PocketPicture(MascotState.Idle, (avatar.dp * 0.4f).dp)
            BasicText(stringResource(R.string.look_preview_name), style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
        }
        // F2 (11-29): the chat as it really looks — the owner's line in a quiet white bubble, the finished status line,
        // the reply as plain text with no bubble; the accent shows where the app uses it (a link), not as a fill (UIREVIEW3).
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            BasicText(stringResource(R.string.look_preview_out), Modifier.clip(RoundedCornerShape(Radius.card))
                .background(t.card).padding(horizontal = Space.m, vertical = Space.s),
                style = TextStyle(color = t.label, fontSize = IosType.subheadline))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ThinkingDots(t.secondaryLabel, Modifier.padding(end = 8.dp), size = 18.dp, mode = DotMode.Done)
            BasicText(stringResource(R.string.think_done, 2), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
            GlyphIcon(Glyph.Chevron, t.secondaryLabel, Modifier.padding(start = 4.dp), size = IconSize.small, weight = IconStroke.regular)
        }
        val reply = stringResource(R.string.look_preview_in, stringResource(characterName(dev.pocketagent.appui.mascot.MascotLook.character)))
        val link = stringResource(R.string.look_preview_link)
        BasicText(androidx.compose.ui.text.buildAnnotatedString {
            append(reply); append(" ")
            withStyle(androidx.compose.ui.text.SpanStyle(color = brand, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)) { append(link) }
        }, style = TextStyle(color = t.label, fontSize = IosType.subheadline))
    }
}

internal fun characterName(c: dev.pocketagent.appui.mascot.MascotCharacter): Int = when (c) {
    dev.pocketagent.appui.mascot.MascotCharacter.Momo -> R.string.character_miodo
    dev.pocketagent.appui.mascot.MascotCharacter.Berry -> R.string.character_usagi
    dev.pocketagent.appui.mascot.MascotCharacter.Maple -> R.string.character_kitsu
    dev.pocketagent.appui.mascot.MascotCharacter.Cocoa -> R.string.character_kuma
}

/** AUDIT-H #4 (B5): which of the shipped looks the cat wears at rest. Idle when unset. */
class LookPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("pocket_agent_look", Context.MODE_PRIVATE)

    var look: dev.pocketagent.appui.mascot.MascotState
        get() = runCatching { dev.pocketagent.appui.mascot.MascotState.valueOf(prefs.getString("look", null) ?: "") }
            .getOrDefault(dev.pocketagent.appui.mascot.MascotState.Idle)
        set(v) { prefs.edit().putString("look", v.name).apply() }
}
