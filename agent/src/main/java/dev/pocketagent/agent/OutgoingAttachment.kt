package dev.pocketagent.agent

import dev.pocketagent.llm.Part

data class OutgoingAttachment(val name: String, val mime: String, val bytes: ByteArray) {
    val isImage: Boolean get() = mime.startsWith("image/")
}

internal fun List<OutgoingAttachment>.promptParts(includeImages: Boolean = true): List<Part> =
    mapNotNull { attachment ->
        when {
            attachment.isImage && includeImages -> Part.Image(attachment.bytes, attachment.mime)
            attachment.isImage -> null
            else -> Part.Text("附件 ${attachment.name}：\n${attachment.bytes.toString(Charsets.UTF_8)}") // i18n-allow: model attachment envelope
        }
    }

internal fun imageRequestRefused(failure: Throwable): Boolean {
    val http = failure as? dev.pocketagent.llm.LlmError.Http ?: return false
    if (http.code !in 400..499) return false
    val body = http.body.lowercase(java.util.Locale.ROOT)
    return ("image" in body || "vision" in body) &&
        ("unsupported" in body || "not supported" in body || "only text" in body || "support image" in body)
}
