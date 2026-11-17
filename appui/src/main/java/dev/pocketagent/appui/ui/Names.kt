package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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

const val MAX_NAME = 20

class Names(context: Context) {
    private val prefs = context.getSharedPreferences("names", Context.MODE_PRIVATE)
    var agent by mutableStateOf(prefs.getString("agent", "").orEmpty()); private set
    var user by mutableStateOf(prefs.getString("user", "").orEmpty()); private set
    /** The first-launch card has been seen (saved or skipped). */
    var asked by mutableStateOf(prefs.getBoolean("asked", false)); private set

    fun save(agent: String, user: String) {
        this.agent = agent.trim().take(MAX_NAME); this.user = user.trim().take(MAX_NAME); asked = true
        prefs.edit().putString("agent", this.agent).putString("user", this.user).putBoolean("asked", true).apply()
    }
    fun skip() { asked = true; prefs.edit().putBoolean("asked", true).apply() }
}

val LocalNames = staticCompositionLocalOf<Names> { error("no Names") }

@Composable
fun rememberNames(): Names { val ctx = LocalContext.current; return remember { Names(ctx.applicationContext) } }

/** The agent's name as shown: the owner's choice, or the app's. */
@Composable
fun agentName(): String = LocalNames.current.agent.ifBlank { stringResource(R.string.agent_name) }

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
    val k by animateFloatAsState(if (shown) 1f else 0f, spring(1f, 400f), label = "names")
    val dismiss = { if (first) names.skip(); onClose() }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = k }.background(Color.Black.copy(alpha = if (t.dark) .45f else .25f))
            .clickable(remember { MutableInteractionSource() }, null, onClick = dismiss))
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp).fillMaxWidth()
                .graphicsLayer { alpha = k; scaleX = .94f + .06f * k; scaleY = scaleX }
                .glassCard(RoundedCornerShape(26.dp), backdrop)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(stringResource(if (first) R.string.names_title_first else R.string.names_title), style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
            NameField(stringResource(R.string.names_agent), agent, stringResource(R.string.agent_name)) { agent = it }
            NameField(stringResource(R.string.names_user), user, stringResource(R.string.names_user_hint), ImeAction.Done) { user = it }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CardButton(stringResource(if (first) R.string.names_skip else R.string.cancel), t.fill, t.label, Modifier.weight(1f), dismiss)
                CardButton(stringResource(R.string.save), t.blue, Color.White, Modifier.weight(1f)) { names.save(agent, user); onClose() }
            }
        }
    }
}

@Composable
private fun NameField(label: String, value: String, hint: String, ime: ImeAction = ImeAction.Next, onValue: (String) -> Unit) {
    val t = tint
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicText(label, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(t.fill).padding(horizontal = 14.dp, vertical = 12.dp)) {
            if (value.isEmpty()) BasicText(hint, style = TextStyle(color = t.tertiaryLabel, fontSize = IosType.body))
            BasicTextField(value, { onValue(it.take(MAX_NAME)) }, Modifier.fillMaxWidth(), singleLine = true,
                textStyle = TextStyle(color = t.label, fontSize = IosType.body), cursorBrush = SolidColor(t.blue),
                keyboardOptions = KeyboardOptions(imeAction = ime))
        }
    }
}

@Composable
private fun CardButton(text: String, ground: Color, ink: Color, modifier: Modifier, onClick: () -> Unit) {
    BasicText(text, modifier.clip(RoundedCornerShape(50)).background(ground).clickable(role = Role.Button, onClick = onClick).padding(vertical = 13.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
}
