package dev.pocketagent.m0c

import android.content.Context
import org.json.JSONObject
import java.io.File

/** App-private files used by the E2E oracle: journal/e2e pulled via `run-as`. */
class M0Paths(context: Context) {
    val journal: File = File(context.filesDir, "journal.jsonl")
    val e2e: File = File(context.filesDir, "e2e.jsonl")
    val activeTask: File = File(context.filesDir, "active_task.json")

    fun truncateJournal() {
        journal.parentFile?.mkdirs()
        journal.writeText("")
    }

    fun truncateE2e() {
        e2e.parentFile?.mkdirs()
        e2e.writeText("")
    }

    fun writeActiveTask(taskId: String, scenario: String, nonce: String) {
        activeTask.writeText(
            JSONObject()
                .put("taskId", taskId)
                .put("scenario", scenario)
                .put("nonce", nonce)
                .toString(),
        )
    }

    fun readActiveTask(): JSONObject? =
        runCatching { JSONObject(activeTask.readText()) }.getOrNull()

    fun clearActiveTask() {
        if (activeTask.exists()) activeTask.delete()
    }
}
