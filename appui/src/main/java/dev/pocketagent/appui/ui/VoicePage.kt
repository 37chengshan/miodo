package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.model.ApiKey
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.voice.AsrFlavor
import dev.pocketagent.voice.AsrProviderSpec
import dev.pocketagent.voice.AsrProviders
import dev.pocketagent.voice.DownloadPhase
import dev.pocketagent.voice.DownloadState
import dev.pocketagent.voice.ModelDownloader
import dev.pocketagent.voice.ModelFiles
import dev.pocketagent.voice.SenseVoiceModel
import dev.pocketagent.voice.VoiceKeys
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Preference controlling whether Voice Input & Voice Conversation use the new Variant A ASCII inline card
 * (default `true` in the refactored branch) or fall back to the classic compact bar & full-screen panel.
 */
object VoiceUiStylePref {
    const val KEY_ASCII_INLINE = "voice_ui_ascii_inline"
    const val KEY_WAVE_VARIANT = "voice_ui_wave_variant"

    fun isAsciiInlineEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ASCII_INLINE, true)

    fun setAsciiInlineEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ASCII_INLINE, enabled)
            .apply()
    }

    fun waveVariant(context: Context): VoiceWaveVariant =
        VoiceWaveVariant.fromWire(
            context.applicationContext
                .getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)
                .getString(KEY_WAVE_VARIANT, VoiceWaveVariant.Ascii.wire),
        )

    fun setWaveVariant(context: Context, variant: VoiceWaveVariant) {
        context.applicationContext
            .getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WAVE_VARIANT, variant.wire)
            .apply()
    }
}

/** Voice settings on this phone: mode/provider/address/model in prefs, the key in the secret store (`asr`). */
class VoicePrefs(context: Context) {
    private val app = context.applicationContext
    val settings = VoiceSettings(PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))
    private val secrets = ModelStorage.secrets(app)
    private val keys = VoiceKeys(secrets) { ModelStorage.settings(app).provider }

    val hasOwnKey: Boolean get() = keys.hasDedicatedKey()
    /** DeepSeek speech, a DeepSeek chat model and its key saved in ModelHub or legacy store. */
    fun sharesChatKey(spec: AsrProviderSpec): Boolean {
        if (spec.flavor != AsrFlavor.DeepSeek) return false
        val hubReady = runCatching {
            val st = ModelHub.of(app).state.value
            val mainAcc = st.account(st.roles.main?.accountId)
            (mainAcc?.providerId == Providers.DEEPSEEK && st.keyPresent[mainAcc.id] == true) ||
                st.accounts.any { it.providerId == Providers.DEEPSEEK && st.keyPresent[it.id] == true }
        }.getOrDefault(false)
        return hubReady || (ModelStorage.settings(app).provider == Providers.DEEPSEEK && secrets.has(SecretStore.LLM))
    }

    fun save(provider: String, url: String, model: String, key: String?) {
        val spec = AsrProviders.spec(provider)
        settings.provider = spec.id
        settings.baseUrl = url.ifBlank { spec.defaultBaseUrl }
        settings.model = model
        if (key != null) secrets.put(SecretStore.ASR, key.trim())
    }

    fun forgetKey() = secrets.remove(SecretStore.ASR)
}

/**
 * The one model download, outside any screen: it keeps going when the page is left, and coming back
 * shows where it is. Never started on its own; only the "Download" tap starts it.
 */
object VoiceModelDownload {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloader: ModelDownloader? = null
    private var job: Job? = null

    fun of(context: Context): ModelDownloader =
        downloader ?: ModelDownloader(ModelFiles.dir(context.applicationContext)).also { downloader = it }

    fun start(context: Context) {
        if (job?.isActive == true) return
        val d = of(context)
        job = scope.launch { runCatching { d.download() } }
    }

    fun cancel() { downloader?.cancel(); job?.cancel() }

    fun delete(context: Context) { cancel(); scope.launch { of(context).delete() } }
}

private enum class VoiceSub { Form, Provider }

@Composable
private fun voiceProviderName(spec: AsrProviderSpec) = if (spec.id == AsrProviders.CUSTOM) stringResource(R.string.mdl_custom) else spec.label

private fun voiceNoteOf(id: String) = when (id) {
    AsrProviders.DEEPSEEK -> R.string.voice_note_deepseek
    AsrProviders.OPENAI -> R.string.voice_note_openai
    AsrProviders.GROQ -> R.string.voice_note_groq
    AsrProviders.SILICONFLOW -> R.string.voice_note_siliconflow
    else -> R.string.voice_note_custom
}

private fun shownVoiceUrl(spec: AsrProviderSpec, saved: String): String =
    if (runCatching { AsrProviders.normalize(spec, "") }.getOrNull() == saved) "" else saved

@Composable
internal fun voiceModeName(mode: VoiceMode) = stringResource(when (mode) {
    VoiceMode.Auto -> R.string.voice_auto
    VoiceMode.Cloud -> R.string.voice_cloud
    VoiceMode.OnDevice -> R.string.voice_local
})

@Composable
internal fun VoicePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { VoicePrefs(ctx) }
    val s = prefs.settings
    val startSpec = remember { AsrProviders.spec(s.provider) }
    var mode by remember { mutableStateOf(s.mode) }
    var provider by remember { mutableStateOf(startSpec.id) }
    var url by remember { mutableStateOf(shownVoiceUrl(startSpec, s.baseUrl)) }
    var model by remember { mutableStateOf(s.model.takeUnless { it == startSpec.defaultModel }.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(prefs.hasOwnKey) }
    var saved by remember { mutableStateOf(false) }
    var asciiInline by remember { mutableStateOf(VoiceUiStylePref.isAsciiInlineEnabled(ctx)) }
    var waveVariant by remember { mutableStateOf(VoiceUiStylePref.waveVariant(ctx)) }
    var sub by remember { mutableStateOf(VoiceSub.Form) }
    val scope = rememberCoroutineScope()
    val changed = { saved = false }

    PushContent(sub, forward = sub != VoiceSub.Form, label = "voice") { page ->
        when (page) {
            VoiceSub.Provider -> VoiceProviderPicker(provider, { sub = VoiceSub.Form }) { spec ->
                val old = AsrProviders.spec(provider)
                if (url.isNotBlank() && runCatching { AsrProviders.normalize(old, url) == AsrProviders.normalize(old, "") }.getOrDefault(false)) url = ""
                if (model == old.defaultModel) model = ""
                provider = spec.id; changed(); sub = VoiceSub.Form
            }
            VoiceSub.Form -> VoiceForm(
                prefs = prefs,
                mode = mode,
                provider = provider,
                url = url,
                model = model,
                key = key,
                hasKey = hasKey,
                saved = saved,
                asciiInline = asciiInline,
                waveVariant = waveVariant,
                onBack = onBack,
                onMode = { m -> mode = m; s.mode = m },
                onAsciiInline = { next ->
                    asciiInline = next
                    VoiceUiStylePref.setAsciiInlineEnabled(ctx, next)
                },
                onWaveVariant = { next ->
                    waveVariant = next
                    VoiceUiStylePref.setWaveVariant(ctx, next)
                },
                onUrl = { url = it; changed() },
                onModel = { model = it; changed() },
                onKey = { key = it; changed() },
                openProvider = { sub = VoiceSub.Provider },
                onSave = {
                    val typed = key.ifBlank { null }
                    scope.launch {
                        withContext(Dispatchers.IO) { prefs.save(provider, url, model, typed) }
                        if (typed != null) hasKey = true
                        key = ""; saved = true
                    }
                },
                onForget = { scope.launch { withContext(Dispatchers.IO) { prefs.forgetKey() }; hasKey = false; changed() } },
            )
        }
    }
}

@Composable
private fun VoiceForm(
    prefs: VoicePrefs,
    mode: VoiceMode,
    provider: String,
    url: String,
    model: String,
    key: String,
    hasKey: Boolean,
    saved: Boolean,
    asciiInline: Boolean,
    waveVariant: VoiceWaveVariant,
    onBack: () -> Unit,
    onMode: (VoiceMode) -> Unit,
    onAsciiInline: (Boolean) -> Unit,
    onWaveVariant: (VoiceWaveVariant) -> Unit,
    onUrl: (String) -> Unit,
    onModel: (String) -> Unit,
    onKey: (String) -> Unit,
    openProvider: () -> Unit,
    onSave: () -> Unit,
    onForget: () -> Unit,
) {
    val t = tint
    val ctx = LocalContext.current
    val spec = AsrProviders.spec(provider)
    val endpoint = runCatching { AsrProviders.endpoint(spec, url.ifBlank { spec.defaultBaseUrl }) }.getOrNull()?.takeIf { Providers.isUsable(it) }
    val keyProblem = key.trim().takeIf { it.isNotEmpty() }?.let { ApiKey.problem(it) }
    val modelState by rememberModelSettings().state.collectAsState()
    val hubSharesDeepSeek = spec.flavor == AsrFlavor.DeepSeek && (
        (modelState.account(modelState.roles.main?.accountId)?.let {
            it.providerId == Providers.DEEPSEEK && modelState.keyPresent[it.id] == true
        } == true) ||
            modelState.accounts.any { it.providerId == Providers.DEEPSEEK && modelState.keyPresent[it.id] == true }
        )
    val legacyShares by produceState(false, spec.id) { value = withContext(Dispatchers.IO) { prefs.sharesChatKey(spec) } }
    val shares = hubSharesDeepSeek || legacyShares
    val download by VoiceModelDownload.of(ctx).progress.collectAsState()
    val installed = download.phase == DownloadPhase.Done || remember(download.phase) { ModelFiles.isInstalled(ctx) }
    var forgetArmed by remember { mutableStateOf(false) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current

    GroupedPage(stringResource(R.string.settings_voice), onBack) {
        Section(stringResource(R.string.voice_mode)) {
            ModeRow(VoiceMode.Auto, R.string.voice_auto_sub, mode, onMode)
            ModeRow(VoiceMode.Cloud, R.string.voice_cloud_sub, mode, onMode)
            ModeRow(VoiceMode.OnDevice, R.string.voice_local_sub, mode, onMode, last = true)
        }
        if (mode == VoiceMode.OnDevice && !installed) Footer(stringResource(R.string.voice_local_needed), t.amberInk)
        if (mode == VoiceMode.Cloud && !hasKey && key.isBlank() && !shares) Footer(stringResource(R.string.voice_cloud_needs_key), t.amberInk)

        if (mode != VoiceMode.OnDevice) {
            Section(stringResource(R.string.voice_service)) {
                SettingRow(stringResource(R.string.mdl_provider), value = voiceProviderName(spec), onClick = openProvider)
                FieldRow(stringResource(R.string.model_url), url, onUrl, hint = spec.defaultBaseUrl, keyboard = KeyboardType.Uri, last = spec.defaultModel == null)
                if (spec.defaultModel != null) FieldRow(stringResource(R.string.model_name), model, onModel, hint = spec.defaultModel.orEmpty(), last = true)
            }
            if (endpoint != null) Footer(stringResource(R.string.voice_request_to, endpoint))
            else Footer(stringResource(R.string.mdl_bad_address), t.red)
            Section {
                FieldRow(
                    stringResource(R.string.model_key),
                    key,
                    onKey,
                    hint = stringResource(when { hasKey -> R.string.model_key_saved; shares -> R.string.voice_key_shared_hint; else -> R.string.model_key_hint }),
                    secret = true,
                    last = true,
                    keyboard = KeyboardType.Password,
                )
            }
            when {
                keyProblem != null -> Footer(keyProblemText(keyProblem), t.red)
                shares && !hasKey -> Footer(stringResource(R.string.voice_key_shared))
                else -> Footer(stringResource(R.string.mdl_key_footer))
            }
            Spacer(Modifier.height(20.dp))
            MainButton(stringResource(if (saved) R.string.model_saved else R.string.save), enabled = !saved && endpoint != null && keyProblem == null) { focus.clearFocus(); onSave() }
            if (hasKey) Section {
                SettingRow(
                    stringResource(if (forgetArmed) R.string.mdl_forget_confirm else R.string.model_forget),
                    titleColor = t.red,
                    chevron = false,
                    last = true,
                    onClick = { if (forgetArmed) { forgetArmed = false; onForget() } else forgetArmed = true },
                )
            }
        }

        if (mode != VoiceMode.Cloud) {
            Section(stringResource(R.string.voice_local_model), footer = stringResource(R.string.voice_local_footer)) {
                LocalModelRow(download, installed, start = { VoiceModelDownload.start(ctx) }, cancel = { VoiceModelDownload.cancel() })
            }
            if (download.phase == DownloadPhase.Failed) Footer(stringResource(R.string.voice_failed), t.red)
            if (installed) {
                var deleteArmed by remember { mutableStateOf(false) }
                Section {
                    SettingRow(
                        stringResource(if (deleteArmed) R.string.voice_delete_confirm else R.string.voice_delete),
                        titleColor = t.red,
                        chevron = false,
                        last = true,
                        onClick = { if (deleteArmed) { deleteArmed = false; VoiceModelDownload.delete(ctx) } else deleteArmed = true },
                    )
                }
            }
        }

        Section(stringResource(R.string.voice_ui_style)) {
            SettingRow(
                stringResource(R.string.voice_ui_style_ascii),
                sub = stringResource(R.string.voice_ui_style_ascii_sub),
                chevron = false,
                trailing = if (asciiInline) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
                onClick = { onAsciiInline(true) },
            )
            SettingRow(
                stringResource(R.string.voice_ui_style_classic),
                sub = stringResource(R.string.voice_ui_style_classic_sub),
                chevron = false,
                last = true,
                trailing = if (!asciiInline) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
                onClick = { onAsciiInline(false) },
            )
        }
        if (asciiInline) {
            Section(stringResource(R.string.voice_wave_variant)) {
                SettingRow(
                    stringResource(R.string.voice_wave_variant_ascii),
                    sub = stringResource(R.string.voice_wave_variant_ascii_sub),
                    chevron = false,
                    trailing = if (waveVariant == VoiceWaveVariant.Ascii) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
                    onClick = { onWaveVariant(VoiceWaveVariant.Ascii) },
                )
                SettingRow(
                    stringResource(R.string.voice_wave_variant_pixel),
                    sub = stringResource(R.string.voice_wave_variant_pixel_sub),
                    chevron = false,
                    last = true,
                    trailing = if (waveVariant == VoiceWaveVariant.Pixel) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
                    onClick = { onWaveVariant(VoiceWaveVariant.Pixel) },
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ModeRow(m: VoiceMode, sub: Int, current: VoiceMode, onMode: (VoiceMode) -> Unit, last: Boolean = false) {
    val t = tint
    SettingRow(
        voiceModeName(m),
        sub = stringResource(sub),
        chevron = false,
        last = last,
        trailing = if (m == current) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
        onClick = { onMode(m) },
    )
}

@Composable
private fun LocalModelRow(state: DownloadState, installed: Boolean, start: () -> Unit, cancel: () -> Unit) {
    val t = tint
    val busy = state.phase == DownloadPhase.Downloading || state.phase == DownloadPhase.Verifying || state.phase == DownloadPhase.Extracting
    val size = stringResource(R.string.voice_size, (SenseVoiceModel.ARCHIVE_BYTES / 1_000_000).toInt())
    when {
        installed -> SettingRow(stringResource(R.string.voice_model_name), value = stringResource(R.string.voice_installed), valueColor = t.green, chevron = false, last = true)
        busy -> Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(stringResource(R.string.voice_model_name), style = TextStyle(color = t.label, fontSize = IosType.body))
                    BasicText(when (state.phase) {
                        DownloadPhase.Verifying -> stringResource(R.string.voice_verifying)
                        DownloadPhase.Extracting -> stringResource(R.string.voice_extracting)
                        else -> stringResource(R.string.voice_downloading, (state.fraction * 100).toInt().coerceIn(0, 100))
                    }, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, fontFeatureSettings = "tnum"))
                }
                SmallTinted(stringResource(R.string.cancel), cancel)
            }
            val shown by animateFloatAsState(if (state.phase == DownloadPhase.Downloading) state.fraction.coerceIn(0f, 1f) else 1f, Physics.quick(), label = "dl")
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(t.tertiaryFill)) {
                Box(Modifier.fillMaxWidth(shown).fillMaxHeight().clip(CircleShape).background(t.blue))
            }
        }
        else -> SettingRow(
            stringResource(R.string.voice_model_name),
            sub = size,
            chevron = false,
            last = true,
            trailing = { SmallTinted(stringResource(if (state.phase == DownloadPhase.Failed) R.string.mdl_retry else R.string.voice_download), start) },
        )
    }
}

@Composable
private fun VoiceProviderPicker(current: String, onBack: () -> Unit, onPick: (AsrProviderSpec) -> Unit) {
    val t = tint
    GroupedPage(stringResource(R.string.mdl_provider), onBack) {
        Section {
            AsrProviders.all.forEachIndexed { i, s ->
                SettingRow(
                    voiceProviderName(s),
                    sub = stringResource(voiceNoteOf(s.id)),
                    chevron = false,
                    last = i == AsrProviders.all.lastIndex,
                    trailing = if (s.id == current) ({ GlyphIcon(Glyph.Check, t.blueText, size = IconSize.medium, weight = IconStroke.bold) }) else null,
                    onClick = { onPick(s) },
                )
            }
        }
    }
}
