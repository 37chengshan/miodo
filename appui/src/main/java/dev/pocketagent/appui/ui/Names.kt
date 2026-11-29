package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R

/*
 * What the agent is called and what it calls you (tt 2026-11-17, backlog T10-f). Both are optional: an empty
 * agent name falls back to the app's (喵办 / Miodo), an empty one for you leaves the greeting as it was.
 * Kept on this phone only.
 */

/** One limit for the card and for 「你的名字就是…」: the value is validated before it reaches this store. */
const val MAX_NAME = dev.pocketagent.agent.settings.SettingId.NAME_MAX

class Names(context: Context) {
    private val prefs = context.getSharedPreferences(
        dev.pocketagent.appui.settings.SettingsKeys.NAMES, Context.MODE_PRIVATE,
    )
    var agent by mutableStateOf(prefs.getString(AGENT, "").orEmpty()); private set
    var user by mutableStateOf(prefs.getString(USER, "").orEmpty()); private set
    /** The first-launch card has been seen (saved or skipped). */
    var asked by mutableStateOf(prefs.getBoolean(ASKED, false)); private set

    /**
     * M04: a name can now also be changed by saying so (the settings port writes the same file). The card's own
     * state follows the store, so the greeting and the naming page show the new name without a relaunch.
     *
     * The listener is a field on purpose: SharedPreferences keeps its listeners weakly, and an inline lambda would
     * be collected while the value it reads is still wanted.
     */
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
        if (changed !== prefs) return@OnSharedPreferenceChangeListener
        when (key) {
            AGENT -> agent = changed.getString(key, "").orEmpty()
            USER -> user = changed.getString(key, "").orEmpty()
            ASKED -> asked = changed.getBoolean(key, false)
        }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(listener) }

    fun save(agent: String, user: String) {
        this.agent = agent.trim().take(MAX_NAME); this.user = user.trim().take(MAX_NAME); asked = true
        prefs.edit().putString(AGENT, this.agent).putString(USER, this.user).putBoolean(ASKED, true).apply()
    }
    fun skip() { asked = true; prefs.edit().putBoolean(ASKED, true).apply() }

    private companion object {
        const val AGENT = dev.pocketagent.appui.settings.SettingsKeys.NAMES_AGENT
        const val USER = dev.pocketagent.appui.settings.SettingsKeys.NAMES_USER
        const val ASKED = dev.pocketagent.appui.settings.SettingsKeys.NAMES_ASKED
    }
}

val LocalNames = staticCompositionLocalOf<Names> { error("no Names") }

@Composable
fun rememberNames(): Names { val ctx = LocalContext.current; return remember { Names(ctx.applicationContext) } }

/** The companion's name as shown: the owner's custom name, or the active character's name (Momo / Berry / Maple / Cocoa). */
@Composable
fun agentName(): String = LocalNames.current.agent.ifBlank { dev.pocketagent.appui.mascot.MascotLook.character.name }

/**
 * The names card: two rows over a dimmed page, Skip/Cancel and Save. The glass of the cards that ask
 * (approval), Save in the brand blue — as the iOS shortcut editor does it.
 */
@Composable
fun NamesCard(first: Boolean, backdrop: Backdrop, onClose: () -> Unit) {
    val t = tint
    val names = LocalNames.current
    var agent by remember { mutableStateOf(names.agent) }
    var user by remember { mutableStateOf(names.user) }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val kState = animateFloatAsState(if (shown) 1f else 0f, spring(1f, 400f), label = "names")
    val k by kState
    // P1-6: it folds away before it leaves (as ShortcutEditor), sits above the keyboard, and system back closes it.
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    LaunchedEffect(leaving) { leaving?.let { then -> shown = false; androidx.compose.runtime.snapshotFlow { kState.value }.first { it <= 0.001f }; then() } }
    val dismiss = { if (leaving == null) leaving = { if (first) names.skip(); onClose() } }
    androidx.activity.compose.BackHandler { dismiss() } // stays on while folding, so a second back is swallowed
    Box(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = k }.background(Color.Black.copy(alpha = if (t.dark) .45f else .25f))
            .clickable(remember { MutableInteractionSource() }, null, onClick = dismiss))
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp).fillMaxWidth()
                .graphicsLayer { alpha = k; scaleX = .94f + .06f * k; scaleY = scaleX }
                .glassCard(RoundedCornerShape(Radius.card), backdrop)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(stringResource(if (first) R.string.names_title_first else R.string.names_title), style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
            NameField(stringResource(R.string.names_agent), agent, dev.pocketagent.appui.mascot.MascotLook.character.name) { agent = it }
            NameField(stringResource(R.string.names_user), user, stringResource(R.string.names_user_hint), ImeAction.Done) { user = it }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CardButton(stringResource(if (first) R.string.names_skip else R.string.cancel), t.fill, t.label, Modifier.weight(1f), dismiss)
                CardButton(stringResource(R.string.save), t.blue, Color.White, Modifier.weight(1f)) { if (leaving == null) { names.save(agent, user); leaving = onClose } }
            }
        }
    }
}

@Composable
private fun NameField(label: String, value: String, hint: String, ime: ImeAction = ImeAction.Next, onValue: (String) -> Unit) {
    val t = tint
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(label, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        var focused by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxWidth().focusRing(focused, RoundedCornerShape(Radius.row)).padding(horizontal = 14.dp, vertical = 12.dp)) {
            SoftField(value, { onValue(it.take(MAX_NAME)) }, Modifier.fillMaxWidth(), hint = hint,
                textStyle = TextStyle(color = t.label, fontSize = IosType.body), onFocus = { focused = it },
                keyboardOptions = KeyboardOptions(imeAction = ime))
        }
    }
}

@Composable
private fun CardButton(text: String, ground: Color, ink: Color, modifier: Modifier, onClick: () -> Unit) {
    BasicText(text, modifier.clip(RoundedCornerShape(50)).background(ground).clickable(role = Role.Button, onClick = onClick).padding(vertical = 13.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
}
