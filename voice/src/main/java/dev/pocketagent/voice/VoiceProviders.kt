package dev.pocketagent.voice

import dev.pocketagent.model.Providers

/** The two request shapes the speech endpoints use. */
enum class AsrFlavor {
    /** DeepSeek: `POST {base}/v1/tools/asr`, one `file` part, Bearer key, no model. */
    DeepSeek,

    /** Whisper-style: `POST {base}/v1/audio/transcriptions`, `file` + `model`, json `text`. */
    OpenAiCompatible,
}

data class AsrProviderSpec(
    val id: String,
    val label: String,
    val flavor: AsrFlavor,
    val defaultBaseUrl: String,
    /** null when the endpoint takes no model field (DeepSeek). */
    val defaultModel: String?,
    val note: String = "",
)

/**
 * Speech-to-text providers. Base URLs go through the chat provider normalizer, so pasting
 * `https://api.deepseek.com/v1/tools/asr` or `https://api.openai.com` works like it does for chat.
 */
object AsrProviders {

    const val DEEPSEEK = "deepseek-asr"
    const val OPENAI = "openai-asr"
    const val GROQ = "groq-asr"
    const val SILICONFLOW = "siliconflow-asr"
    const val CUSTOM = "custom-asr"

    val deepSeek = AsrProviderSpec(
        id = DEEPSEEK,
        label = "DeepSeek",
        flavor = AsrFlavor.DeepSeek,
        defaultBaseUrl = "https://api.deepseek.com",
        defaultModel = null,
        note = "无需选模型 · 和聊天可共用一个 key",
    )

    val openAi = AsrProviderSpec(
        id = OPENAI,
        label = "OpenAI",
        flavor = AsrFlavor.OpenAiCompatible,
        defaultBaseUrl = "https://api.openai.com",
        defaultModel = "gpt-4o-mini-transcribe",
        note = "OpenAI 兼容 · Whisper 风格",
    )

    val groq = AsrProviderSpec(
        id = GROQ,
        label = "Groq",
        flavor = AsrFlavor.OpenAiCompatible,
        defaultBaseUrl = "https://api.groq.com/openai",
        defaultModel = "whisper-large-v3-turbo",
        note = "OpenAI 兼容 · 速度快",
    )

    val siliconFlow = AsrProviderSpec(
        id = SILICONFLOW,
        label = "SiliconFlow",
        flavor = AsrFlavor.OpenAiCompatible,
        defaultBaseUrl = "https://api.siliconflow.cn",
        defaultModel = "FunAudioLLM/SenseVoiceSmall",
        note = "OpenAI 兼容 · 国内直连",
    )

    val custom = AsrProviderSpec(
        id = CUSTOM,
        label = "自定义",
        flavor = AsrFlavor.OpenAiCompatible,
        defaultBaseUrl = "https://api.openai.com",
        defaultModel = "whisper-1",
        note = "任意 OpenAI 兼容地址",
    )

    val all: List<AsrProviderSpec> = listOf(deepSeek, openAi, groq, siliconFlow, custom)

    val default: AsrProviderSpec = deepSeek

    fun spec(id: String?): AsrProviderSpec = all.firstOrNull { it.id == id } ?: default

    /** The stored base URL for [spec]: no endpoint tail, exactly one version segment. */
    fun normalize(spec: AsrProviderSpec, rawUrl: String?): String {
        val raw = rawUrl.orEmpty().trim()
        val withoutEndpoint = ENDPOINT_TAILS.firstOrNull { raw.endsWith(it, ignoreCase = true) }
            ?.let { raw.dropLast(it.length) }
            ?: raw
        val baseSpec = if (spec.flavor == AsrFlavor.DeepSeek) Providers.deepSeek else Providers.custom
        return Providers.normalize(baseSpec, withoutEndpoint)
    }

    /** The exact URL a transcript will be POSTed to. */
    fun endpoint(spec: AsrProviderSpec, rawUrl: String?): String {
        val base = normalize(spec, rawUrl)
        return when (spec.flavor) {
            AsrFlavor.DeepSeek -> "$base/tools/asr"
            AsrFlavor.OpenAiCompatible -> "$base/audio/transcriptions"
        }
    }

    val ENDPOINT_TAILS = listOf(
        "/v1/tools/asr",
        "/tools/asr",
        "/v1/audio/transcriptions",
        "/audio/transcriptions",
    )
}
