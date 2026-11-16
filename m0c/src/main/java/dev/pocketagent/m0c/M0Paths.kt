package dev.pocketagent.m0c

import android.content.Context
import java.io.File

/** App-private files used by the E2E oracle: journal is pulled via `run-as`. */
class M0Paths(context: Context) {
    val journal: File = File(context.filesDir, "journal.jsonl")
    val e2e: File = File(context.filesDir, "e2e.jsonl")
    val activeTask: File = File(context.filesDir, "active_task.txt")

    fun truncateJournal() {
        journal.parentFile?.mkdirs()
        journal.writeText("")
    }

    fun truncateE2e() {
        e2e.parentFile?.mkdirs()
        e2e.writeText("")
    }

    fun clearActiveTask() {
        if (activeTask.exists()) activeTask.delete()
    }
}
