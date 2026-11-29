package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.queue.QueuedFollowUp
import dev.pocketagent.agent.queue.QueuedSource
import dev.pocketagent.appui.R

/**
 * What runs after the current task: the lines the owner sent while it was working (PORT-BACKLOG UI #3).
 *
 * After Mika's FollowUpTray (app/.../ui/FollowUpBar.kt, Apache-2.0, commit 6408516c): the queue sits right above
 * the field it came from, newest last, each line withdrawable until it starts. Differences: the line is already a
 * bubble in the conversation (EngineSession shows it when it is queued), so the tray is a compact strip in the
 * reply strip's language rather than a second set of bubbles; there is no steer arrow, because this engine has no
 * mid-run guidance yet. A claimed line is about to start and is no longer withdrawable, so it is not listed.
 */
@Composable
fun QueueTray(items: List<QueuedFollowUp>, onCancel: (String) -> Unit, onClear: () -> Unit, onEdit: (QueuedFollowUp) -> Unit = {}) {
    val waiting = items.filterNot { it.claimed }
    AnimatedVisibility(waiting.isNotEmpty(), enter = fadeIn(Physics.quick()) + expandVertically(Physics.fold()), exit = fadeOut(Physics.quick()) + shrinkVertically(Physics.fold())) {
        val t = tint
        val ctx = LocalContext.current
        val shape = RoundedCornerShape(Radius.group)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).clip(shape).background(t.card)
                .then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, shape))
                .animateContentSize(Physics.fold()),
        ) {
            Column(Modifier.weight(1f).padding(start = 14.dp, top = Space.s)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.queue_title, waiting.size), Modifier.weight(1f).semantics { heading() },
                        style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
                    if (waiting.size > 1) BasicText(stringResource(R.string.queue_clear),
                        Modifier.heightIn(min = Space.x3).clip(RoundedCornerShape(Radius.icon)).clickable(role = Role.Button, onClick = onClear)
                            .padding(horizontal = 10.dp, vertical = Space.s),
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                }
                Column(Modifier.heightIn(max = 144.dp).verticalScroll(rememberScrollState())) {
                    waiting.forEach { item ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            BasicText(item.text.lines().first(), Modifier.weight(1f)
                                // Your own line goes back into the field to be changed; a plan's line only runs or is dropped.
                                .then(if (item.source == QueuedSource.Scheduled) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.queue_edit)) { onEdit(item) })
                                .padding(vertical = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { onCancel(item.id) }
                                .semantics { contentDescription = ctx.getString(R.string.queue_cancel, item.text.lines().first().take(40)) },
                                contentAlignment = Alignment.Center) {
                                GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro, weight = IconStroke.bold)
                            }
                        }
                    }
                }
            }
        }
    }
}
