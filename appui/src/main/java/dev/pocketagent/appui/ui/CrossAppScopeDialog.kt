package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.appui.R

/** The phone's name for [pkg]; the package itself when the phone has no such app. */
internal fun systemLabel(ctx: android.content.Context, pkg: String): String = runCatching {
    ctx.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() }
}.getOrDefault(pkg)

@Composable
internal fun CrossAppScopeDialog(
    prompt: CrossAppPrompt,
    onApprove: (String) -> Unit,
    onDecline: (String) -> Unit,
) {
    val t = tint
    val ctx = LocalContext.current
    val deny = { onDecline(prompt.requestId) }
    Dialog(onDismissRequest = deny, properties = DialogProperties(dismissOnClickOutside = false)) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(t.card)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BasicText(
                stringResource(R.string.cross_app_scope_title), Modifier.semantics { heading() },
                style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold),
            )
            BasicText(stringResource(R.string.cross_app_scope_detail),
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(t.fill).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                prompt.apps.forEach { app ->
                    // The phone's own name and icon for it: the title is the model's, and this is what the owner agrees to.
                    val name = remember(app.pkg) { systemLabel(ctx, app.pkg) }
                    Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppIcon(app.pkg, name, 0xFF0177FD, 32.dp)
                        BasicText(name, style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.Medium))
                    }
                }
            }
            MainButton(stringResource(R.string.cross_app_scope_allow), enabled = prompt.apps.isNotEmpty()) {
                onApprove(prompt.requestId)
            }
            dev.pocketagent.appui.ui.kit.MiodoButton(
                text = stringResource(R.string.cancel),
                leadingIcon = dev.pocketagent.appui.ui.Glyph.Cross,
                onClick = deny,
                modifier = Modifier.fillMaxWidth(),
                style = dev.pocketagent.appui.ui.kit.MiodoButtonStyle.Gray,
                shape = CircleShape,
            )
        }
    }
}
