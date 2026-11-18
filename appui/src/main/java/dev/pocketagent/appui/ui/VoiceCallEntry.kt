package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import com.kyant.backdrop.Backdrop

/**
 * The spoken conversation's own entry (VOICE-UI2 #2), beside the message field on both pages.
 *
 * It is deliberately **not** the field's microphone: that one dictates into the draft, this one opens a full
 * spoken call. A phone glyph plus the short label "语音对话" says which is which, and the two never share a tappable
 * area.
 *
 * [busy] is set while the recording bar holds the microphone: the entry then cannot be pressed and announces why
 * ([stateDescription] for TalkBack, and the same sentence as the tooltip-ish line under it).
 */
@Composable
fun VoiceCallEntry(backdrop: Backdrop?, busy: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val t = tint
    val label = stringResource(R.string.cd_voice_call)
    val enabled = busy == null
    // 48 dp: the minimum touch target, and the same box on the home page and in the chat.
    Box(
        modifier.size(48.dp).clip(CircleShape)
            // FIX3 ②: over a task card the glass was invisible and the handset looked pasted on its text. An
            // opaque card ground under the glass keeps it legible on any surface.
            .background(t.card, CircleShape)
            .liquidGlass(backdrop, CircleShape, film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius,
                innerRim = Chrome.innerRim, highlight = null, interactive = false)
            .chromeEdge(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics {
                contentDescription = label
                if (!enabled && busy != null) stateDescription = busy
            },
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(Glyph.Phone, t.label.copy(alpha = if (enabled) 1f else .35f), size = 20.dp, weight = 2.dp)
    }
}

/**
 * Whether the entry has to move above the field: a very large font (2×), or too little width, leaves no room
 * beside the field. Both are read from the layout, not from a flag, so a rotation or a font change is handled too.
 */
internal fun callEntryMovesAbove(widthDp: Float, fontScale: Float): Boolean = fontScale >= 1.6f || widthDp < 320f
