/*
 * The observe trace's file: append, rotate at 5 MB, never throw into an observation.
 *
 * Deliberately the same policy as `dev.pocketagent.agent.ModelTrace` (one live file, one previous): an observation is
 * on the critical path of every turn and a diagnostic must not be able to fail a run, so every write is guarded and a
 * full disk or a closed file is a dropped line, not an exception.
 */
package dev.pocketagent.m0c

import java.io.File

/**
 * The app-private sink for [ObserveTraceRecord].
 *
 * [file] is `files/observe-trace.jsonl` on a device and a temporary file in a test; null means "no trace" and every
 * call is a no-op, which is how a build with tracing off costs nothing.
 */
class ObserveTrace(
    private val file: File?,
) {
    /** How many lines this instance wrote, for the log line and for tests. */
    @Volatile
    var written: Int = 0
        private set

    /** Whether the trace is on at all: a null file is a build that does not record. */
    val enabled: Boolean get() = file != null

    /**
     * Writes one record.
     *
     * Rotation happens before the append, not after: a file already at the ceiling would take one more line per
     * observation forever, and the ceiling exists to bound the directory.
     */
    fun write(record: ObserveTraceRecord) {
        val target = file ?: return
        if (!runCatching { target.parentFile?.mkdirs() }.isSuccess) return
        val line = record.toJsonLine() + "\n"
        synchronized(lock) {
            runCatching {
                val bytes = line.toByteArray(Charsets.UTF_8)
                if (target.length() > 0L && target.length() + bytes.size > ObserveTraceRecord.MAX_BYTES) {
                    val previous = File(target.parentFile, "${target.name}.1")
                    if (previous.exists()) previous.delete()
                    if (!target.renameTo(previous)) target.writeText("")
                }
                target.appendBytes(bytes)
                written++
            }
        }
    }

    private companion object {
        /** One lock for every instance: two runs share the file, and interleaved half-lines are unreadable. */
        val lock = Any()
    }
}
