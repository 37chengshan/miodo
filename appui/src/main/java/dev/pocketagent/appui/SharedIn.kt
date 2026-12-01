package dev.pocketagent.appui

import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Text, image, or PDF attachments shared from another Android app to Miodo via [Intent.ACTION_SEND]
 * or [Intent.ACTION_SEND_MULTIPLE], buffered here for the chat composer to attach or merge.
 */
object SharedIn {
    data class SharedAttachment(
        val uri: Uri,
        val mimeType: String?,
    )

    val pending = MutableStateFlow<String?>(null)
    val pendingAttachments = MutableStateFlow<List<SharedAttachment>>(emptyList())

    /** The shared words in [intent], subject first when the sender gave one that the text does not already carry. */
    fun textOf(intent: Intent?): String? {
        val action = intent?.action ?: return null
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val joined = when {
            subject.isEmpty() || text.contains(subject) -> text
            text.isEmpty() -> subject
            else -> "$subject\n$text"
        }
        return joined.take(MAX).ifBlank { null }
    }

    /** Extracts shared image or PDF URIs from `ACTION_SEND` / `ACTION_SEND_MULTIPLE` intents. */
    @Suppress("DEPRECATION")
    fun attachmentsOf(intent: Intent?): List<SharedAttachment> {
        val action = intent?.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val mime = intent.type
        val uris = LinkedHashSet<Uri>()

        if (action == Intent.ACTION_SEND) {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
        } else {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { uri ->
                if (uri != null) uris += uri
            }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris += it }
            }
        }
        return uris.map { SharedAttachment(uri = it, mimeType = mime) }
    }

    fun offer(intent: Intent?) {
        textOf(intent)?.let { pending.value = it }
        val attachments = attachmentsOf(intent)
        if (attachments.isNotEmpty()) {
            pendingAttachments.value = attachments
        }
    }

    fun hasPendingAttachmentOrText(): Boolean =
        pending.value != null || pendingAttachments.value.isNotEmpty()

    fun consumeAttachments(): List<SharedAttachment> {
        val current = pendingAttachments.value
        pendingAttachments.value = emptyList()
        return current
    }

    /** The field's own limit is generous; a whole web page pasted in is not a request. */
    const val MAX = 4000

    /** Where shared words go: after what is already typed, on its own line. */
    fun merge(draft: String, shared: String): String = if (draft.isBlank()) shared else draft.trimEnd() + "\n" + shared
}
