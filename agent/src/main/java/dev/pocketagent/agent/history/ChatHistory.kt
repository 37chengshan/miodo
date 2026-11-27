package dev.pocketagent.agent.history

import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepKind
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import org.json.JSONArray
import org.json.JSONObject

/** One saved conversation: its title, when it was last touched, and every row as it was shown. */
data class StoredChat(val id: Long, val title: String, val at: Long, val rows: List<Row>)

/**
 * Where conversations live between starts. Implementations must be crash-safe enough that a half
 * written file reads as "no history" rather than as an exception, and must never be given a secret
 * (the model key lives in its own store; nothing here touches it).
 */
interface ChatStorage {
    fun load(): List<StoredChat>
    fun save(chats: List<StoredChat>)
}

/**
 * Rows -> JSON and back. A row this version does not understand is skipped, not fatal: an old or
 * newer build's history should show what it can, never fail to open.
 */
object ChatCodec {

    /** Bumped only when the format changes in a way older builds cannot read. */
    const val VERSION = 1

    const val MAX_CHATS = 50
    const val MAX_ROWS_PER_CHAT = 500

    /**
     * Whole-document budget. Per-thought the cap is 8 KB, but 50 chats x 500 rows would still be
     * ~65 MiB of reasoning: the file is parsed at startup, so the oldest chats are dropped until the
     * encoded text fits. Chat count/row count limits stay, they just cannot bound bytes.
     */
    const val MAX_BYTES = 4 * 1024 * 1024

    /**
     * The newest conversations that fit [MAX_BYTES] of UTF-8, oldest dropped first.
     *
     * Each chat is serialized once and measured in bytes: the budget is a byte budget (a Chinese
     * thought is three bytes per character, one UTF-16 unit), and re-encoding the whole document per
     * dropped chat would copy megabytes on the writer thread for no reason.
     */
    fun encode(chats: List<StoredChat>): String {
        val encoded = chats.take(MAX_CHATS).map { chat ->
            JSONObject()
                .put("id", chat.id)
                .put("title", chat.title)
                .put("at", chat.at)
                .put("rows", encodeRows(chat.rows.takeLast(MAX_ROWS_PER_CHAT)))
                .toString()
        }
        // The document without any chat: version plus the empty array, its commas and braces.
        val emptyBytes = JSONObject().put("version", VERSION).put("chats", JSONArray()).toString()
            .toByteArray(Charsets.UTF_8).size
        var bytes = emptyBytes
        var kept = 0
        for (entry in encoded) {
            val size = entry.toByteArray(Charsets.UTF_8).size + if (kept > 0) 1 else 0 // the comma
            // The newest chat always goes in, even alone and oversized: dropping it would lose the
            // conversation the user is in for a budget no row could then honour anyway.
            if (kept > 0 && bytes + size > MAX_BYTES) break
            bytes += size
            kept++
        }
        val list = JSONArray()
        for (i in 0 until kept) list.put(JSONObject(encoded[i]))
        return JSONObject().put("version", VERSION).put("chats", list).toString()
    }

    /** Empty when the text is not this format; a corrupt history must never stop the app opening. */
    fun decode(text: String?): List<StoredChat> = decodeStored(text).orEmpty()

    /** Null requests backup recovery; an explicitly empty chat array is a valid deletion. */
    internal fun decodeStored(text: String?): List<StoredChat>? {
        if (text.isNullOrBlank()) return null
        // A NUL is never written by the encoder, and the tokener reports end of input as the same character.
        if (text.indexOf(0.toChar()) >= 0) return null
        // One document and nothing after it: JSONObject(String) stops at the first value, so a valid empty
        // object followed by garbage would read as a deletion and hide the backup.
        val tokener = org.json.JSONTokener(text)
        val root = runCatching { tokener.nextValue() as? JSONObject }.getOrNull() ?: return null
        if (runCatching { tokener.nextClean() }.getOrNull() != 0.toChar()) return null
        if (root.optInt("version", -1) != VERSION) return null
        val list = root.optJSONArray("chats") ?: return null
        val out = ArrayList<StoredChat>(list.length())
        for (i in 0 until list.length()) {
            val chat = list.optJSONObject(i) ?: continue
            val id = chat.optLong("id", 0L)
            if (id == 0L) continue
            val rows = decodeRows(chat.optJSONArray("rows"))
            if (rows.isEmpty()) continue
            out.add(StoredChat(id, chat.optString("title").ifBlank { "…" }, chat.optLong("at", id), rows))
        }
        return out.takeIf { it.isNotEmpty() || list.length() == 0 }
    }

    private fun encodeRows(rows: List<Row>): JSONArray = JSONArray().apply {
        rows.forEach { row ->
            put(when (row) {
                is Row.User -> JSONObject().put("k", "user").put("id", row.id).put("text", row.text).put("at", row.at)
                    .putQuote(row.quote)
                is Row.Assistant -> JSONObject().put("k", "assistant").put("id", row.id).put("text", row.text)
                    .putQuote(row.quote)
                is Row.Thought -> JSONObject()
                    .put("k", "thought")
                    .put("id", row.id)
                    // The cap is not a decode-only rule: an in-memory restore can carry an oversized
                    // row, and the file must still honour 8 KB.
                    .put("text", Row.Thought.capped(row.text))
                    .put("startedAt", row.startedAt)
                    .put("endedAt", row.endedAt ?: JSONObject.NULL)
                is Row.Task -> JSONObject()
                    .put("k", "task")
                    .put("id", row.id)
                    .put("title", row.title)
                    .put("app", row.app)
                    .put("pkg", row.pkg)
                    .put("state", row.state.name)
                    .put("startedAt", row.startedAt)
                    .put("endedAt", row.endedAt ?: JSONObject.NULL)
                    .put("reason", row.reason ?: JSONObject.NULL)
                    .put("suggestion", row.suggestion?.name ?: JSONObject.NULL)
                    .put("upcoming", JSONArray(row.upcoming))
                    .put("steps", JSONArray().apply {
                        row.steps.forEach { step ->
                            put(JSONObject().put("text", step.text).put("state", step.state.name).apply {
                                if (step.kind != StepKind.Normal) put("kind", step.kind.name)
                            })
                        }
                    })
            })
        }
    }

    private fun decodeRows(array: JSONArray?): List<Row> {
        if (array == null) return emptyList()
        val rows = ArrayList<Row>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            when (o.optString("k")) {
                "user" -> {
                    val text = o.optString("text")
                    if (id != 0L && text.isNotEmpty()) rows.add(Row.User(id, text, o.optLong("at", 0L), o.quote()))
                }

                "assistant" -> {
                    val text = o.optString("text")
                    if (id != 0L && text.isNotEmpty()) rows.add(Row.Assistant(id, text, o.quote()))
                }

                "thought" -> {
                    if (id == 0L) continue
                    // A thought saved while the app died is history now: it ends when it started.
                    val startedAt = o.optLong("startedAt", 0L)
                    val endedAt = if (o.isNull("endedAt")) startedAt else o.optLong("endedAt", startedAt)
                    // A file written by an older build (or edited by hand) still obeys the cap.
                    rows.add(Row.Thought(id, Row.Thought.capped(o.optString("text")), startedAt, endedAt))
                }

                "task" -> {
                    if (id == 0L) continue
                    val state = enumOr<TaskState>(o.optString("state")) ?: continue
                    val stepsArray = o.optJSONArray("steps") ?: JSONArray()
                    val steps = ArrayList<Step>(stepsArray.length())
                    for (s in 0 until stepsArray.length()) {
                        val step = stepsArray.optJSONObject(s) ?: continue
                        val stepState = enumOr<StepState>(step.optString("state")) ?: continue
                        steps.add(Step(step.optString("text"), stepState, enumOr<StepKind>(step.optString("kind")) ?: StepKind.Normal))
                    }
                    if (steps.isEmpty()) continue
                    val upcomingArray = o.optJSONArray("upcoming") ?: JSONArray()
                    val upcoming = ArrayList<String>(upcomingArray.length())
                    for (u in 0 until upcomingArray.length()) upcomingArray.optString(u).takeIf { it.isNotEmpty() }?.let { upcoming.add(it) }
                    rows.add(
                        Row.Task(
                            id = id,
                            title = o.optString("title"),
                            app = o.optString("app"),
                            pkg = o.optString("pkg"),
                            steps = steps,
                            upcoming = upcoming,
                            state = state,
                            startedAt = o.optLong("startedAt", 0L),
                            endedAt = if (o.isNull("endedAt")) null else o.optLong("endedAt", 0L),
                            reason = o.optString("reason").takeIf { it.isNotEmpty() && !o.isNull("reason") },
                            suggestion = enumOr<dev.pocketagent.agent.ModelSuggestion>(o.optString("suggestion")),
                        ),
                    )
                }
            }
        }
        return rows
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }
}

/*
 * AUDIT-H: a quote is optional on purpose. A history written before this build has none, and one written after it
 * must still open in a build that does not know it — an absent key is simply "none".
 *
 * Reactions were removed; their key needs no reader. `optJSONObject`/`optString` are never trusted for unknown
 * fields, so an old history that still carries `reaction` opens exactly as it did before.
 */
private fun JSONObject.putQuote(q: Quote?): JSONObject =
    if (q == null) this else put("quote", JSONObject().put("id", q.id).put("excerpt", q.excerpt))

private fun JSONObject.quote(): Quote? {
    val q = optJSONObject("quote") ?: return null
    val id = q.optLong("id", 0L)
    if (id == 0L) return null
    return Quote(id, q.optString("excerpt"))
}
