package dev.pocketagent.model

enum class ThinkingDepth(val effort: String) {
    Fast("low"), Standard("medium"), Deep("high");

    companion object {
        fun fromPreference(value: String?): ThinkingDepth = entries.firstOrNull { it.name == value } ?: Deep

        fun fromOwnerText(text: String): ThinkingDepth? = when (text.trim().trimEnd('。', '.', '！', '!').lowercase()) {
            "想快一点", "思考深度调成快速", "think faster", "set thinking depth to fast" -> Fast // i18n-allow: recognized owner inputs
            "思考深度调成标准", "set thinking depth to standard" -> Standard // i18n-allow: recognized owner inputs
            "想深一点", "思考深度调成深度", "think deeper", "set thinking depth to deep" -> Deep // i18n-allow: recognized owner inputs
            else -> null
        }
    }
}
