package dev.pocketagent.agent

import dev.pocketagent.secrets.KeyValueStore

/**
 * H2: whether the owner has already been told that muting failed — **once for the whole app, ever**.
 *
 * tt, 2026-11-23: muting must work; if it truly cannot, say it once. The first version of this was once per
 * app, which on a phone with a channel that fails for every app still produced one sentence per app — the noise
 * the rule exists to stop. The question the owner actually asked is "is this a thing that works here", and its
 * answer does not change between apps.
 *
 * A plain [KeyValueStore] rather than `SharedPreferences` so the rule is testable on the JVM; the app passes the
 * same `app` prefs file its own switches live in.
 *
 * A store that cannot be written is treated as **already told**: the failure is still in the device log, and
 * repeating every task is exactly the behaviour this replaces.
 */
class MuteNoticeBook(private val store: KeyValueStore) {

    /**
     * True when the owner has not been told yet; records that they have been.
     *
     * Recording happens on the first call, not after the sentence is drawn, so two runs racing each other cannot
     * both answer true.
     */
    fun firstTime(): Boolean = if (told()) false else store.put(KEY, "1")

    /** True when the one sentence has already been said (in this install). */
    fun told(): Boolean = store.get(KEY) != null

    /**
     * Forget the fact, so the next failure is reported again.
     *
     * For the settings/repair surface and the tests: a re-pair or an explicit "tell me again" is a new install's
     * worth of trust, not a reason to stay silent forever.
     */
    fun forget() {
        store.remove(KEY)
    }

    companion object {
        /** Its own key in the app prefs file: visible, and nobody will confuse it with a switch. */
        const val KEY = "mute_failure_reported_once"
    }
}
