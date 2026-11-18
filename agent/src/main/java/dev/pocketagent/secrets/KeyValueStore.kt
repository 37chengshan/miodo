package dev.pocketagent.secrets

import android.content.SharedPreferences

/**
 * The slice of `SharedPreferences` the secret/config stores need, as an interface so JVM unit tests
 * run without Robolectric and with no framework stubs.
 */
interface KeyValueStore {
    fun get(key: String): String?

    /** True only when the value is durably stored; a secret must not be reported saved otherwise. */
    fun put(key: String, value: String): Boolean

    /**
     * Writes every entry in one transaction: either all values are durable or none is. Used for the
     * three model-settings fields, which must never be observed half-updated.
     */
    fun putAll(values: Map<String, String>): Boolean

    fun remove(key: String): Boolean

    fun clear(): Boolean
}

/**
 * Android implementation. Writes use `commit()`: for a secret, "the phone has it" has to be true
 * before the caller deletes the only other copy (the legacy plaintext), and `apply()` cannot say.
 */
class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String): Boolean =
        prefs.edit().putString(key, value).commit()

    override fun putAll(values: Map<String, String>): Boolean {
        if (values.isEmpty()) return true
        val editor = prefs.edit()
        for ((key, value) in values) editor.putString(key, value)
        return editor.commit()
    }

    override fun remove(key: String): Boolean =
        prefs.edit().remove(key).commit()

    override fun clear(): Boolean =
        prefs.edit().clear().commit()
}
