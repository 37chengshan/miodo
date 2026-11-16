package dev.pocketagent.m0c

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** Append-only JSONL E2E evidence file, reset at each scenario start. */
class E2eRecorder(private val file: File) {
    private val lock = Any()

    fun reset() {
        synchronized(lock) {
            file.parentFile?.mkdirs()
            file.writeText("")
        }
    }

    fun record(event: String, fields: Map<String, Any?> = emptyMap()) {
        val line = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("event", event)
            for ((key, value) in fields) {
                if (value != null) put(key, value)
            }
        }.toString()
        synchronized(lock) {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }
}
