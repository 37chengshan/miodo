package dev.pocketagent.agent.vision

import android.content.Context

/** The owner's choice about sending a task screenshot to the configured vision model. */
object VisionPref {
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("vision_fallback", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("vision_fallback", enabled).apply()
    }
}
