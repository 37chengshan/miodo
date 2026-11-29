package dev.pocketagent.agent

import dev.pocketagent.secrets.KeyValueStore

/**
 * H2 / VIVO-BUGS C2: whether the owner has already been told that muting failed **for one app**.
 *
 * tt, 2026-11-28: at most one sentence per app, not per task and not once for the whole install. The previous port
 * was per app but did not persist; the next one became global after a vivo build where the channel failed for every
 * app. The requirement now is specifically per app: a second app's failure is its own fact, and the same app never
 * gets the sentence twice.
 *
 * The record lives in the app's prefs file as one key per package, so it survives tasks and process restarts; a
 * re-pair may call [forget] for a package to make the next failure news again. A store that cannot be written is
 * treated as **already told** for that app: saying nothing is better than the every-task promise this replaces,
 * and the device log still has every attempt.
 */
class MuteNoticeBook(private val store: KeyValueStore) {

    /**
     * True when [app] has not been told yet; records that it has been.
     *
     * Recording happens on the first call, not after the sentence is drawn, so two runs racing each other cannot
     * both answer true for the same app.
     */
    fun firstTime(app: String): Boolean = if (told(app)) false else store.put(key(app), "1")

    /** True when this app's one sentence has already been said. */
    fun told(app: String): Boolean = store.get(key(app)) != null

    /** Forget [app]'s record, so its next failure is reported again. Other apps are untouched. */
    fun forget(app: String) {
        store.remove(key(app))
    }

    private fun key(app: String): String = "$KEY:$app"

    companion object {
        /** The prefix of the per-app keys in the app prefs file: visible, and nobody will confuse them with a switch. */
        const val KEY = "mute_failure_reported_once"
    }
}
