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
    /** Send the owner's sentence (this one, or the one this reply answered) again — C5. */
    val askAgain: (() -> Unit)? = null,
    /** Speak a reply with the phone's own voice. */
    val readAloud: (() -> Unit)? = null,
    /** Put the user's message back in the composer to edit and resend. */
    val editAndResend: (() -> Unit)? = null,
    /** Speak action entry alias when routed independently of reply footer. */
    val speak: (() -> Unit)? = null,
    /** Save prompt text into quick shortcuts on Home. */
    val saveAsShortcut: (() -> Unit)? = null,
)

/**
 * The long-press menu (Figma A, tt 11-28): a rounded card, each row its label on the left and its glyph on the
 * right, hairlines between rows. Only the actions this bubble really has are listed.
 */
@Composable
fun BubbleMenu(actions: BubbleActions, outgoing: Boolean = false, onDismiss: () -> Unit) {
    val t = tint
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val shape = RoundedCornerShape(Radius.row)
    // AUDIT-H-FIX1: every action its own glyph (Reply is not Share, Copy is not "edit").
    val items = bubbleMenuItems(actions)
    Column(
        Modifier
            // AUDIT-H-FIX1: as wide as its longest label needs, never more than MENU_MAX, with the page's 16 dp edge
            // kept by the positioner — a card, not a band across the screen.
            .width(IntrinsicSize.Max)
            .widthIn(min = MENU_MIN, max = MENU_MAX)
            .shadow(18.dp, shape, ambientColor = Color.Black.copy(alpha = .16f), spotColor = Color.Black.copy(alpha = .16f))
            .clip(shape).background(if (t.dark) Color(0xFF2C2C2E).copy(alpha = .97f) else Color.White.copy(alpha = .97f))
            .semantics { customActions = accessibilityActions(actions, onDismiss, ctx) },
    ) {
        items.forEachIndexed { i, (label, glyph, run) ->
            if (i > 0) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(if (t.dark) Color.White.copy(alpha = .12f) else t.line))
            Row(
                // The card sizes to its widest row (IntrinsicSize.Max), so filling it never asks for the whole popup
                // width — that made the menu a band again (AUDIT-H-FIX1 #1).
                Modifier.fillMaxWidth().clickable(role = Role.Button) { onDismiss(); run() }
                    .padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BasicText(stringResource(label), Modifier.weight(1f), maxLines = 1,
                    style = TextStyle(color = t.label, fontSize = IosType.body))
                GlyphIcon(glyph, t.secondaryLabel, size = IconSize.medium, weight = IconStroke.regular)
            }
        }
    }
}

/** Lazily samples anchor/hole bounds for scrim hole positioning. */
object BubbleMenu {
    fun <T> sampleHoleBounds(provider: () -> T): T = provider()
}

/**
 * The same actions as TalkBack custom actions, so the menu is reachable without a long-press gesture at all —
 * and so a screen reader hears what the long press can do instead of a bubble that appears to do nothing.
 */
fun accessibilityActions(
    actions: BubbleActions,
    onDismiss: () -> Unit = {},
    context: android.content.Context? = null,
): List<CustomAccessibilityAction> = buildList {
    fun label(resId: Int, fallback: String): String = context?.getString(resId) ?: fallback
    fun add(label: String, run: (() -> Unit)?) {
        if (run != null) add(CustomAccessibilityAction(label) { onDismiss(); run(); true })
    }
    add(label(R.string.a11y_bubble_reply, "Reply"), actions.reply)
    add(label(R.string.a11y_bubble_copy, "Copy"), actions.copy)
    add(label(R.string.a11y_bubble_select, "Select text"), actions.selectText)
    add(label(R.string.a11y_bubble_edit_resend, "Edit and resend"), actions.editAndResend)
    add(label(R.string.a11y_bubble_ask_again, "Ask again"), actions.askAgain)
    add(label(R.string.a11y_bubble_read_aloud, "Read aloud"), actions.readAloud)
    add(label(R.string.action_speak, "Speak"), actions.speak)
    add(label(R.string.a11y_bubble_save_shortcut, "Save as shortcut"), actions.saveAsShortcut)
    add(label(R.string.a11y_bubble_share, "Share"), actions.share)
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
        actions.editAndResend?.let { add(Triple(R.string.action_edit_resend, Glyph.Pencil, it)) }
        actions.askAgain?.let { add(Triple(R.string.reply_ask_again, Glyph.Retry, it)) }
        actions.readAloud?.let { add(Triple(R.string.reply_read_aloud, Glyph.Speaker, it)) }
        actions.speak?.let { add(Triple(R.string.action_speak, Glyph.Wave, it)) }
        actions.saveAsShortcut?.let { add(Triple(R.string.action_save_shortcut, Glyph.Bolt, it)) }
        actions.share?.let { add(Triple(R.string.bubble_share, Glyph.Share, it)) }
    }
