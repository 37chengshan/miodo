package dev.pocketagent.m0c

import android.content.Context
import org.json.JSONObject
import java.io.File

/** App-private files used by the E2E oracle: journal/e2e pulled via `run-as`. */
class M0Paths(context: Context) {
    val journal: File = File(context.filesDir, "journal.jsonl")

    /**
     * Where one run's record is stored (W3a), one file per session.
     *
     * A directory rather than a file per run name: `RunRecord.sessions` lists what is there, so a record that was
     * never written (a build that does not write them, or a run the process died before finishing) simply does not
     * appear — which is the honest state, and what the diagnostics report shows.
     */
    val runRecords: File = File(context.filesDir, "runs")

    /**
     * Saved routes (W4b), one directory per app under here.
     *
     * Beside `runs` rather than inside it: a run record is a log of what happened, and a route is a program the owner
     * keeps, so deleting the logs must not delete the routes.
     */
    val routines: File = File(context.filesDir, "routines")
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
