package dev.pocketagent.m0c.display

/**
 * The rules an arming attempt follows, kept out of the Service so they can be tested.
 *
 * Three of them are not stylistic:
 *  - **The main thread is refused, not waited on.** Arming is a TLS handshake plus a shell command;
 *    on Main it is a `NetworkOnMainThreadException` at best and an ANR at worst (it has happened).
 *    The caller is told false and the reason is recorded, because a silent `false` here looks like
 *    "no pairing" and sends the next person looking in the wrong place.
 *  - **It retries, but a bounded number of times.** After a pairing the connect port is briefly
 *    absent (toggling wireless debugging moves it, and adbd takes a moment), so one failure proves
 *    nothing; an unbounded retry would spin a phone that will never have adbd at all.
 *  - **Success is `id`, not "the socket opened".** A loopback listener can complete a TLS handshake
 *    and still not be a shell; only a real `id` output naming uid 2000 is evidence of one.
 */
object ArmPolicy {

    /** How many arms one attempt makes before giving up. */
    const val ATTEMPTS = 3

    /** The pause between two arms: long enough for adbd to finish coming up after a pairing. */
    const val BACKOFF_MS = 2_000L

    /** The thread name is the contract [onMainThread] checks, so a caller cannot claim the wrong one. */
    const val LOOP_THREAD = "pocket-agent-loop"

    /**
     * True when the caller is the main/UI thread, from which a shell round trip must never start.
     *
     * The two loopers are passed in rather than looked up here, so the rule is testable without an
     * Android runtime and the Service stays the only place that knows where the main looper comes from.
     */
    fun isMainThread(caller: Any?, main: Any?): Boolean = caller != null && caller === main

    /** What one `id` run says about the channel. */
    fun isShellIdentity(output: String): Boolean = output.contains("uid=2000(shell)")

    /**
     * Runs [arm] up to [ATTEMPTS] times, pausing [BACKOFF_MS] between attempts.
     *
     * Returns true for the first success. [sleep] is injected so a test does not spend six seconds
     * proving a loop.
     */
    fun retrying(
        arm: () -> Boolean,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        attempts: Int = ATTEMPTS,
        backoffMs: Long = BACKOFF_MS,
        onAttempt: (Int, Boolean) -> Unit = { _, _ -> },
    ): Boolean {
        var last = false
        for (attempt in 1..attempts) {
            last = runCatching(arm).getOrElse { false }
            onAttempt(attempt, last)
            if (last) return true
            if (attempt < attempts) runCatching { sleep(backoffMs) }
        }
        return last
    }
}
