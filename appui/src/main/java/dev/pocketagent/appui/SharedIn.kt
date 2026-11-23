package dev.pocketagent.appui

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Text another app shared to Miodo (its share sheet → Miodo), waiting for the chat to put it in the message field.
 * Text only: the engine cannot take pictures or files yet, and a share that is silently dropped is worse than none
 * (the manifest only offers text/plain). Idea from Mika 543e3bd3 / a699e982 (share into the draft), written fresh.
 */
object SharedIn {
    val pending = MutableStateFlow<String?>(null)

    /** The shared words in [intent], subject first when the sender gave one that the text does not already carry. */
    fun textOf(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val joined = when {
            subject.isEmpty() || text.contains(subject) -> text
            text.isEmpty() -> subject
            else -> "$subject\n$text"
        }
        return joined.take(MAX).ifBlank { null }
    }

    fun offer(intent: Intent?) { textOf(intent)?.let { pending.value = it } }

    /** The field's own limit is generous; a whole web page pasted in is not a request. */
    const val MAX = 4000

    /** Where shared words go: after what is already typed, on its own line. */
    fun merge(draft: String, shared: String): String = if (draft.isBlank()) shared else draft.trimEnd() + "\n" + shared
}
