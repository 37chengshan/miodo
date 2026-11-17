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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.mascot.MascotState
import kotlinx.coroutines.launch

/*
 * Settings (merged spec #14, #16, #18; M1 keeps the minimum): who it is, what the phone allows,
 * the model and key, how sending is approved (read-only: every send asks), about.
 * Full screen on a phone; pages inside slide in from the end and back out.
 */

/** The real planner; settings and the key are read from their stores at the moment it plans. */
class PrefsPlanner(context: Context) : dev.pocketagent.agent.Planner {
    private val app = context.applicationContext
    override fun plan(userText: String, context: dev.pocketagent.agent.PlanContext) =
        dev.pocketagent.agent.LlmPlanner(app).plan(userText, context)
}

/**
 * Model settings, on this phone only: provider/base URL/model in the agent's config store, the key
 * encrypted (AndroidKeyStore, AES-GCM) in the agent's secret store. The key is never shown again
 * once saved, and never logged.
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
    val hasKey: Boolean get() = secrets.has(dev.pocketagent.secrets.SecretStore.LLM)

    /** Saves what the form shows; a blank [key] keeps the stored one. A known URL host picks its provider. */
    fun save(baseUrl: String, model: String, key: String?): dev.pocketagent.model.ModelSaveResult =
        save(dev.pocketagent.model.Providers.providerFor(baseUrl, provider), baseUrl, model, key)

    /** Key and address land as one pair (see [dev.pocketagent.model.ModelSaver]); failures are shown, not thrown. */
    fun save(provider: String?, baseUrl: String?, model: String?, key: String?): dev.pocketagent.model.ModelSaveResult =
        saver.save(provider ?: this.provider, baseUrl, model, key)

    fun forgetKey() {
        secrets.remove(dev.pocketagent.secrets.SecretStore.LLM)
    }

    /** The URL a request will hit for these values, for the settings page to show. */
    fun preview(provider: String = this.provider, baseUrl: String = this.baseUrl, model: String = this.model) =
        dev.pocketagent.model.Providers.preview(provider, baseUrl, model)

    /** The provider's model ids for the saved key. */
    suspend fun models(): Result<List<String>> =
        probe.listModels(provider, baseUrl, secrets.get(dev.pocketagent.secrets.SecretStore.LLM).orEmpty())

    /**
     * One real minimal request with the saved values: 200 ok, 401/403 bad key, 404 address or model
     * wrong, 429 rate limited, 0 for network/TLS/other, -1 when no key is stored.
     */
    suspend fun test(): Int {
        val key = secrets.get(dev.pocketagent.secrets.SecretStore.LLM)
        if (key.isNullOrBlank()) return -1
        return when (probe.testConnection(provider, baseUrl, model, key)) {
            is dev.pocketagent.llm.probe.TestResult.Ok -> 200
            dev.pocketagent.llm.probe.TestResult.BadKey -> 401
            dev.pocketagent.llm.probe.TestResult.NotFound -> 404
            dev.pocketagent.llm.probe.TestResult.RateLimited -> 429
            else -> 0
        }
    }

    companion object {
        val DEFAULT_URL get() = dev.pocketagent.model.Providers.default.defaultBaseUrl
        val DEFAULT_MODEL get() = dev.pocketagent.model.Providers.default.defaultModel
    }
}

private enum class SettingsPage { Main, Names, Model, Approval, Setup, About }

@Composable
fun SettingsScreen(onClose: () -> Unit, onWelcome: () -> Unit) {
    var page by remember { mutableStateOf(SettingsPage.Main) }
    var depth by remember { mutableIntStateOf(0) }
    val go = { p: SettingsPage -> page = p; depth = if (p == SettingsPage.Main) 0 else 1 }
    AnimatedContent(page, transitionSpec = {
        val forward = targetState != SettingsPage.Main
        (slideInHorizontally(tween(320)) { if (forward) it / 3 else -it / 3 } + fadeIn(tween(220))) togetherWith
            (slideOutHorizontally(tween(320)) { if (forward) -it / 3 else it / 3 } + fadeOut(tween(160)))
    }, label = "settings") { p ->
        val back = { go(SettingsPage.Main) }
        when (p) {
            SettingsPage.Main -> MainSettings(onClose, go, onWelcome)
            SettingsPage.Names -> NamesPage(back)
            SettingsPage.Model -> ModelPage(back)
            SettingsPage.Approval -> ApprovalPage(back)
            SettingsPage.Setup -> SetupPage(back, openModel = { go(SettingsPage.Model) })
            SettingsPage.About -> AboutPage(back)
        }
    }
}

@Composable
private fun MainSettings(onClose: () -> Unit, go: (SettingsPage) -> Unit, onWelcome: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val names = LocalNames.current
    val missing = rememberMissing()
    val llm = remember { ModelPrefs(ctx) }
    GroupedPage(stringResource(R.string.settings), onClose) {
        // Who it is: the picture, its name and what it calls you; tap to change.
        Section {
            SettingRow(agentName(), sub = if (names.user.isNotBlank()) stringResource(R.string.settings_calls_you, names.user) else stringResource(R.string.settings_names_hint),
                last = true, leading = { Box(Modifier.size(44.dp).clip(CircleShape).background(t.portrait), contentAlignment = Alignment.Center) { PocketPicture(MascotState.Idle, 44.dp) } },
                onClick = { go(SettingsPage.Names) })
        }
        Section(stringResource(R.string.settings_ready)) {
            SettingRow(stringResource(R.string.setup_title),
                value = missing.count { it in checklist }.let { n -> if (n == 0) stringResource(R.string.settings_all_set) else stringResource(R.string.settings_missing, n) },
                valueColor = if (missing.none { it in checklist }) t.green else t.amberInk, onClick = { go(SettingsPage.Setup) })
            SettingRow(stringResource(R.string.settings_model), value = if (llm.hasKey) llm.model else stringResource(R.string.settings_no_key),
                valueColor = if (llm.hasKey) null else t.amberInk, onClick = { go(SettingsPage.Model) })
            SettingRow(stringResource(R.string.settings_approval), value = stringResource(R.string.approval_every), last = true, onClick = { go(SettingsPage.Approval) })
        }
        Section {
            SettingRow(stringResource(R.string.settings_welcome_again), onClick = onWelcome)
            SettingRow(stringResource(R.string.settings_about), last = true, onClick = { go(SettingsPage.About) })
        }
    }
}

/** A plain field in a card row: label on top, the text under it. */
@Composable
private fun FieldRow(label: String, value: String, onChange: (String) -> Unit, hint: String = "", secret: Boolean = false, last: Boolean = false, keyboard: KeyboardType = KeyboardType.Text) {
    val t = tint
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp)) {
        BasicText(label, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp)) {
            if (value.isEmpty()) BasicText(hint, style = TextStyle(color = t.tertiaryLabel, fontSize = IosType.body))
            BasicTextField(value, onChange, Modifier.fillMaxWidth(), singleLine = true, cursorBrush = SolidColor(t.blue),
                textStyle = TextStyle(color = t.label, fontSize = IosType.body),
                visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Next, autoCorrectEnabled = false))
        }
        if (!last) Box(Modifier.fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

@Composable
private fun NamesPage(onBack: () -> Unit) {
    val names = LocalNames.current
    var agent by remember { mutableStateOf(names.agent) }
    var user by remember { mutableStateOf(names.user) }
    GroupedPage(stringResource(R.string.names_title), onBack) {
        Section(footer = stringResource(R.string.names_footer)) {
            FieldRow(stringResource(R.string.names_agent), agent, { agent = it.take(MAX_NAME) }, hint = stringResource(R.string.agent_name))
            FieldRow(stringResource(R.string.names_user), user, { user = it.take(MAX_NAME) }, hint = stringResource(R.string.names_user_hint), last = true)
        }
        Spacer(Modifier.height(24.dp))
        MainButton(stringResource(R.string.save)) { names.save(agent, user); onBack() }
    }
}

@Composable
private fun ModelPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val llm = remember { ModelPrefs(ctx) }
    var url by remember { mutableStateOf(llm.baseUrl) }
    var model by remember { mutableStateOf(llm.model) }
    var key by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(llm.hasKey) }
    var saved by remember { mutableStateOf(false) }
    GroupedPage(stringResource(R.string.settings_model), onBack) {
        Section(footer = stringResource(R.string.model_footer)) {
            FieldRow(stringResource(R.string.model_url), url, { url = it; saved = false }, hint = ModelPrefs.DEFAULT_URL, keyboard = KeyboardType.Uri)
            FieldRow(stringResource(R.string.model_name), model, { model = it; saved = false }, hint = ModelPrefs.DEFAULT_MODEL)
            FieldRow(stringResource(R.string.model_key), key, { key = it; saved = false },
                hint = stringResource(if (hasKey) R.string.model_key_saved else R.string.model_key_hint), secret = true, last = true, keyboard = KeyboardType.Password)
        }
        if (hasKey) Section {
            SettingRow(stringResource(R.string.model_forget), valueColor = t.red, chevron = false, last = true, onClick = { llm.forgetKey(); hasKey = false; saved = false })
        }
        var testing by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<Int?>(null) }
        val scope = rememberCoroutineScope()
        Section {
            SettingRow(stringResource(R.string.model_test), chevron = false, last = true,
                value = when { testing -> stringResource(R.string.model_testing); result == null -> null; result == -1 -> stringResource(R.string.model_test_need_key)
                    result == 200 -> stringResource(R.string.model_test_ok); result == 401 || result == 403 -> stringResource(R.string.model_test_bad_key); else -> stringResource(R.string.model_test_fail) },
                valueColor = when (result) { 200 -> t.green; null -> null; else -> t.red },
                onClick = if (testing) null else ({ testing = true; result = null; scope.launch { result = llm.test(); testing = false } }))
        }
        Spacer(Modifier.height(24.dp))
        MainButton(stringResource(if (saved) R.string.model_saved else R.string.save), enabled = !saved) {
            llm.save(url, model, key.ifBlank { null }); if (key.isNotBlank()) hasKey = true; key = ""; saved = true; result = null
        }
    }
}

@Composable
private fun ApprovalPage(onBack: () -> Unit) {
    GroupedPage(stringResource(R.string.settings_approval), onBack) {
        Section(footer = stringResource(R.string.approval_footer)) {
            SettingRow(stringResource(R.string.approval_every), sub = stringResource(R.string.approval_every_sub), chevron = false, trailing = { StatusMark(true) })
            SettingRow(stringResource(R.string.approval_unlock), value = stringResource(R.string.approval_unlock_value), chevron = false, last = true)
        }
    }
}

@Composable
private fun AboutPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty() }
    GroupedPage(stringResource(R.string.settings_about), onBack) {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PocketPicture(MascotState.Wave, 96.dp)
            Spacer(Modifier.height(10.dp))
            BasicText(stringResource(R.string.app_name), style = TextStyle(color = t.label, fontSize = 20.sp, fontWeight = FontWeight.SemiBold))
            BasicText(version, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        }
        Section(footer = stringResource(R.string.about_port)) {
            SettingRow(stringResource(R.string.about_license), value = "AGPL-3.0", chevron = false, last = true)
        }
        Section(stringResource(R.string.about_oss)) {
            SettingRow("Kyant0/AndroidLiquidGlass", value = "Apache-2.0", chevron = false)
            SettingRow("AndroidX CameraX", value = "Apache-2.0", chevron = false)
            SettingRow("Jetpack Compose", value = "Apache-2.0", chevron = false, last = true)
        }
    }
}
