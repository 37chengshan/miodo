package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import dev.pocketagent.voice.PlaybackState

/*
 * Settings → 语音对话 (VOICE-UI2 #5). The spoken conversation's own page, next to the voice *input* page:
 * which voice the cat speaks in, a preview button, and the fallback to the system reading.
 *
 * It is deliberately separate from Settings → 语音输入 (VoicePage): tt's rule is that dictation and the call are
 * two features, so their settings must not be one screen either.
 */

/** What the cat sounds like. `stella` is DeepSeek's default voice (VOICE-CHAT §1); `tide` is its other one. */
enum class CallVoice(val id: String) { Stella("stella"), Tide("tide") }

/**
 * Voice-call preferences, stored where the call reads them.
 *
 * Walkthrough 11-20: these lived in their own file while the call's TTS read [dev.pocketagent.voice.TtsSettings],
 * so picking a voice or turning off the fallback here changed nothing in a real call.
 */
class CallPrefs(context: Context) {
    private val tts = dev.pocketagent.voice.TtsInput.settings(context)

    var voice: CallVoice
        get() = CallVoice.entries.firstOrNull { it.id == tts.voice } ?: CallVoice.Stella
        set(value) { tts.voice = value.id }

    /** When DeepSeek's TTS cannot be used: read the lines with the phone's own voice instead. */
    var systemFallback: Boolean
        get() = tts.systemFallback
        set(value) { tts.systemFallback = value }
}

/** The page. "试听" speaks one line through the same engine, voice and fallback a call uses. */
@Composable
internal fun CallSettingsPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val prefs = remember { CallPrefs(ctx) }
    var voice by remember { mutableStateOf(prefs.voice) }
    var fallback by remember { mutableStateOf(prefs.systemFallback) }
    var previewing by remember { mutableStateOf(false) }
    var previewFailed by remember { mutableStateOf(false) }
    var playback by remember { mutableStateOf<dev.pocketagent.voice.Playback?>(null) }
    val line = stringResource(R.string.call_settings_preview_line, agentName())
    // Leaving the page stops the line; a preview has no business outliving the page that asked for it.
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { playback?.stop() } }
    LaunchedEffect(playback) {
        val p = playback ?: return@LaunchedEffect
        val end = p.state.first { it is PlaybackState.Done || it is PlaybackState.Stopped || it is PlaybackState.Failed }
        previewFailed = end is PlaybackState.Failed
        previewing = false
        playback = null
    }
    GroupedPage(stringResource(R.string.settings_call), onBack) {
        Section(header = stringResource(R.string.call_settings_voice), footer = stringResource(R.string.call_settings_voice_footer)) {
            CallVoice.entries.forEachIndexed { i, v ->
                SettingRow(
                    stringResource(if (v == CallVoice.Stella) R.string.call_voice_stella else R.string.call_voice_tide),
                    sub = if (v == CallVoice.Stella) stringResource(R.string.call_voice_stella_why) else null,
                    last = i == CallVoice.entries.lastIndex,
                    chevron = false,
                    trailing = {
                        if (voice == v) GlyphIcon(Glyph.Check, t.blue, size = IconSize.medium, weight = IconStroke.bold)
                    },
                    onClick = { voice = v; prefs.voice = v },
                )
            }
        }
        Section(footer = stringResource(R.string.call_settings_preview_footer)) {
            SettingRow(
                stringResource(R.string.call_settings_preview),
                sub = if (previewFailed) stringResource(R.string.call_settings_preview_failed) else null,
                last = true, chevron = false,
                trailing = {
                    BasicText(
                        stringResource(if (previewing) R.string.call_settings_previewing else R.string.call_settings_play),
                        Modifier.clip(CircleShape).background(t.blueSoft).padding(horizontal = 12.dp, vertical = 6.dp)
                            .semantics {
                                stateDescription = if (previewing) "playing" else "idle"
                            },
                        style = TextStyle(color = t.blueText, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold),
                    )
                },
                onClick = {
                    if (previewing) {
                        playback?.stop()
                    } else {
                        previewing = true
                        previewFailed = false
                        playback = dev.pocketagent.voice.TtsInput(ctx).speak(line, voice.id)
                    }
                },
            )
        }
        Section(header = stringResource(R.string.call_settings_fallback), footer = stringResource(R.string.call_settings_fallback_footer)) {
            SettingRow(
                stringResource(R.string.call_settings_system_voice),
                sub = stringResource(R.string.call_settings_system_voice_why),
                last = true, chevron = false,
                trailing = { SwitchDot(on = fallback) },
                onClick = { fallback = !fallback; prefs.systemFallback = fallback },
            )
        }
    }
}


