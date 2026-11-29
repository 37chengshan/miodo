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

    /**
     * How long the whole arming may take before the answer is "no shell", in milliseconds.
     *
     * Counting attempts was not a budget: one attempt is an mDNS lookup plus a walk of the ephemeral port
     * range, and on the emulator that measured 27–44 seconds — so "three attempts" was up to two minutes of a
     * task sitting on its first step. AUTO-STALL: a task must know within ten seconds whether it has a hidden
     * screen, so the deadline is what bounds the work and the attempt count is only a secondary stop.
     */
    const val BUDGET_MS = 8_000L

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

    /** True when a failed attempt cannot be made different by trying again. */
    fun hopeless(noAdbPort: Boolean, wirelessDebuggingOn: Boolean): Boolean = noAdbPort || !wirelessDebuggingOn

    /**
     * Runs [arm] up to [ATTEMPTS] times, pausing [BACKOFF_MS] between attempts — and never starting one
     * that cannot finish before [deadlineAtMs].
     *
     * Returns true for the first success. [sleep] is injected so a test does not spend six seconds proving a
     * loop; [now] is injected for the same reason, and it is what makes the deadline a property a test can
     * move instead of a wall it has to wait on.
     *
     * An attempt that is already running when the deadline passes is left to finish on its own thread (the
     * caller bounds it separately): abandoning a half-run shell command mid-write is how a pair of
     * transports ends up disagreeing about who owns the lease.
     */
    fun retrying(
        arm: () -> Boolean,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        attempts: Int = ATTEMPTS,
        backoffMs: Long = BACKOFF_MS,
        onAttempt: (Int, Boolean) -> Unit = { _, _ -> },
        deadlineAtMs: Long = Long.MAX_VALUE,
        now: () -> Long = System::currentTimeMillis,
        /** Asked after a failed attempt: true when another one cannot differ (wireless debugging is off). */
        hopeless: () -> Boolean = { false },
    ): Boolean {
        var last = false
        for (attempt in 1..attempts) {
            if (now() >= deadlineAtMs) return last
            last = runCatching(arm).getOrElse { false }
            onAttempt(attempt, last)
            if (last) return true
            if (hopeless()) return false
            if (attempt < attempts) {
                // The pause is part of the budget: a deadline that only stops the *next* attempt still
                // spends this one sleeping.
                val left = deadlineAtMs - now()
                if (left <= 0) return last
                runCatching { sleep(minOf(backoffMs, left)) }
            }
        }
        return last
    }
}
