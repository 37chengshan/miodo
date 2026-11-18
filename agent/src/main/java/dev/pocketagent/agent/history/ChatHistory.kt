package dev.pocketagent.agent.history

import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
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

    fun encode(chats: List<StoredChat>): String {
        val root = JSONObject().put("version", VERSION)
        val list = JSONArray()
        chats.take(MAX_CHATS).forEach { chat ->
            list.put(
                JSONObject()
                    .put("id", chat.id)
                    .put("title", chat.title)
                    .put("at", chat.at)
                    .put("rows", encodeRows(chat.rows.takeLast(MAX_ROWS_PER_CHAT))),
            )
        }
        return root.put("chats", list).toString()
    }

    /** Empty when the text is not this format; a corrupt history must never stop the app opening. */
    fun decode(text: String?): List<StoredChat> {
        if (text.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        if (root.optInt("version", -1) != VERSION) return emptyList()
        val list = root.optJSONArray("chats") ?: return emptyList()
        val out = ArrayList<StoredChat>(list.length())
        for (i in 0 until list.length()) {
            val chat = list.optJSONObject(i) ?: continue
            val id = chat.optLong("id", 0L)
            if (id == 0L) continue
            val rows = decodeRows(chat.optJSONArray("rows"))
            if (rows.isEmpty()) continue
            out.add(StoredChat(id, chat.optString("title").ifBlank { "…" }, chat.optLong("at", id), rows))
        }
        return out
    }

    private fun encodeRows(rows: List<Row>): JSONArray = JSONArray().apply {
        rows.forEach { row ->
            put(when (row) {
                is Row.User -> JSONObject().put("k", "user").put("id", row.id).put("text", row.text).put("at", row.at)
                    .putMaybe("reaction", row.reaction).putQuote(row.quote)
                is Row.Assistant -> JSONObject().put("k", "assistant").put("id", row.id).put("text", row.text)
                    .putMaybe("reaction", row.reaction).putQuote(row.quote)
                is Row.Task -> JSONObject()
                    .put("k", "task")
                    .put("id", row.id)
                    .put("title", row.title)
                    .put("app", row.app)
                    .put("pkg", row.pkg)
                    .put("state", row.state.name)
                    .put("startedAt", row.startedAt)
                    .put("endedAt", row.endedAt ?: JSONObject.NULL)
                    .put("upcoming", JSONArray(row.upcoming))
                    .put("steps", JSONArray().apply {
                        row.steps.forEach { step ->
                            put(JSONObject().put("text", step.text).put("state", step.state.name))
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
                    if (id != 0L && text.isNotEmpty()) rows.add(Row.User(id, text, o.optLong("at", 0L), o.reaction(), o.quote()))
                }

                "assistant" -> {
                    val text = o.optString("text")
                    if (id != 0L && text.isNotEmpty()) rows.add(Row.Assistant(id, text, o.reaction(), o.quote()))
                }

                "task" -> {
                    if (id == 0L) continue
                    val state = enumOr<TaskState>(o.optString("state")) ?: continue
                    val stepsArray = o.optJSONArray("steps") ?: JSONArray()
                    val steps = ArrayList<Step>(stepsArray.length())
                    for (s in 0 until stepsArray.length()) {
                        val step = stepsArray.optJSONObject(s) ?: continue
                        val stepState = enumOr<StepState>(step.optString("state")) ?: continue
                        steps.add(Step(step.optString("text"), stepState))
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
 * AUDIT-H: reactions and quotes are optional on purpose. A history written before this build has neither, and one
 * written after it must still open in a build that does not know them — so an absent key is simply "none".
 */
private fun JSONObject.putMaybe(key: String, value: String?): JSONObject = if (value.isNullOrEmpty()) this else put(key, value)

private fun JSONObject.putQuote(q: Quote?): JSONObject =
    if (q == null) this else put("quote", JSONObject().put("id", q.id).put("excerpt", q.excerpt))

private fun JSONObject.reaction(): String? = optString("reaction").ifEmpty { null }

private fun JSONObject.quote(): Quote? {
    val q = optJSONObject("quote") ?: return null
    val id = q.optLong("id", 0L)
    if (id == 0L) return null
    return Quote(id, q.optString("excerpt"))
}
