package dev.pocketagent.appui.ui

import android.content.Context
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
    // D1: a secondary action is quiet grey, not brand blue (UIREVIEW3).
    Box(Modifier.clip(CircleShape).background(t.tertiaryFill).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 6.dp)) {
        BasicText(label, style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
internal fun keyProblemText(p: ApiKey.Problem) = stringResource(when (p) {
    ApiKey.Problem.Empty -> R.string.mdl_key_empty
    ApiKey.Problem.TooLong -> R.string.mdl_key_long
    ApiKey.Problem.BadCharacters -> R.string.mdl_key_chars
})

