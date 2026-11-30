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

    /**
     * B2 (11-29 walk): set by the chat while it is started. Moves the chat's task behind, so the app the owner left
     * to answer a run's question is in front again exactly as it was. False when the chat is not there to move.
     */
    @Volatile
    var aside: (() -> Boolean)? = null

    fun stepAside(): Boolean = aside?.invoke() ?: false
}
