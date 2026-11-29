package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.voice.AsrProviders
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings

/*
 * AUDIT-H #5 (the coordinator's call): the first time the owner records with **cloud** recognition, say so once,
 * before the bar starts — where the audio goes, that it is not kept, and how to switch to the on-device model.
 *
 * Asked once and remembered: the answer is the setting itself (Cloud / OnDevice), so 设置 > 语音输入 stays the place
 * to change it later. On-device recognition never shows this card, because nothing leaves the phone.
 */

/** Whether the owner has already been told (and answered). Stored beside the other voice preferences. */
class CloudNoticePrefs(context: Context) {
    private val store = PrefsKeyValueStore(
        context.applicationContext.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE),
    )

    /** True once the card has been answered — either "continue" or "use the on-device model". */
    var answered: Boolean
        get() = store.get(KEY) == "1"
        set(v) { store.put(KEY, if (v) "1" else "0") }

    companion object { const val KEY = "cloud_notice_answered" }
}

/**
 * Whether the card has to be shown before this take: the chosen mode sends audio to a cloud service (Auto does
 * when it is configured) and the owner has not answered yet. On-device never asks.
 */
fun needsCloudNotice(settings: VoiceSettings, answered: Boolean): Boolean =
    !answered && when (settings.mode) {
        VoiceMode.OnDevice -> false
        VoiceMode.Cloud, VoiceMode.Auto -> true
    }

/** The provider's name as the owner would recognise it ("DeepSeek"). */
fun cloudProviderName(settings: VoiceSettings): String = AsrProviders.spec(settings.provider).label

/**
 * The one card. [onContinue] keeps the cloud service (and records the answer); [onUseOnDevice] switches the mode to
 * the on-device model first, so the very take this tap asked for already keeps the audio on the phone.
 */
@Composable
fun CloudNoticeCard(onContinue: () -> Unit, onUseOnDevice: () -> Unit, onCancel: () -> Unit) {
    val theme = tint
    val ctx = LocalContext.current
    val providerName = remember {
        cloudProviderName(
            VoiceSettings(PrefsKeyValueStore(ctx.applicationContext.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE))),
        )
    }
    // Back or a tap outside is "not now", never consent to the cloud (UIAUDIT P0-6).
    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(theme.card).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                stringResource(R.string.cloud_notice_title),
                style = TextStyle(color = theme.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.height(10.dp))
            BasicText(
                stringResource(R.string.cloud_notice_body, providerName),
                style = TextStyle(color = theme.secondaryLabel, fontSize = IosType.subheadline, lineHeight = 20.sp, textAlign = TextAlign.Center),
            )
            Spacer(Modifier.height(18.dp))
            // Continue (the cloud service) is the big one; switching is the quiet alternative, not a trap.
            Box(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(CircleShape).background(theme.solid)
                    .clickable(role = Role.Button, onClick = onContinue),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(stringResource(R.string.cloud_notice_continue),
                    style = TextStyle(color = theme.onSolid, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
            }
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onUseOnDevice),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(stringResource(R.string.cloud_notice_on_device),
                    style = TextStyle(color = theme.blueText, fontSize = 16.sp, fontWeight = FontWeight.Medium))
            }
        }
    }
}
