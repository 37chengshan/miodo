package dev.pocketagent.agent

import dev.pocketagent.secrets.KeyValueStore

/**
 * G4: which apps' mute failures the owner has already been told about — once per app, ever.
 *
 * tt, 2026-11-23: muting is the app's own job; when it truly cannot be done, say so once for that app rather than
 * on every task. The device layer decides *whether* an attempt failed (see `MuteOutcome`); this decides whether that
 * failure earns a sentence this time.
 * tt, 2026-11-23: muting must work; if it truly cannot, say it once. The first version of this was once per
 * app, which on a phone with a channel that fails for every app still produced one sentence per app — the noise
 * the rule exists to stop. The question the owner actually asked is "is this a thing that works here", and its
 * answer does not change between apps.
 *
 * A plain [KeyValueStore] rather than `SharedPreferences` so the rule is testable on the JVM, and the app passes
 * the same `app` prefs file its own switches live in.
 *
 * A store that cannot be written is treated as **already told**: the failure is still in the device log, and the
 * behaviour this replaces — the same sentence on every task — is exactly what must not come back.
 */
class MuteNoticeBook(private val store: KeyValueStore) {

    /**
     * True when [pkg] has not been reported before; records it as reported.
     *
     * Recording happens on the first call, not after the sentence is drawn: two runs racing on the same app would
     * otherwise both answer true and the owner gets the line twice.
     */
    fun firstTime(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val told = told()
        if (pkg in told) return false
        val next = told + pkg
        return if (store.put(KEY, next.sorted().joinToString("\n"))) true else false
    }

    /** The apps already reported. Exposed for the settings/repair surface (and the test). */
    fun reported(): Set<String> = told()

    /** Forget one app, so its next failure is reported again (a re-pair, or the owner asking to be told). */
    fun forget(pkg: String) {
        val next = told() - pkg
        store.put(KEY, next.sorted().joinToString("\n"))
    }

    private fun told(): Set<String> =
        store.get(KEY)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    companion object {
        /** Its own key in the app prefs file: the switches there are booleans nobody will confuse with this. */
        const val KEY = "mute_failure_reported"
    }
}
