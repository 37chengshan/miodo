package dev.pocketagent.appui.ui

import kotlinx.coroutines.flow.first
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R

/*
 * A pill's Edit card (long press, Edit), after Poki iOS `ShortcutEditor.swift` (AGPL-3.0): the sentence a tap
 * puts in the message field and its app, Cancel and Save. The glass of the cards that ask, Save in the brand
 * blue; the app row opens in place to the choices. Beginning the sentence with an app's name picks that app;
 * picking another app puts its name at the start of the sentence in place of the old one's.
 */
@Composable
fun ShortcutEditor(shortcut: Shortcut, apps: List<Shortcut>, zh: Boolean, backdrop: Backdrop, onSave: (String, String?) -> Unit, onClose: () -> Unit) {
    val t = tint
    var sentence by remember { mutableStateOf(shortcut.prompt) }
    var pkg by remember { mutableStateOf(shortcut.pkg.ifEmpty { null }) }
    var choosing by remember { mutableStateOf(false) }
    // BCD-D D4: the card arrived on a spring but had no exit at all — Cancel, Save and the dimmed page removed it
    // in the very next frame. It now leaves the way it came and only then tells the page to drop it, so it is still
    // there while it fades. Opacity and transform only.
    var shown by remember { mutableStateOf(true) }
    var closing by remember { mutableStateOf(false) }
    val kState = animateFloatAsState(if (shown) 1f else 0f, if (shown) Physics.pop() else Physics.quick(), label = "editor")
    val k by kState
    val leave = { if (!closing) closing = true }
    // Dropped once it has actually left (the spring settled at 0), not after a guessed number of milliseconds.
    LaunchedEffect(closing) { if (closing) { shown = false; androidx.compose.runtime.snapshotFlow { kState.value }.first { it <= 0.001f }; onClose() } }
    // P1-6: system back closes the app picker first, then the editor, with the same fold as a tap outside.
    androidx.activity.compose.BackHandler { if (choosing) choosing = false else leave() }
    val app = apps.firstOrNull { it.pkg == pkg }
    Box(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = k }.background(Color.Black.copy(alpha = if (t.dark) .45f else .25f))
            .clickable(remember { MutableInteractionSource() }, null) { if (choosing) choosing = false else leave() })
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 24.dp).fillMaxWidth()
                .graphicsLayer { alpha = k; scaleX = .94f + .06f * k; scaleY = scaleX }
                .glassCard(RoundedCornerShape(Radius.card), backdrop).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(stringResource(R.string.shortcut_editor_title), style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(stringResource(R.string.shortcut_sentence), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                var focused by remember { mutableStateOf(false) }
                Box(Modifier.fillMaxWidth().focusRing(focused, RoundedCornerShape(Radius.row)).padding(horizontal = 14.dp, vertical = 12.dp)) {
                    SoftField(sentence, { s ->
                        sentence = s
                        // Beginning with an app's name picks that app.
                        ShortcutStore.leading(s, apps)?.let { pkg = it.first.pkg }
                    }, Modifier.fillMaxWidth(), singleLine = false, maxLines = 3, textStyle = TextStyle(color = t.label, fontSize = IosType.body), onFocus = { focused = it })
                }
            }
            // The app row; opens in place to the choices.
            Column(Modifier.clip(RoundedCornerShape(Radius.row)).background(t.fill)) {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { choosing = !choosing }.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BasicText(stringResource(R.string.shortcut_app), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                    if (app != null) AppIcon(app.pkg, app.app, app.brand, 22.dp)
                    BasicText(app?.app ?: stringResource(R.string.shortcut_no_app), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body))
                    GlyphIcon(Glyph.ArrowUp, t.tertiaryLabel, Modifier.graphicsLayer { rotationZ = if (choosing) 0f else 180f }, size = IconSize.micro, weight = IconStroke.thin)
                }
                AnimatedVisibility(choosing, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                        (listOf<Shortcut?>(null) + apps).forEach { a ->
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                sentence = ShortcutStore.sentenceFor(sentence, a?.pkg, apps, zh); pkg = a?.pkg; choosing = false
                            }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (a != null) AppIcon(a.pkg, a.app, a.brand, 22.dp) else Spacer(Modifier.size(22.dp))
                                BasicText(a?.app ?: stringResource(R.string.shortcut_no_app), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                                if (a?.pkg == pkg) GlyphIcon(Glyph.Check, t.blue, size = IconSize.medium)
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                EditorButton(stringResource(R.string.cancel), t.fill, t.label, Modifier.weight(1f), leave)
                val empty = sentence.isBlank()
                EditorButton(stringResource(R.string.save), if (empty) t.blue.copy(alpha = .4f) else t.blue, Color.White, Modifier.weight(1f)) { if (!empty) { onSave(sentence, pkg); leave() } }
            }
        }
    }
}

@Composable
private fun EditorButton(text: String, ground: Color, ink: Color, modifier: Modifier, onClick: () -> Unit) {
    BasicText(text, modifier.clip(RoundedCornerShape(50)).background(ground).clickable(role = Role.Button, onClick = onClick).padding(vertical = 13.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center))
}
