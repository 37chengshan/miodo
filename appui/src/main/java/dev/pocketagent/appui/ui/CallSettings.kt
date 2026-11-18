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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Settings → 语音对话 (VOICE-UI2 #5). The spoken conversation's own page, next to the voice *input* page:
 * which voice the cat speaks in, a preview button, and the fallback to the system reading.
 *
 * It is deliberately separate from Settings → 语音输入 (VoicePage): tt's rule is that dictation and the call are
 * two features, so their settings must not be one screen either.
 */

/** What the cat sounds like. `stella` is DeepSeek's default voice (VOICE-CHAT §1); `tide` is its other one. */
enum class CallVoice(val id: String) { Stella("stella"), Tide("tide") }

/** Stored voice-call preferences. Separate file from the input settings: two features, two settings. */
class CallPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("pocket_agent_call", Context.MODE_PRIVATE)

    var voice: CallVoice
        get() = runCatching { CallVoice.valueOf(prefs.getString(KEY_VOICE, null) ?: "") }.getOrDefault(CallVoice.Stella)
        set(value) { prefs.edit().putString(KEY_VOICE, value.name).apply() }

    /** When DeepSeek's TTS cannot be used: read the lines with the phone's own voice instead. */
    var systemFallback: Boolean
        get() = prefs.getBoolean(KEY_FALLBACK, true)
        set(value) { prefs.edit().putBoolean(KEY_FALLBACK, value).apply() }

    companion object {
        const val KEY_VOICE = "voice"
        const val KEY_FALLBACK = "system_fallback"
    }
}

/**
 * The page. [onPreview] is the "试听" button: until W3's TTS lands it only plays a local placeholder, which is
 * why the row says so instead of pretending to have spoken.
 */
@Composable
internal fun CallSettingsPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val prefs = remember { CallPrefs(ctx) }
    var voice by remember { mutableStateOf(prefs.voice) }
    var fallback by remember { mutableStateOf(prefs.systemFallback) }
    var previewing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    GroupedPage(stringResource(R.string.settings_call), onBack) {
        Section(header = stringResource(R.string.call_settings_voice), footer = stringResource(R.string.call_settings_voice_footer)) {
            CallVoice.entries.forEachIndexed { i, v ->
                SettingRow(
                    stringResource(if (v == CallVoice.Stella) R.string.call_voice_stella else R.string.call_voice_tide),
                    sub = if (v == CallVoice.Stella) stringResource(R.string.call_voice_stella_why) else null,
                    last = i == CallVoice.entries.lastIndex,
                    chevron = false,
                    trailing = {
                        if (voice == v) GlyphIcon(Glyph.Check, t.blue, size = 18.dp, weight = 2.2.dp)
                    },
                    onClick = { voice = v; prefs.voice = v },
                )
            }
        }
        Section(footer = stringResource(R.string.call_settings_preview_footer)) {
            SettingRow(
                stringResource(R.string.call_settings_preview),
                sub = if (previewing) stringResource(R.string.call_settings_previewing) else null,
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
                    if (!previewing) {
                        // Placeholder until the TTS lands (W3): show the playing state for as long as a real
                        // preview would take, so the wiring and the layout can be reviewed.
                        previewing = true
                        scope.launch { delay(1_800); previewing = false }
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

/** The small on/off mark the settings rows use (a filled pill, no platform Switch so it matches the cards). */
@Composable
private fun SwitchDot(on: Boolean) {
    val t = tint
    Box(
        Modifier.size(width = 44.dp, height = 26.dp).clip(RoundedCornerShape(13.dp))
            .background(if (on) t.green else t.tertiaryFill).padding(horizontal = 3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(Modifier.size(20.dp).clip(CircleShape).background(if (on) t.card else t.card.copy(alpha = .9f)))
    }
}
