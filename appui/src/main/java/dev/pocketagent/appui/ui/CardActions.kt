package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.pressableScale

/**
 * U25 (tt 12-02): one shape for every action on a card — an icon and a short word, all the same height and type, at
 * most one filled. tt: "有的字大有的字小，出错了不知道点哪个". The filled one is the step most likely next; the rest
 * are grey. Cards build a list of these instead of each drawing its own buttons.
 */
internal data class CardAct(
    val glyph: Glyph,
    val label: String,
    val primary: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** The card's action row; at most one [CardAct.primary] is drawn filled (a second one is drawn grey). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardActions(acts: List<CardAct>, modifier: Modifier = Modifier) {
    if (acts.isEmpty()) return
    val firstPrimary = acts.indexOfFirst { it.primary }
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        acts.forEachIndexed { i, a -> CardActionChip(a, filled = i == firstPrimary) }
    }
}

/** 36dp pill inside a 48dp touch target: 16dp icon + 13sp semibold word. */
@Composable
internal fun CardActionChip(a: CardAct, filled: Boolean = a.primary) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    val ground = if (filled) t.solid else t.tertiaryFill
    val ink = if (filled) t.onSolid else t.label
    Box(
        Modifier.heightIn(min = 48.dp)
            .clickable(source, null, enabled = a.enabled, role = Role.Button, onClick = a.onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(CHIP_H).pressableScale(source, shape = CircleShape).clip(CircleShape)
                .background(if (a.enabled) ground else ground.copy(alpha = .4f))
                .padding(start = 12.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GlyphIcon(a.glyph, if (a.enabled) ink else ink.copy(alpha = .55f), size = IconSize.compact, weight = IconStroke.regular)
            BasicText(a.label, maxLines = 1, style = TextStyle(color = if (a.enabled) ink else ink.copy(alpha = .55f),
                fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
        }
    }
}

internal val CHIP_H = 36.dp
