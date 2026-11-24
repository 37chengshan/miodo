package dev.pocketagent.m0c.display

/**
 * F6 (VIVO-FINDINGS-1123PM): how long looking for adbd's port is worth, given what is actually true.
 *
 * The device finding: with **no wireless-debugging port at all** (`no_adb_port`), arming still spent the full eight
 * seconds. A task then waited eight seconds to be told something the phone already knew. The opposite mistake is just
 * as bad — mDNS is how a port appears *after* pairing, and Android sometimes advertises it a second or two late, so
 * "nothing answered in the first millisecond" must not mean "give up now".
 *
 * So the budget is chosen from evidence, not from hope:
 *  - a port that worked before, or one mDNS still lists, is worth the full remaining budget;
 *  - nothing found yet but the owner paired recently (mDNS may be about to advertise) gets a short window;
 *  - nothing found and no pairing identity is an immediate no: no port, no certificate, no channel.
 */
object PortSearch {

    /** What is known before the first lookup. */
    data class Facts(
        /** A port that worked on a previous arm and is still remembered. */
        val cachedPort: Boolean,
        /** A pairing identity exists on disk: this phone has paired at least once. */
        val hasIdentity: Boolean,
        /** The system reports a wireless-debugging port right now (a system property, not a guess). */
        val systemPortKnown: Boolean,
    )

    /**
     * How long to look, in milliseconds, bounded by [remainingMs].
     *
     * [QUICK_MS] is the "nothing to go on" answer: a single mDNS lookup's worth, so a port that is advertised *right
     * now* is still found, and a phone with no port at all is told so in about a second instead of eight.
     */
    fun budgetMs(facts: Facts, remainingMs: Long): Long {
        if (remainingMs <= 0) return 0
        return when {
            // Something points at a live port: the whole budget is fair to spend proving it.
            facts.cachedPort || facts.systemPortKnown -> remainingMs
            // Paired, but nothing advertises yet: mDNS can arrive a moment later, so keep a window for it.
            facts.hasIdentity -> minOf(remainingMs, PAIRED_WINDOW_MS)
            // Never paired and no port: there is no channel to wait for.
            else -> minOf(remainingMs, QUICK_MS)
        }
    }

    /** One mDNS lookup's worth: enough to catch a port that is already advertised, not enough to stall a task. */
    const val QUICK_MS = 1_200L

    /** The window a paired-but-not-yet-advertised phone gets: mDNS records have been seen ~1 s late (5560). */
    const val PAIRED_WINDOW_MS = 3_000L
}
