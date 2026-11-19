package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.probe.TestResult
import dev.pocketagent.model.ApiKey
import dev.pocketagent.model.ModelSaveResult
import dev.pocketagent.model.ProviderSpec
import dev.pocketagent.model.Providers
import dev.pocketagent.model.SaveProblem
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InterruptedIOException
import javax.net.ssl.SSLException

/** What a test or a model-list read came to, before any network (key, address) or after it. */
sealed interface ProbeOutcome {
    data object NeedKey : ProbeOutcome
    data class KeyProblem(val problem: ApiKey.Problem) : ProbeOutcome
    data object BadAddress : ProbeOutcome
    data class Done(val result: TestResult) : ProbeOutcome
}

sealed interface ModelList {
    data class Loaded(val ids: List<String>) : ModelList
    data class Failed(val outcome: ProbeOutcome) : ModelList
}

/**
 * Model settings, on this phone only: provider/base URL/model in the agent's config store, the key
 * encrypted (AndroidKeyStore, AES-GCM) in the agent's secret store. The key is never shown again
 * once saved, and never logged. Tests and model lists use the form's values; the stored key only
 * goes along while the form still points at the origin it was saved with ([dev.pocketagent.model.ModelSaver.keyForProbe]).
 */
class ModelPrefs(context: Context) {
    private val app = context.applicationContext
    private val config = dev.pocketagent.model.ModelStorage.config(app)
    private val secrets = dev.pocketagent.model.ModelStorage.secrets(app)
    private val saver = dev.pocketagent.model.ModelSaver(config, secrets)
    private val probe = dev.pocketagent.llm.probe.ModelProbe()

    val settings: dev.pocketagent.model.ModelSettings get() = config.read()
    val provider: String get() = settings.provider
    val baseUrl: String get() = settings.baseUrl
    val model: String get() = settings.model
    val hasKey: Boolean get() = secrets.has(SecretStore.LLM)

    /** Key and address land as one pair (see [dev.pocketagent.model.ModelSaver]); failures come back as a reason. */
    fun save(provider: String, baseUrl: String, model: String, key: String?): ModelSaveResult =
        saver.save(provider, baseUrl, model, key)

    fun forgetKey() {
        secrets.remove(SecretStore.LLM)
    }

    private fun keyFor(provider: String, baseUrl: String, typedKey: String): Pair<String?, ProbeOutcome?> {
        if (!Providers.isUsable(baseUrl)) return null to ProbeOutcome.BadAddress
        typedKey.trim().takeIf { it.isNotEmpty() }?.let { k -> ApiKey.problem(k)?.let { return null to ProbeOutcome.KeyProblem(it) } }
        val key = saver.keyForProbe(provider, baseUrl, typedKey) ?: return null to ProbeOutcome.NeedKey
        return key to null
    }

    /** One real minimal request with what the form shows. */
    suspend fun test(provider: String, baseUrl: String, model: String, typedKey: String): ProbeOutcome {
        val (key, early) = keyFor(provider, baseUrl, typedKey)
        if (key == null) return early!!
        return ProbeOutcome.Done(probe.testConnection(provider, baseUrl, model, key))
    }

    /** The provider's model ids for the form's address and key. */
    suspend fun models(provider: String, baseUrl: String, typedKey: String): ModelList {
        val (key, early) = keyFor(provider, baseUrl, typedKey)
        if (key == null) return ModelList.Failed(early!!)
        return probe.listModels(provider, baseUrl, key).fold(
            { ModelList.Loaded(it) },
            { ModelList.Failed(ProbeOutcome.Done(classify(it))) },
        )
    }

    private fun classify(e: Throwable): TestResult = when (e) {
        is LlmError.Http -> when (e.code) {
            401, 403 -> TestResult.BadKey
            404 -> TestResult.NotFound
            429 -> TestResult.RateLimited
            402 -> TestResult.NoCredit
            else -> TestResult.Unexpected(e.code)
        }
        is InterruptedIOException -> TestResult.Timeout
        is SSLException -> TestResult.Tls
        is IOException -> TestResult.Network
        else -> TestResult.Unexpected(0)
    }
}

private enum class ModelSub { Form, Provider, Models }

/** The provider default shows as the grey hint, so a stored default reads back as an empty field. */
private fun shownUrl(provider: String, saved: String): String {
    val default = runCatching { Providers.normalize(provider, "") }.getOrNull()
    return if (saved == default) "" else saved
}

@Composable
private fun providerName(spec: ProviderSpec) = if (spec.custom) stringResource(R.string.mdl_custom) else spec.label

private fun noteOf(id: String) = when (id) {
    Providers.DEEPSEEK -> R.string.mdl_note_deepseek
    Providers.OPENAI -> R.string.mdl_note_openai
    Providers.ANTHROPIC -> R.string.mdl_note_anthropic
    Providers.GEMINI -> R.string.mdl_note_gemini
    Providers.OPENROUTER -> R.string.mdl_note_openrouter
    Providers.SILICONFLOW -> R.string.mdl_note_siliconflow
    else -> R.string.mdl_note_custom
}

@Composable
internal fun ModelPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val llm = remember { ModelPrefs(ctx) }
    val start = remember { llm.settings }
    var provider by remember { mutableStateOf(start.provider) }
    var url by remember { mutableStateOf(shownUrl(start.provider, start.baseUrl)) }
    var model by remember { mutableStateOf(start.model.takeUnless { it == Providers.spec(start.provider).defaultModel }.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var savedBase by remember { mutableStateOf(start.baseUrl) }
    var hasKey by remember { mutableStateOf(llm.hasKey) }
    var saved by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<SaveProblem?>(null) }
    var outcome by remember { mutableStateOf<ProbeOutcome?>(null) }
    var testing by remember { mutableStateOf<Job?>(null) }
    var sub by remember { mutableStateOf(ModelSub.Form) }
    val scope = rememberCoroutineScope()
    // Any edit makes earlier answers stale: a "connected" must never sit next to different values.
    val changed = { saved = false; problem = null; outcome = null; testing?.cancel(); testing = null }

    AnimatedContent(sub, transitionSpec = {
        val forward = targetState != ModelSub.Form
        (slideInHorizontally(tween(320)) { if (forward) it / 3 else -it / 3 } + fadeIn(tween(220))) togetherWith
            (slideOutHorizontally(tween(320)) { if (forward) -it / 3 else it / 3 } + fadeOut(tween(160)))
    }, label = "model") { s ->
        val back = { sub = ModelSub.Form }
        when (s) {
            ModelSub.Provider -> ProviderPicker(provider, back) { spec ->
                val old = Providers.spec(provider)
                if (runCatching { Providers.normalize(old, url) == Providers.normalize(old, "") }.getOrDefault(false)) url = ""
                if (model.isBlank() || model == old.defaultModel) model = ""
                provider = spec.id; changed(); back()
            }
            ModelSub.Models -> ModelPicker(llm, provider, url, key, model, back) { model = it; changed(); back() }
            ModelSub.Form -> ModelForm(
                provider, url, model, key, hasKey, savedBase, saved, problem, outcome, testing != null, onBack,
                onUrl = { url = it; changed() }, onModel = { model = it; changed() }, onKey = { key = it; changed() },
                openProvider = { sub = ModelSub.Provider }, openModels = { sub = ModelSub.Models },
                onTest = {
                    changed()
                    testing = scope.launch {
                        outcome = llm.test(provider, url, model, key)
                        testing = null
                    }
                },
                onSave = {
                    // Storage commits to disk (and may touch the keystore): off the main thread.
                    scope.launch {
                        val typed = key
                        val r = withContext(Dispatchers.IO) { llm.save(provider, url, model, typed.ifBlank { null }) }
                        when (r) {
                            ModelSaveResult.Saved -> {
                                if (typed.isNotBlank()) hasKey = true
                                key = ""; saved = true; problem = null
                                savedBase = withContext(Dispatchers.IO) { llm.baseUrl }
                            }
                            is ModelSaveResult.Rejected -> problem = r.reason
                        }
                    }
                },
                onForget = { scope.launch { withContext(Dispatchers.IO) { llm.forgetKey() }; hasKey = false; changed() } },
            )
        }
    }
}

@Composable
private fun ModelForm(
    provider: String, url: String, model: String, key: String, hasKey: Boolean, savedBase: String,
    saved: Boolean, problem: SaveProblem?, outcome: ProbeOutcome?, testing: Boolean, onBack: () -> Unit,
    onUrl: (String) -> Unit, onModel: (String) -> Unit, onKey: (String) -> Unit,
    openProvider: () -> Unit, openModels: () -> Unit, onTest: () -> Unit, onSave: () -> Unit, onForget: () -> Unit,
) {
    val t = tint
    val spec = Providers.spec(provider)
    val preview = Providers.previewOrNull(provider, url, model)
    val base = runCatching { Providers.normalize(spec, url) }.getOrNull()
    // The stored key only ever travels with the origin it was saved for; say so before Save refuses.
    val moved = hasKey && key.isBlank() && base != null && !Providers.sameOrigin(savedBase, base)
    var forgetArmed by remember { mutableStateOf(false) }
    // Test and Save act on what is typed; drop the keyboard so the answer (and Save) are not hidden under it.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    GroupedPage(stringResource(R.string.settings_model), onBack) {
        Section {
            SettingRow(stringResource(R.string.mdl_provider), value = providerName(spec), last = true, onClick = openProvider)
        }
        Section(stringResource(R.string.mdl_connection)) {
            FieldRow(stringResource(R.string.model_url), url, onUrl, hint = spec.defaultBaseUrl, keyboard = KeyboardType.Uri)
            FieldRow(stringResource(R.string.model_name), model, onModel, hint = spec.defaultModel, last = true,
                trailing = { SmallTinted(stringResource(R.string.mdl_pick), openModels) })
        }
        if (preview != null) Footer(stringResource(R.string.mdl_request_to, preview))
        else Footer(stringResource(R.string.mdl_bad_address), t.red)
        Section {
            FieldRow(stringResource(R.string.model_key), key, onKey,
                hint = stringResource(if (hasKey && !moved) R.string.model_key_saved else R.string.model_key_hint),
                secret = true, last = true, keyboard = KeyboardType.Password)
        }
        if (moved) Footer(stringResource(R.string.mdl_key_new_address), t.amberInk)
        else Footer(stringResource(R.string.mdl_key_footer))
        Section { TestRow(testing, outcome) { focus.clearFocus(); onTest() } }
        Spacer(Modifier.height(24.dp))
        if (problem != null) {
            BasicText(problemText(problem), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                style = TextStyle(color = t.red, fontSize = IosType.footnote, lineHeight = 17.sp))
        }
        MainButton(stringResource(if (saved) R.string.model_saved else R.string.save), enabled = !saved && preview != null) { focus.clearFocus(); onSave() }
        if (hasKey) Section {
            SettingRow(stringResource(if (forgetArmed) R.string.mdl_forget_confirm else R.string.model_forget), titleColor = t.red,
                chevron = false, last = true, onClick = { if (forgetArmed) { forgetArmed = false; onForget() } else forgetArmed = true })
        }
    }
}

/** A grey line under a card, like [Section]'s footer, in a colour of its own when it is a warning. */
@Composable
internal fun Footer(text: String, color: Color? = null) {
    val t = tint
    BasicText(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
        style = TextStyle(color = color ?: t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 17.sp))
}

/** A tinted capsule for a secondary action inside a row. */
@Composable
internal fun SmallTinted(label: String, onClick: () -> Unit) {
    val t = tint
    Box(Modifier.clip(CircleShape).background(t.blueSoft).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 6.dp)) {
        BasicText(label, style = TextStyle(color = t.blueText, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
private fun TestRow(testing: Boolean, outcome: ProbeOutcome?, onTest: () -> Unit) {
    val t = tint
    val shown = outcome?.let { outcomeLine(it) }
    Column(Modifier.fillMaxWidth().clickable(enabled = !testing, role = Role.Button, onClick = onTest)
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(stringResource(if (testing) R.string.model_testing else R.string.model_test),
            style = TextStyle(color = if (testing) t.secondaryLabel else t.blueText, fontSize = IosType.body))
        if (shown != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(shown.second))
            Spacer(Modifier.width(8.dp))
            BasicText(shown.first, style = TextStyle(color = t.label, fontSize = IosType.footnote, lineHeight = 16.sp))
        }
    }
}

@Composable
private fun outcomeLine(o: ProbeOutcome): Pair<String, Color> {
    val t = tint
    return when (o) {
        ProbeOutcome.NeedKey -> stringResource(R.string.mdl_need_key) to t.amber
        ProbeOutcome.BadAddress -> stringResource(R.string.mdl_bad_address) to t.red
        is ProbeOutcome.KeyProblem -> keyProblemText(o.problem) to t.red
        is ProbeOutcome.Done -> when (val r = o.result) {
            is TestResult.Ok -> stringResource(R.string.mdl_test_ok, r.latencyMs.toInt()) to t.green
            TestResult.BadKey -> stringResource(R.string.model_test_bad_key) to t.red
            TestResult.NotFound -> stringResource(R.string.mdl_test_not_found) to t.red
            TestResult.RateLimited -> stringResource(R.string.mdl_test_rate) to t.amber
            TestResult.NoCredit -> stringResource(R.string.mdl_test_no_credit) to t.amber
            TestResult.Network -> stringResource(R.string.mdl_test_network) to t.red
            TestResult.Timeout -> stringResource(R.string.mdl_test_timeout) to t.red
            TestResult.Tls -> stringResource(R.string.mdl_test_tls) to t.red
            is TestResult.Unexpected -> (if (r.code > 0) stringResource(R.string.mdl_test_code, r.code) else stringResource(R.string.mdl_test_network)) to t.red
        }
    }
}

@Composable
internal fun keyProblemText(p: ApiKey.Problem) = stringResource(when (p) {
    ApiKey.Problem.Empty -> R.string.mdl_key_empty
    ApiKey.Problem.TooLong -> R.string.mdl_key_long
    ApiKey.Problem.BadCharacters -> R.string.mdl_key_chars
})

@Composable
private fun problemText(p: SaveProblem) = stringResource(when (p) {
    SaveProblem.KeyEmpty -> R.string.mdl_key_empty
    SaveProblem.KeyTooLong -> R.string.mdl_key_long
    SaveProblem.KeyBadCharacters -> R.string.mdl_key_chars
    SaveProblem.BadAddress -> R.string.mdl_bad_address
    SaveProblem.NewAddressNeedsKey -> R.string.mdl_key_new_address
    SaveProblem.KeyNotSaved -> R.string.mdl_save_key_failed
    SaveProblem.ConfigNotSaved -> R.string.mdl_save_config_failed
})

@Composable
private fun ProviderPicker(current: String, onBack: () -> Unit, onPick: (ProviderSpec) -> Unit) {
    val t = tint
    GroupedPage(stringResource(R.string.mdl_provider), onBack) {
        Section {
            Providers.all.forEachIndexed { i, s ->
                SettingRow(providerName(s), sub = stringResource(noteOf(s.id)), chevron = false, last = i == Providers.all.lastIndex,
                    trailing = if (s.id == current) ({ GlyphIcon(Glyph.Check, t.blueText, size = 18.dp, weight = 2.2.dp) }) else null,
                    onClick = { onPick(s) })
            }
        }
    }
}

private const val MAX_SHOWN = 200

@Composable
private fun ModelPicker(llm: ModelPrefs, provider: String, url: String, key: String, current: String, onBack: () -> Unit, onPick: (String) -> Unit) {
    val t = tint
    var list by remember { mutableStateOf<ModelList?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf("") }
    LaunchedEffect(round) { list = null; list = llm.models(provider, url, key) }
    val chosen = current.ifBlank { Providers.spec(provider).defaultModel }
    GroupedPage(stringResource(R.string.mdl_models_title), onBack) {
        when (val l = list) {
            null -> Section { SettingRow(stringResource(R.string.mdl_models_loading), chevron = false, last = true) }
            is ModelList.Failed -> {
                val (text, color) = outcomeLine(l.outcome)
                Section {
                    SettingRow(text, chevron = false, leading = { Box(Modifier.size(8.dp).clip(CircleShape).background(color)) })
                    SettingRow(stringResource(R.string.mdl_retry), titleColor = t.blueText, chevron = false, last = true, onClick = { round++ })
                }
            }
            is ModelList.Loaded -> if (l.ids.isEmpty()) {
                Section { SettingRow(stringResource(R.string.mdl_models_empty), chevron = false, last = true) }
            } else {
                if (l.ids.size > 12) Section {
                    FieldRow(stringResource(R.string.mdl_models_filter), filter, { filter = it }, hint = chosen, last = true)
                }
                val shown = remember(l, filter) { l.ids.filter { it.contains(filter.trim(), ignoreCase = true) } }
                if (shown.isNotEmpty()) Section {
                    val visible = shown.take(MAX_SHOWN)
                    visible.forEachIndexed { i, id ->
                        SettingRow(id, chevron = false, last = i == visible.lastIndex,
                            trailing = if (id == chosen) ({ GlyphIcon(Glyph.Check, t.blueText, size = 18.dp, weight = 2.2.dp) }) else null,
                            onClick = { onPick(id) })
                    }
                }
                if (shown.size > MAX_SHOWN) Footer(stringResource(R.string.mdl_models_more, shown.size - MAX_SHOWN))
            }
        }
    }
}
