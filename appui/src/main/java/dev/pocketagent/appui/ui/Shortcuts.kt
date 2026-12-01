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

    fun unforget(key: String) {
        if (forgotten.remove(key)) save()
    }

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

    /**
     * Every pill there is, **before** use reorders them (AUDIT-G): the built-in examples with the owner's edits in
     * place, minus the ones they forgot, plus the ones they added. [rank] is this list reordered by use; the
     * settings page and the order helpers must see the same list or a shortcut the owner adds never shows up.
     */
    fun pills(examples: List<Shortcut>, apps: List<Shortcut>): List<Shortcut> {
        val out = examples.filter { it.key !in forgotten }.toMutableList()
        val left = edits.toMutableList()
        for (i in out.indices) left.firstOrNull { it.replaces == out[i].key }?.let { e -> out[i] = edited(e, apps); left.remove(e) }
        left.filter { it.replaces !in forgotten }.forEach { out += edited(it, apps) }
        return out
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

/**
 * AUDIT-G: what the owner chose for the home page's quick actions — how many rows, how many pills a row, which
 * ones and in what order, and whether the phone may recommend them from use.
 *
 * Kept in the same `shortcuts` file as the use record ([ShortcutStore]) so a pill's record, its edits and the
 * layout the owner picked are one thing, but in its own keys: the store's own JSON stays where it was.
 */
class ShortcutPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("shortcuts", Context.MODE_PRIVATE)

    /** 1..3 rows on the home page. */
    var rows: Int
        get() = prefs.getInt(KEY_ROWS, 2).coerceIn(MIN_ROWS, MAX_ROWS)
        set(value) { prefs.edit().putInt(KEY_ROWS, value.coerceIn(MIN_ROWS, MAX_ROWS)).apply() }

    /** Pills per row; 0 means "as many as fit the row" (the phone works it out from the width). */
    var perRow: Int
        get() = prefs.getInt(KEY_PER_ROW, 0).coerceIn(0, maxPerRow)
        set(value) { prefs.edit().putInt(KEY_PER_ROW, value.coerceIn(0, maxPerRow)).apply() }

    /** Recommend pills from use (frequency and recency); off means the owner's order, untouched. */
    var autoSuggest: Boolean
        get() = prefs.getBoolean(KEY_SUGGEST, true)
        set(value) { prefs.edit().putBoolean(KEY_SUGGEST, value).apply() }

    /** The pills that are on, in the owner's order: keys. Empty means "never touched" (all of them, built-in order). */
    var order: List<String>
        get() = prefs.getString(KEY_ORDER, null)?.split('\u0001')?.filter { it.isNotBlank() }.orEmpty()
        set(value) { prefs.edit().putString(KEY_ORDER, value.joinToString("\u0001")).apply() }

    /** Pills the owner turned off; kept so the list can show them again. */
    var hidden: Set<String>
        get() = prefs.getStringSet(KEY_HIDDEN, emptySet()).orEmpty()
        set(value) { prefs.edit().putStringSet(KEY_HIDDEN, value).apply() }

    /** All of it at once, for a composable that has to draw from one read. */
    fun snapshot() = Config(rows, perRow, autoSuggest, order, hidden)

    data class Config(val rows: Int, val perRow: Int, val autoSuggest: Boolean, val order: List<String>, val hidden: Set<String>)

    fun reset() {
        prefs.edit().remove(KEY_ROWS).remove(KEY_PER_ROW).remove(KEY_SUGGEST).remove(KEY_ORDER).remove(KEY_HIDDEN).remove("forgotten").apply()
    }

    companion object {
        const val MIN_ROWS = 1
        const val MAX_ROWS = 3
        /** The widest fixed row the phone will show: more than this and the row is cramped at any font. */
        const val maxPerRow = 5
        const val KEY_ROWS = "pref_rows"
        const val KEY_PER_ROW = "pref_per_row"
        const val KEY_SUGGEST = "pref_suggest"
        const val KEY_ORDER = "pref_order"
        const val KEY_HIDDEN = "pref_hidden"
    }
}

/**
 * The list as the home page shows it: the owner's order and hidden set first (a list the owner arranged is
 * never reordered under them), then — only while [autoSuggest] and only for the pills the owner has not
 * arranged — the recommendation from use, most used and most recent first.
 */
fun arrangeShortcuts(
    all: List<Shortcut>, order: List<String>, hidden: Set<String>, autoSuggest: Boolean, suggested: List<Shortcut>,
): List<Shortcut> {
    val arranged = if (order.isEmpty()) all else order.mapNotNull { k -> all.firstOrNull { it.key == k } } +
        all.filter { it.key !in order }
    val shown = arranged.filter { it.key !in hidden }
    if (!autoSuggest) return shown
    // Recommendation only fills the tail the owner never ordered; the head keeps their order exactly.
    val head = if (order.isEmpty()) emptyList() else shown.filter { it.key in order }
    val tail = shown.filter { it.key !in order }
    val recommended = suggested.filter { s -> tail.any { it.key == s.key } }.map { s -> tail.first { it.key == s.key } }
    return head + recommended + tail.filter { t -> recommended.none { it.key == t.key } }
}

/** How the list splits into rows: [ShortcutPrefs.rows] rows, [perRow] each (0 = one row's worth per row). */
fun shortcutRows(list: List<Shortcut>, rows: Int, perRow: Int): List<List<Shortcut>> {
    if (list.isEmpty()) return emptyList()
    val n = rows.coerceIn(ShortcutPrefs.MIN_ROWS, ShortcutPrefs.MAX_ROWS)
    // Fixed count: ceil so the last row is the short one; auto: split as evenly as the row count allows.
    val each = if (perRow > 0) perRow else maxOf(1, (list.size + n - 1) / n)
    return list.chunked(each).take(n)
}

/** Move one pill [delta] places in the owner's order; returns the new order (a no-op at either end). */
fun moveShortcut(order: List<String>, key: String, delta: Int): List<String> {
    val i = order.indexOf(key)
    if (i < 0) return order
    val j = (i + delta).coerceIn(0, order.lastIndex)
    if (i == j) return order
    return order.toMutableList().also { it.add(j, it.removeAt(i)) }
}

/** The order a list the owner has not arranged yet would have: the built-in one. */
fun defaultOrder(all: List<Shortcut>): List<String> = all.map { it.key }

/**
 * Pure parser and filler for `{slot}` placeholders inside shortcut templates (e.g. `用微信发消息给{联系人}`).
 */
object ShortcutTemplate {
    private val slotRegex = Regex("""\{([^{}]+)\}""")

    fun slots(template: String): List<String> =
        slotRegex.findAll(template).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.distinct().toList()

    fun hasSlots(template: String): Boolean = slotRegex.containsMatchIn(template)

    fun fill(template: String, values: Map<String, String>): String =
        slotRegex.replace(template) { m ->
            val name = m.groupValues[1].trim()
            values[name]?.trim().orEmpty().ifEmpty { m.value }
        }
}

