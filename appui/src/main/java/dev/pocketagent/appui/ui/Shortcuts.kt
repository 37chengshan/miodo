package dev.pocketagent.appui.ui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/*
 * The home page's quick actions, worked out on this phone from what the owner did before (after Poki iOS
 * `HomeShortcuts.swift`, AGPL-3.0; written for Android here). Nothing is uploaded and no model is asked.
 * In order: requests the owner sent at least twice (similar wordings counted as one) that begin with an app,
 * then the default examples. The owner's edits keep their place; Forget hides a pill for good.
 * A tap only fills the message field — the owner sends it.
 */

data class Edit(val replaces: String, val sentence: String, val pkg: String?)

class ShortcutStore(context: Context) {
    private val prefs = context.getSharedPreferences("shortcuts", Context.MODE_PRIVATE)
    private data class Request(val text: String, val at: Long)

    private val requests = mutableListOf<Request>()
    private val forgotten = mutableSetOf<String>()
    private val edits = mutableListOf<Edit>()

    init {
        runCatching { JSONArray(prefs.getString("requests", "[]")).let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { requests += Request(it.getString("t"), it.getLong("at")) } } }
        forgotten += prefs.getStringSet("forgotten", emptySet()).orEmpty()
        runCatching { JSONArray(prefs.getString("edits", "[]")).let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { edits += Edit(it.getString("r"), it.getString("s"), it.optString("p").ifEmpty { null }) } } }
    }

    /** What the owner sent, kept so similar requests can become a pill. The newest 200. */
    fun record(text: String, now: Long = System.currentTimeMillis()) {
        if (text.isBlank() || isPrivate(text)) return
        requests += Request(text.trim(), now)
        while (requests.size > 200) requests.removeAt(0)
        save()
    }

    fun forget(key: String) { forgotten += key; edits.removeAll { it.replaces == key }; save() }

    fun edit(replaces: String, sentence: String, pkg: String?) {
        edits.removeAll { it.replaces == replaces }
        edits += Edit(replaces, sentence.trim(), pkg); save()
    }

    fun rank(examples: List<Shortcut>, apps: List<Shortcut>, now: Long = System.currentTimeMillis()): List<Shortcut> {
        val out = mutableListOf<Shortcut>()
        fun taken(key: String) = key.isEmpty() || key in forgotten || out.any { it.key == key }
        // Requests made at least twice in the last 60 days, most frequent and recent first.
        val recent = requests.filter { now - it.at < 60L * 86_400_000 }
        recent.groupBy { normalize(it.text) }.filter { it.value.size >= 2 }
            .entries.sortedByDescending { (_, g) -> g.size * decay(now - g.maxOf { it.at }) }
            .forEach { (key, g) -> if (!taken(key)) pill(g.maxBy { it.at }.text, key, apps)?.let { out += it } }
        examples.forEach { if (!taken(it.key)) out += it }
        val limit = maxOf(6, examples.size)
        val pills = out.take(limit).toMutableList()
        // The owner's edits take the place of the pill they replaced, or go at the end.
        val left = edits.toMutableList()
        for (i in pills.indices) left.firstOrNull { it.replaces == pills[i].key }?.let { e -> pills[i] = edited(e, apps); left.remove(e) }
        left.filter { it.replaces !in forgotten }.forEach { pills += edited(it, apps) }
        while (pills.size > limit) { val i = pills.indexOfLast { !it.edited }; if (i < 0) break; pills.removeAt(i) }
        return pills
    }

    private fun save() {
        prefs.edit()
            .putString("requests", JSONArray(requests.map { JSONObject().put("t", it.text).put("at", it.at) }).toString())
            .putStringSet("forgotten", forgotten.toSet())
            .putString("edits", JSONArray(edits.map { JSONObject().put("r", it.replaces).put("s", it.sentence).put("p", it.pkg ?: "") }).toString())
            .apply()
    }

    companion object {
        /** Similar wordings share a key: case, spaces and punctuation do not count. */
        fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        private fun decay(ageMs: Long) = 1.0 / (1.0 + ageMs / 86_400_000.0 / 7.0)
        /** Codes, passwords and card numbers never become a pill. */
        fun isPrivate(s: String) = Regex("""\d{6,}|密码|验证码|password|passcode|\bpin\b""", RegexOption.IGNORE_CASE).containsMatchIn(s)

        private val openings = listOf("please ", "can you ", "could you ", "help me ", "请帮我", "帮我", "麻烦", "请")
        private val verbs = listOf("open ", "go to ", "in ", "打开", "去", "在", "用")
        private val joints = listOf("and ", "then ", "to ", "里", "上", "中", "然后")
        private fun String.trimJunk() = trim { it.isWhitespace() || it in ",，.。:：;；!！?？、" }

        /** The app a request names first and what it asks there; null when it names no known app or nothing is left. */
        fun leading(words: String, apps: List<Shortcut>): Pair<Shortcut, String>? {
            var s = words.trim()
            for (lead in listOf(openings, verbs)) lead.firstOrNull { s.lowercase().startsWith(it) }?.let { s = s.drop(it.length).trim() }
            val app = apps.sortedByDescending { it.app.length }.firstOrNull { s.lowercase().startsWith(it.app.lowercase()) } ?: return null
            var action = s.drop(app.app.length).trimJunk()
            joints.firstOrNull { action.lowercase().startsWith(it) }?.let { action = action.drop(it.length).trimJunk() }
            return if (action.isEmpty()) null else app to action
        }

        fun pill(text: String, key: String, apps: List<Shortcut>): Shortcut? =
            leading(text, apps)?.let { (app, action) -> Shortcut(app.pkg, app.app, action, text, app.brand, key) }

        fun edited(e: Edit, apps: List<Shortcut>): Shortcut {
            val app = apps.firstOrNull { it.pkg == e.pkg }
            val lead = leading(e.sentence, apps)
            val action = if (lead != null && lead.first.pkg == app?.pkg) lead.second else e.sentence
            return Shortcut(app?.pkg.orEmpty(), app?.app.orEmpty(), action, e.sentence, app?.brand ?: 0xFF0177FD, e.replaces, edited = true)
        }

        /** The sentence once another app is picked: the name it begins with swapped, or the new one put in front. */
        fun sentenceFor(sentence: String, pkg: String?, apps: List<Shortcut>, zh: Boolean): String {
            val lead = leading(sentence, apps)
            val picked = apps.firstOrNull { it.pkg == pkg }
            if (lead != null && lead.first.pkg == pkg) return sentence
            val rest = lead?.second ?: sentence
            return when { picked == null -> rest; zh -> "打开${picked.app}，$rest"; else -> "In ${picked.app}, $rest" }
        }
    }
}
