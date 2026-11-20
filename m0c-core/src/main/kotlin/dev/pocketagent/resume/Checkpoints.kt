package dev.pocketagent.resume

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — recovering what a dead run was doing.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/RunRecovery.kt
 *             app/src/main/java/com/wangzan101/mika/task/TaskRecovery.kt (the write-ahead ledger idea)
 *             core/src/main/kotlin/com/wangzan101/mika/core/run/RunStore.kt (StoredRun / interruptUnfinished)
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * What is *not* ported, and why: Mika's `RunRecovery` never resumes a run from the middle ("屏幕状态回不去" — the
 * screen cannot be rebuilt), and its whole delivery/outbox machinery exists because a run's answer may have to
 * reach a channel after the process died. This app has one screen, one conversation and no channel layer, so what
 * is left of the idea is small and worth keeping:
 *
 *   - a run writes down what it was doing after every verified action, durably, so a later run can be told what
 *     already happened instead of starting from nothing;
 *   - a run that died is *interrupted*, never "finished", and that fact is on disk;
 *   - resuming starts a **new** run that is told the old one's verified steps, which is the honest form of
 *     "continue": the screen is re-read, the model decides again, and nothing is replayed blindly.
 *
 * This is the minimal usable form the task asks for (backlog W2a "失败后从检查点继续"), and it is deliberately not
 * a replay engine: no action is ever re-dispatched from a checkpoint.
 */

/** What one run had done when it last wrote a checkpoint. */
data class RunCheckpoint(
    /** The run's own id (`m1-…`), which the live session uses too. */
    val runId: String,
    /** The goal, in the owner's words — what a later "continue" resumes. */
    val goal: String,
    /** The app the run was working in, and its package. */
    val app: String,
    val pkg: String,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    /** The verified actions, in order: the lines the task card showed as done. */
    val done: List<String> = emptyList(),
    /** The step under way when the checkpoint was written, if any. */
    val current: String? = null,
    /** How the run ended, when it did: null means "it was still running when this was written". */
    val endedAtMs: Long? = null,
    /** Why it ended, in the same terms the task card uses (a handback reason, "stopped", "done"). */
    val endReason: String? = null,
    /** The answer, when the run finished with one. Kept so a result is not lost with the process. */
    val answer: String? = null,
) {
    val finished: Boolean get() = endedAtMs != null

    /** Whether this run was interrupted rather than finished: a checkpoint with no ending is a process that died. */
    val interrupted: Boolean get() = endedAtMs == null || endReason == CheckpointLedger.INTERRUPTED
}

/** How a checkpoint is stored; a test passes an in-memory one. */
interface CheckpointStore {
    fun load(): List<RunCheckpoint>
    fun save(checkpoints: List<RunCheckpoint>)
}

/** In-memory: the default for tests and previews. */
class MemoryCheckpointStore(initial: List<RunCheckpoint> = emptyList()) : CheckpointStore {
    private var items = initial.toList()

    @Synchronized override fun load(): List<RunCheckpoint> = items

    @Synchronized override fun save(checkpoints: List<RunCheckpoint>) {
        items = checkpoints.toList()
    }
}

/**
 * Checkpoints in one file, replaced atomically (temp + fsync + rename). A file that cannot be read is set aside as
 * `.corrupt` rather than overwritten: a checkpoint that cannot be parsed is still the only record of what happened.
 */
class FileCheckpointStore(private val file: File) : CheckpointStore {

    @Synchronized override fun load(): List<RunCheckpoint> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = Json.parse(file.readText()) as? JsonValue.JsonArray ?: error("checkpoints are not an array")
            root.items.mapNotNull { element ->
                val o = (element as? JsonValue.JsonObject)?.fields ?: return@mapNotNull null
                RunCheckpoint(
                    runId = (o["runId"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null,
                    goal = (o["goal"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null,
                    app = (o["app"] as? JsonValue.JsonString)?.value ?: "",
                    pkg = (o["pkg"] as? JsonValue.JsonString)?.value ?: "",
                    startedAtMs = (o["startedAtMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                    updatedAtMs = (o["updatedAtMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                    done = (o["done"] as? JsonValue.JsonArray)?.items.orEmpty()
                        .mapNotNull { (it as? JsonValue.JsonString)?.value },
                    current = (o["current"] as? JsonValue.JsonString)?.value,
                    endedAtMs = (o["endedAtMs"] as? JsonValue.JsonNumber)?.value?.toLong(),
                    endReason = (o["endReason"] as? JsonValue.JsonString)?.value,
                    answer = (o["answer"] as? JsonValue.JsonString)?.value,
                )
            }.distinctBy { it.runId }
        }.getOrElse {
            runCatching { file.copyTo(File(file.parentFile, file.name + ".corrupt"), overwrite = true) }
            emptyList()
        }
    }

    @Synchronized override fun save(checkpoints: List<RunCheckpoint>) {
        file.parentFile?.mkdirs()
        val text = Json.stringify(
            jsonArray(
                checkpoints.map { c ->
                    jsonObject(
                        "runId" to JsonValue.JsonString(c.runId),
                        "goal" to JsonValue.JsonString(c.goal),
                        "app" to JsonValue.JsonString(c.app),
                        "pkg" to JsonValue.JsonString(c.pkg),
                        "startedAtMs" to JsonValue.JsonNumber(c.startedAtMs.toDouble()),
                        "updatedAtMs" to JsonValue.JsonNumber(c.updatedAtMs.toDouble()),
                        "done" to jsonArray(c.done.map { JsonValue.JsonString(it) }),
                        "current" to (c.current?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                        "endedAtMs" to (c.endedAtMs?.let { JsonValue.JsonNumber(it.toDouble()) } ?: JsonValue.JsonNull),
                        "endReason" to (c.endReason?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                        "answer" to (c.answer?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                    )
                },
            ),
        )
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        runCatching {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

}

/**
 * The checkpoints of this app's runs.
 *
 * The rules are the ones that make "continue after a failure" honest:
 *
 *  - a checkpoint is written after every **verified** action and when the run ends — not before an action, because
 *    a written-ahead step that never happened would be replayed as if it had;
 *  - a run whose checkpoint has no ending is **interrupted**: the process died. [markInterrupted] is what a fresh
 *    process does on start, so a run is never left looking alive;
 *  - [resumable] only offers runs that were interrupted or that failed with something other than the owner's own
 *    "stop": continuing a task the owner stopped on purpose is not what "continue" means;
 *  - the list is bounded, newest first, and a resumed run starts a new checkpoint rather than rewriting the old one.
 */
class CheckpointLedger(
    private val store: CheckpointStore,
    private val keep: Int = MAX_KEPT,
    private val now: () -> Long,
) {
    /** Writes (or replaces) [checkpoint]. Called after every verified action. */
    @Synchronized
    fun write(checkpoint: RunCheckpoint) {
        val all = store.load().filterNot { it.runId == checkpoint.runId }
        // Newest first; the oldest fall off the end. A checkpoint is a recovery aid, not a log.
        store.save((listOf(checkpoint) + all).sortedByDescending { it.updatedAtMs }.take(keep))
    }

    @Synchronized
    fun get(runId: String): RunCheckpoint? = store.load().firstOrNull { it.runId == runId }

    /**
     * Records that a run ended. [reason] is the card's own term ("done", "stopped", a handback's name): only a
     * reason that means "the process died" leaves it resumable.
     */
    @Synchronized
    fun finish(runId: String, reason: String, answer: String? = null) {
        val current = get(runId) ?: return
        write(current.copy(endedAtMs = now(), endReason = reason, answer = answer, updatedAtMs = now()))
    }

    /**
     * Marks every checkpoint with no ending as interrupted — a new process does this once at start, before anything
     * else can resume. Returns how many were marked.
     */
    @Synchronized
    fun markInterrupted(): Int {
        val all = store.load()
        val open = all.filter { it.endedAtMs == null }
        if (open.isEmpty()) return 0
        val at = now()
        store.save(
            all.map {
                if (it.endedAtMs == null) {
                    it.copy(endedAtMs = at, endReason = INTERRUPTED, updatedAtMs = at)
                } else {
                    it
                }
            },
        )
        return open.size
    }

    /**
     * The runs "continue" could mean, newest first.
     *
     * An interrupted run qualifies; a run that failed because of the phone or the model does too (that is the
     * "resume after a failure" case), but a run the owner stopped, cancelled or finished does not.
     */
    @Synchronized
    fun resumable(): List<RunCheckpoint> = store.load()
        .filter { it.interrupted || it.endReason in RESUMABLE_REASONS }
        .sortedByDescending { it.updatedAtMs }

    /** The same runs, as the continuation resolver's candidates. */
    fun resumableRuns(timeBound: (RunCheckpoint) -> Boolean = { false }): List<InterruptedRun> =
        resumable().map { c ->
            InterruptedRun(
                id = c.runId,
                goal = c.goal,
                startedAtMs = c.startedAtMs,
                stoppedAtMs = c.endedAtMs ?: c.updatedAtMs,
                doneCount = c.done.size,
                timeBound = timeBound(c),
            )
        }

    companion object {
        /** A checkpoint with this end reason means "the process died while this run was going". */
        const val INTERRUPTED = "interrupted"

        /** End reasons that mean "this task could be picked up again", as opposed to the owner ending it. */
        val RESUMABLE_REASONS = setOf(
            INTERRUPTED,
            "failed",
            "time",
            "turns",
            "stranded",
            "no_view",
            "uncertain",
            "engine",
            "model_key",
            "model_credit",
            "model_rate",
            "model_server",
            "model_unreachable",
            "model_reply",
        )

        /** How many checkpoints the file keeps. A phone's recovery aid does not need a history. */
        const val MAX_KEPT = 20
    }
}
