package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R

/** Going back to the newest row: whether something new is there, and how. */
internal class Jump(val unseen: Boolean, val go: () -> Unit)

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
        enter = fadeIn(Physics.quick()) + scaleIn(Physics.pop(), initialScale = .6f),
        exit = fadeOut(Physics.quick()) + scaleOut(Physics.quick(), targetScale = .6f),
    ) {
        Row(
            Modifier.shadow(Elevation.card, CircleShape, ambientColor = Color.Black.copy(alpha = Elevation.floatingAlpha), spotColor = Color.Black.copy(alpha = Elevation.floatingAlpha))
                .clip(CircleShape)
                .background(t.card)
                .border(0.5.dp, t.line, CircleShape)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.jump_bottom), onClick = onClick)
                .padding(horizontal = if (label) 14.dp else 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(Glyph.ArrowUp, t.label, Modifier.graphicsLayer { rotationZ = 180f }, size = 18.dp)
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
