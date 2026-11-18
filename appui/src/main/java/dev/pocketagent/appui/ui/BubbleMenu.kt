package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion

/*
 * AUDIT-H #1: the bubble's long press — the menu (Reply / Copy / Select text / Share).
 *
 * The reaction row that Muse has was removed on tt's call: those emoji exist because the model reacts back, and this
 * app has no model in the conversation. A menu is honest about what it can do; an emoji row would not be.
 *
 * Only the *interaction pattern* is borrowed — the colours, radii and motion are this app's own (white card on the
 * #EDEFF3 page, brand blue for the pressed state, the same pop spring as every other menu in the app).
 */

/** What the menu can do; the page wires each to its own action. */
data class BubbleActions(
    val reply: (() -> Unit)? = null,
    val copy: (() -> Unit)? = null,
    val selectText: (() -> Unit)? = null,
    val share: (() -> Unit)? = null,
)

/** One row of the menu: a label and, where it helps, a short glyph. All four are always present. */
@Composable
fun BubbleMenu(actions: BubbleActions, onDismiss: () -> Unit) {
    val t = tint
    val shape = RoundedCornerShape(12.dp)
    // AUDIT-H-FIX1: four different glyphs. Reply used to share the up arrow with Share, and Copy borrowed the
    // pencil, so three of the four read as the same action.
    val items = bubbleMenuItems(actions)
    Column(
        Modifier
            // AUDIT-H-FIX1: it used to stretch the full width (a band across the screen). It now takes the width
            // its longest label needs, never more than MENU_MAX, with the page's 16 dp edge kept by the positioner.
            .widthIn(min = MENU_MIN, max = MENU_MAX)
            .shadow(14.dp, shape, ambientColor = Color.Black.copy(alpha = .18f), spotColor = Color.Black.copy(alpha = .18f))
            .clip(shape).background(if (t.dark) Color(0xFF2C2C2E) else Color.White)
            .semantics { customActions = accessibilityActions(actions, onDismiss) },
    ) {
        items.forEachIndexed { i, (label, glyph, run) ->
            Row(
                // No fillMaxWidth: it asked the parent for the whole popup width, which defeated the card's own
                // widthIn and made the menu a band again (AUDIT-H-FIX1 #1).
                Modifier.clickable(role = Role.Button) { onDismiss(); run() }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlyphIcon(glyph, t.secondaryLabel, size = 14.dp, weight = 2.dp)
                BasicText(stringResource(label), maxLines = 1,
                    style = TextStyle(color = t.label, fontSize = IosType.body))
            }
        }
    }
}

/**
 * The same four actions as TalkBack custom actions, so the menu is reachable without a long-press gesture at all —
 * and so a screen reader hears what the long press can do instead of a bubble that appears to do nothing.
 */
fun accessibilityActions(actions: BubbleActions, onDismiss: () -> Unit = {}): List<CustomAccessibilityAction> = buildList {
    fun add(label: String, run: (() -> Unit)?) {
        if (run != null) add(CustomAccessibilityAction(label) { onDismiss(); run(); true })
    }
    // Glossed here instead of at each call site: a label a screen reader reads must not need a Context to exist.
    add("Reply", actions.reply)
    add("Copy", actions.copy)
    add("Select text", actions.selectText)
    add("Share", actions.share)
}

/** AUDIT-H-FIX1: the menu's own width. Content-sized within these, so it reads as a card, not a band. */
val MENU_MIN = 200.dp
val MENU_MAX = 240.dp

/** The page edge the menu keeps from the screen, on whichever side it is aligned. */
val MENU_EDGE = 16.dp

/** What the menu shows, in order, as (label, glyph, action) — the shape the gate test checks for distinct icons. */
fun bubbleMenuItems(actions: BubbleActions): List<Triple<Int, Glyph, () -> Unit>> =
    buildList {
        actions.reply?.let { add(Triple(R.string.bubble_reply, Glyph.Reply, it)) }
        actions.copy?.let { add(Triple(R.string.bubble_copy, Glyph.Copy2, it)) }
        actions.selectText?.let { add(Triple(R.string.bubble_select, Glyph.TextCursor, it)) }
        actions.share?.let { add(Triple(R.string.bubble_share, Glyph.Share, it)) }
    }
