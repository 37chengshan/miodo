package dev.pocketagent.appui.voice

/**
 * Who is holding the microphone.
 *
 * The recorder bar and the voice-call service both want it, and Android gives one owner per
 * `AudioRecord`: two openers means one of them silently captures nothing, or one crashes on a revoked
 * session. So the app asks this object for permission instead of asking the OS twice.
 *
 * The rules are deliberately strict and deliberately simple:
 * - **One holder at a time**, identified by [Owner] (an enum, not a string: a typo cannot open two
 *   microphones).
 * - **Taking it from someone else fails** — [acquire] returns false — rather than pre-empting. A
 *   recorder bar that steals a live call would cut the user off mid-sentence, and a call that steals
 *   the bar loses a recording they were watching.
 * - **[release] is idempotent and ownership-checked**: releasing someone else's claim does nothing,
 *   which is the difference between "the bar closed" and "the bar closed the call".
 *
 * Deliberately synchronous and thread-safe rather than a flow: acquisition is a decision, not an
 * observation, and the caller needs the answer before opening the device.
 */
class MicOwner {

    /** The two things in this app that can capture audio. */
    enum class Owner {
        /** The composer's recording bar. */
        Bar,

        /** A voice-call foreground service. */
        Call,
    }

    private val lock = Any()
    private var holder: Owner? = null

    /** Who holds the microphone right now, or null. */
    val current: Owner? get() = synchronized(lock) { holder }

    /**
     * Claims the microphone for [owner]. True when it is now theirs — either because it was free, or
     * because they already held it (a second call to the same owner is not a conflict).
     */
    fun acquire(owner: Owner): Boolean = synchronized(lock) {
        when (val existing = holder) {
            null -> {
                holder = owner
                true
            }
            owner -> true
            else -> false
        }
    }

    /**
     * Gives the microphone back. Only the current holder can do it: a stale release from a component
     * that no longer owns the device must not free it for someone else while a third is listening.
     */
    fun release(owner: Owner): Boolean = synchronized(lock) {
        if (holder != owner) return false
        holder = null
        true
    }

    /** Whether [owner] may start capturing right now (free, or already theirs). */
    fun availableTo(owner: Owner): Boolean = synchronized(lock) { holder == null || holder == owner }

    /** For a process-wide reset (a crash-recovery entry point, or a test). Returns the previous owner. */
    fun clear(): Owner? = synchronized(lock) {
        val previous = holder
        holder = null
        previous
    }

    companion object {
        /**
         * The process-wide instance. A single object is the whole point: two instances would each
         * happily grant the microphone to their own caller, which is exactly the bug this prevents.
         */
        val shared: MicOwner = MicOwner()
    }
}
