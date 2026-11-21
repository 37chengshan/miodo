package dev.pocketagent.agent.vision

import android.content.Context

/**
 * W1e: the owner's switch for sending screenshots to a vision model.
 *
 * **On by default** (tt 2026-11-20): the fallback exists to make the loop work on the pages the tree cannot
 * describe, and a feature nobody knows to turn on is a feature that does not work. The privacy rule — a protected
 * screen is never sent — is not affected by this switch and cannot be turned off from here.
 *
 * Read live on every decision rather than cached, for the same reason the hands-off switch is: the owner turning it
 * off must apply to the very next screen, not to the next process.
 */
object VisionPref {
    /** The preference key, exported so a settings page and this class cannot disagree about its name. */
    const val KEY = "vision_fallback"

    /** True when screenshots may be sent. Absent means on. */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY, true)

    fun set(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY, on).apply()
    }

    /**
     * The same value as a `StateFlow`, for a settings page.
     *
     * This is a **snapshot at the moment it is called**, not a live stream: the only writer is [set], which the page
     * itself calls, so the page already knows the new value and does not need to be told. A live flow here would need
     * a listener registry that nothing else uses — a mechanism that exists only to be maintained.
     */
    fun snapshotFlow(context: Context): kotlinx.coroutines.flow.StateFlow<Boolean> =
        kotlinx.coroutines.flow.MutableStateFlow(enabled(context))

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)
}
