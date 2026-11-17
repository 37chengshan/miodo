package dev.pocketagent.secrets

import android.content.SharedPreferences

/**
 * The slice of `SharedPreferences` the secret/config stores need, as an interface so JVM unit tests
 * run without Robolectric and with no framework stubs.
 */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
    fun clear()
}

/** Android implementation. `apply()` is memory-first, so a write is visible to the next read at once. */
class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}
