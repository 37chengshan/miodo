package dev.pocketagent.appui.settings

import android.content.Context
import dev.pocketagent.agent.settings.SettingChange
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingProblem
import dev.pocketagent.agent.settings.SettingWriteResult
import dev.pocketagent.agent.settings.SettingsPage
import dev.pocketagent.agent.settings.SettingsPort
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.AppearancePrefs
import dev.pocketagent.appui.mascot.DelightPrefs
import dev.pocketagent.appui.ui.LiveFpsPref
import dev.pocketagent.secrets.PrefsKeyValueStore

/**
 * M04: the first batch of Miodo's own settings, read and written through the stores the pages already use.
 *
 * Compatible by construction: it writes the same SharedPreferences files and keys as `Names`, `AppearancePrefs`
 * and `LiveFpsPref`, so a name set by saying it and a name set on the naming card are the same value, and a
 * preference written here survives a restart exactly like one written by a page.
 *
 * [write] reads the value back before answering. The stores update synchronously in memory and the state holders
 * listen for the change, so the owner's screen refreshes without a relaunch — and a store that failed to keep the
 * value (a full disk, a modified file) becomes a failure line instead of a promise.
 */
class AppSettingsPort(
    context: Context,
    /**
     * Where "open the settings page" goes.
     *
     * Navigation is the host's, not this class's: the pages live in Compose, and this port must stay a plain
     * store adapter. Until the host installs a handler, an open request fails honestly (see [open]).
     */
    var openPage: ((SettingsPage) -> Unit)? = null,
) : SettingsPort {

    private val app = context.applicationContext
    private val names = app.getSharedPreferences(SettingsKeys.NAMES, Context.MODE_PRIVATE)
    private val look = app.getSharedPreferences(AppearancePrefs.PREFS, Context.MODE_PRIVATE)
    private val main = app.getSharedPreferences(SettingsKeys.APP, Context.MODE_PRIVATE)

    /** The same file the mascot's policy reads: one store, so the sentence and the page cannot disagree. */
    private val delight = DelightPrefs(
        PrefsKeyValueStore(app.getSharedPreferences(DelightPrefs.PREFS, Context.MODE_PRIVATE)),
    )

    override fun read(ids: Set<SettingId>): Map<SettingId, String?> = ids.associateWith { id ->
        when (id) {
            // Effective values, not raw ones: an unset agent name is the app's own name on screen, and a query
            // that answered "nothing" would send the owner looking for a setting they never had.
            SettingId.AgentName -> names.getString(SettingsKeys.NAMES_AGENT, "").orEmpty().trim()
                .ifBlank { app.getString(R.string.agent_name) }
            SettingId.OwnerName -> names.getString(SettingsKeys.NAMES_USER, "").orEmpty().trim()
            SettingId.Theme ->
                look.getString(AppearancePrefs.K_MODE, null)?.takeIf { it in SettingId.THEMES } ?: "system"
            SettingId.LiveFps -> {
                val fps = main.getInt(LiveFpsPref.KEY, DEFAULT_FPS)
                if (fps.toString() in SettingId.FPS) fps.toString() else DEFAULT_FPS.toString()
            }
            SettingId.DelightEnabled -> if (delight.enabled) "on" else "off"
        }
    }

    override fun write(change: SettingChange): SettingWriteResult {
        when (change.id) {
            SettingId.AgentName -> names.edit().putString(SettingsKeys.NAMES_AGENT, change.value).apply()
            SettingId.OwnerName -> names.edit().putString(SettingsKeys.NAMES_USER, change.value).apply()
            SettingId.Theme -> look.edit().putString(AppearancePrefs.K_MODE, change.value).apply()
            SettingId.LiveFps -> {
                val fps = change.value.toIntOrNull()
                    ?: return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                main.edit().putInt(LiveFpsPref.KEY, fps).apply()
            }
            SettingId.DelightEnabled -> delight.enabled = change.value == "on"
        }
        // Read back what the store *holds*, not the effective value: clearing a name stores "" and a getter that
        // falls back to the app name would then look like the write was ignored.
        val stored = stored(change.id)
        return if (stored == change.value) SettingWriteResult.Written(change.value)
        else SettingWriteResult.Failed(SettingProblem.InvalidValue)
    }

    override fun open(page: SettingsPage) {
        val handler = openPage ?: error("no settings navigation is wired yet")
        handler(page)
    }

    private fun stored(id: SettingId): String? = when (id) {
        SettingId.AgentName -> names.getString(SettingsKeys.NAMES_AGENT, "").orEmpty()
        SettingId.OwnerName -> names.getString(SettingsKeys.NAMES_USER, "").orEmpty()
        SettingId.Theme -> look.getString(AppearancePrefs.K_MODE, null)
        SettingId.LiveFps -> main.getInt(LiveFpsPref.KEY, -1).toString()
        SettingId.DelightEnabled -> if (delight.enabled) "on" else "off"
    }

    private companion object {
        const val DEFAULT_FPS = 60
    }
}

/**
 * The process's one settings port, so the host (which creates the session) and the UI (which wires navigation)
 * are looking at the same store adapter.
 */
object AppSettings {
    @Volatile
    var port: AppSettingsPort? = null
}

/**
 * The SharedPreferences names and keys the pages already wrote before M04. One copy, so the adapter and the state
 * holders cannot drift apart.
 */
internal object SettingsKeys {
    const val NAMES = "names"
    const val NAMES_AGENT = "agent"
    const val NAMES_USER = "user"
    const val NAMES_ASKED = "asked"

    /** The app's own preferences file: the live preview rate already lives here. */
    const val APP = "app"
}
