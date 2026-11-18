package dev.pocketagent.appui.voice

import java.util.concurrent.atomic.AtomicLong

/**
 * Who is holding the microphone.
 *
 * The recorder bar and the voice call both want it, and Android gives one owner per `AudioRecord`: two openers
 * means one of them silently captures nothing, or one crashes on a revoked session. So the app asks this object
 * for permission instead of asking the OS twice.
 *
 * The rules are deliberately strict and deliberately simple:
 * - **One holder at a time**, identified by [Feature] (an enum, not a string: a typo cannot open two microphones).
 * - **Taking it from anyone fails** — [acquire] returns null — rather than pre-empting. A recorder bar that steals
 *   a live call would cut the user off mid-sentence, and a call that steals the bar loses a recording they were
 *   watching. That includes the *same* feature asking again: two bars, or a bar that somehow started twice, would
 *   otherwise both believe they own the device and the second stop would free it while the first still records.
 * - **Ownership is a lease, not a feature.** [acquire] hands back a [Lease]; [release] takes a lease and does
 *   nothing unless that exact lease is still the holder. So a component that was disposed cannot free the
 *   microphone for the component that replaced it, and a stale `release(Bar)` from a dead composition cannot cut
 *   off a live recording.
 * - **[release] is idempotent**: releasing twice is not an error, and neither is releasing after [clear].
 *
 * Deliberately synchronous and thread-safe rather than a flow: acquisition is a decision, not an observation, and
 * the caller needs the answer *before* opening the device — a UI flag is a snapshot, and the tap that reads it can
 * run after something else has taken the microphone.
 */
class MicOwner {

    /** The two things in this app that can capture audio. */
    enum class Feature {
        /** The composer's recording bar. */
        Bar,

        /** The spoken conversation. */
        Call,
    }

    /**
     * One claim on the microphone. Opaque: the token is what makes it *this* claim, so two bars cannot release
     * each other. Keep it, hand it back to [release], and never build one yourself.
     */
    class Lease internal constructor(internal val token: Long, val feature: Feature) {
        override fun toString() = "Lease($feature, #$token)"
    }

    private val lock = Any()
    private val tokens = AtomicLong(0)
    private var holder: Lease? = null

    /** Who holds the microphone right now, or null. */
    val current: Feature? get() = synchronized(lock) { holder?.feature }

    /** The live claim, for a caller that has to compare identity rather than feature. */
    val lease: Lease? get() = synchronized(lock) { holder }

    /**
     * Claims the microphone for [feature]. A lease when it is now theirs, null when anyone else holds it —
     * **including a second ask from the same feature** (see the class note).
     */
    fun acquire(feature: Feature): Lease? = synchronized(lock) {
        if (holder != null) return null
        val l = Lease(tokens.incrementAndGet(), feature)
        holder = l
        l
    }

    /**
     * Gives the microphone back. True only when [lease] is the current holder: a stale release from a component
     * that no longer owns the device must not free it for someone else while a third is listening.
     */
    fun release(lease: Lease?): Boolean = synchronized(lock) {
        if (lease == null || holder?.token != lease.token) return false
        holder = null
        true
    }

    /** Whether [feature] may start capturing right now (free — a second claim is always refused). */
    fun availableTo(feature: Feature): Boolean = synchronized(lock) { holder == null }

    /** For a process-wide reset (a crash-recovery entry point, or a test). Returns the previous owner. */
    fun clear(): Feature? = synchronized(lock) {
        val previous = holder?.feature
        holder = null
        previous
    }

    companion object {
        /**
         * The process-wide instance. A single object is the whole point: two instances would each happily grant
         * the microphone to their own caller, which is exactly the bug this prevents.
         */
        val shared: MicOwner = MicOwner()
    }
}
