package dev.pocketagent.agent.trigger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * D2: the hand-off from a cold alarm to the session that will actually run the plan.
 *
 * Before this file, `TriggerRuntime.fire` with no host armed nothing: the window was never claimed, and the plan
 * waited until the owner next opened the app. Now the alarm's process claims the window through [ColdTriggerHost]
 * (which records one [ColdDispatchEntry] and starts the run service), and the session that the service brings up
 * drains the entries — starting each run with its own window key, so the window's result and the plan's slot are
 * the same facts the in-app path records.
 *
 * A stale entry is *not* silently run: the window has been claimed for too long, so it is reported as "need the
 * person" (the owner sees a plan that needs their attention) rather than as a successful run or a lost one. The
 * same applies when the session refuses the hand-off. Nothing here deletes the window ledger; the store stays the
 * truth.
 */
data class ColdDispatchEntry(
    val goal: String,
    val windowKey: String,
    val checkGoal: String?,
    val targetPkg: String?,
    val enqueuedAtMs: Long,
)

object ColdDispatch {
    const val FILE_NAME = "cold-dispatch.json"

    /** Older than this, the hand-off is not a run the session can take: its window has been open far too long. */
    const val STALE_MS = 10L * 60 * 1000

    private val lock = Any()

    private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    /** Records one entry; false when it could not be written (the caller then refuses the dispatch). */
    @Synchronized
    fun append(context: Context, entry: ColdDispatchEntry): Boolean {
        synchronized(lock) {
            val all = runCatching { read(context) }.getOrDefault(emptyList())
                .filterNot { it.windowKey == entry.windowKey } + entry
            return runCatching { write(context, all) }.getOrDefault(false)
        }
    }

    /** What the next session would take; does not clear (the tests and the plans page read it). */
    @Synchronized
    fun peek(context: Context): List<ColdDispatchEntry> = synchronized(lock) {
        runCatching { read(context) }.getOrDefault(emptyList())
    }

    /** Removes every entry, returning them in the order they were recorded. */
    @Synchronized
    fun take(context: Context): List<ColdDispatchEntry> = synchronized(lock) {
        val all = runCatching { read(context) }.getOrDefault(emptyList())
        if (runCatching { write(context, emptyList()) }.getOrDefault(false)) all else emptyList()
    }

    /** A refused service start must not leave an entry that a later app launch silently executes. */
    @Synchronized
    fun remove(context: Context, windowKey: String): Boolean = synchronized(lock) {
        runCatching { write(context, read(context).filterNot { it.windowKey == windowKey }) }.getOrDefault(false)
    }

    /**
     * The session's start: every recorded hand-off is either started through [host] with its own window key, or
     * reported as needing the person (stale, or refused by the host). [nowMs] is injectable for the fake-clock
     * tests; the production call uses [System.currentTimeMillis].
     */
    @Synchronized
    fun drain(
        context: Context,
        host: TriggerHost,
        nowMs: Long = System.currentTimeMillis(),
        onUnstarted: (ColdDispatchEntry, String) -> Unit = { entry, reason ->
            runCatching { TriggerRuntime.needsOwner(context, entry.windowKey, reason) }
        },
    ) {
        val entries = take(context)
        for (entry in entries) {
            if (nowMs - entry.enqueuedAtMs > STALE_MS) {
                onUnstarted(entry, "the cold alarm's hand-off is ${nowMs - entry.enqueuedAtMs} ms old; " +
                    "the run did not start and needs the owner")
                continue
            }
            val started = runCatching {
                host.startScheduledFor(entry.goal, entry.windowKey, entry.checkGoal, entry.targetPkg)
            }.getOrDefault(false)
            if (!started) {
                onUnstarted(entry, "the session refused the cold dispatch for window ${entry.windowKey}")
            }
        }
    }

    private fun read(context: Context): List<ColdDispatchEntry> {
        val file = file(context)
        if (!file.isFile) return emptyList()
        val text = file.readText()
        if (text.isBlank()) return emptyList()
        val array = JSONArray(text)
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val goal = item.optString("goal").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val key = item.optString("windowKey").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            ColdDispatchEntry(
                goal = goal,
                windowKey = key,
                checkGoal = item.optString("checkGoal").takeIf { it.isNotEmpty() && !item.isNull("checkGoal") },
                targetPkg = item.optString("targetPkg").takeIf { it.isNotEmpty() && !item.isNull("targetPkg") },
                enqueuedAtMs = item.optLong("enqueuedAtMs"),
            )
        }
    }

    /** One atomic write: a crash between the temp file and the rename leaves the old list, never half a JSON. */
    private fun write(context: Context, entries: List<ColdDispatchEntry>): Boolean {
        val file = file(context)
        file.parentFile?.mkdirs()
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("goal", entry.goal)
                put("windowKey", entry.windowKey)
                put("checkGoal", entry.checkGoal ?: JSONObject.NULL)
                put("targetPkg", entry.targetPkg ?: JSONObject.NULL)
                put("enqueuedAtMs", entry.enqueuedAtMs)
            })
        }
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(file)) {
            tmp.delete()
            return false
        }
        return true
    }
}
