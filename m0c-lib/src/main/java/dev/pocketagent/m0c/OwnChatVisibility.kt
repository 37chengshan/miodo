package dev.pocketagent.m0c

/**
 * Whether the owner is looking at our chat right now (single APK: the chat and this service share a process).
 *
 * The chat asks for an approval in its own card. The floating capsule is for when the owner is somewhere else, so
 * while the chat is in front the capsule keeps its card folded away — two cards for one decision is one too many.
 */
object OwnChatVisibility {
    @Volatile
    var visible: Boolean = false
        private set

    /** Called on the main thread with the new value. One listener: the capsule. */
    @Volatile
    var listener: ((Boolean) -> Unit)? = null

    fun set(value: Boolean) {
        if (visible == value) return
        visible = value
        listener?.invoke(value)
    }
}
