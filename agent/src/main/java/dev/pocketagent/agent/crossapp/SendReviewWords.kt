package dev.pocketagent.agent.crossapp

/** Exact local owner commands; these are recognised input, not text rendered by the app. */
internal object SendReviewWords {
    fun requestsReview(text: String): Boolean = text.trim().lowercase() in
        setOf("核对未确认发送", "review unconfirmed sends") // i18n-allow: owner input vocabulary in both supported languages

    fun decision(text: String?): DeliveryResult = when (text?.trim()?.lowercase()) {
        "已发送", "sent" -> DeliveryResult.Delivered // i18n-allow: owner's explicit review answer, not UI copy
        "未发送", "not sent" -> DeliveryResult.NotSent // i18n-allow: owner's explicit review answer, not UI copy
        else -> DeliveryResult.Unknown
    }
}
