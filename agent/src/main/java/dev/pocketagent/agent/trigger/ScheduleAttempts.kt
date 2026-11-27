/*
 * F6c / SCHED01: the attempt ledger — "this window ran once, and a restart does not run it again".
 *
 * The plan store in `:m0c-core` already keeps a window per due slot, keyed `triggerId:dueAtMs`, and never claims the
 * same slot twice. What it cannot express is the part a *run* needs and a *slot* does not:
 *
 *  - **an attempt number.** A slot can legitimately be attempted more than once (a condition plan whose check came
 *    back inconclusive, or an owner pressing "run now" again after a failure). The window key says *which slot*; the
 *    attempt says *which try of it*. Without that pair, "it did not run" and "it ran and we lost the outcome" are the
 *    same row.
 *  - **the four endings the owner sees** (FULL-PLAN-DRAFT §5, SCHED01): succeeded, failed, **needs a person**, and
 *    **unknown**. `:m0c-core`'s `TriggerWindowState` has `Delivered`/`Failed`/`Unknown` but no "waiting for a human",
 *    because that state belongs to the run, not to the slot.
 *  - **the one rule that makes a restart safe**: an attempt with no recorded ending is `Unknown` after a new process
 *    starts, and a plan with an `Unknown` attempt is **never replayed**. Mika's `WorkflowStore` does exactly this for
 *    its in-flight attempt ("a dead process cannot prove what a screen action did. Never replay its in-flight
 *    attempt") and this is the scheduled-task version of that sentence.
 *
 * Deliberately its own file with its own format and its own version: the plan store's JSON is `:m0c-core`'s and is
 * shipped on phones already, and adding a field there would move the format for every saved plan. This ledger is
 * additive — a phone with no ledger simply has no attempts recorded, and behaves as it did.
 */
package dev.pocketagent.agent.trigger

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.get
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import dev.pocketagent.contracts.json.stringOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * How a due plan's run ended, in the four terms the owner's list speaks.
 *
 * [NeedsPerson] exists because "the model stopped and asked a question" is not a failure and not a success: the plan
 * did what it could, a human has to continue it, and a list that calls that "failed" teaches the owner to ignore
 * failures.
 */
enum class ScheduledOutcome {
    Succeeded,

    Failed,

    /** The run stopped and asked the owner; nothing else will happen until they answer. */
    NeedsPerson,

    /**
     * The run may or may not have happened (a killed process, a lost screen, an unconfirmed write).
     *
     * Never retried automatically: see [AttemptLedger.mayReplay].
     */
    Unknown,
    ;

    /** Whether this ending is final for its attempt. An in-flight attempt has no outcome at all. */
    val final: Boolean get() = true
}

/**
 * One attempt at one due slot.
 *
 * [outcome] is null while the attempt is in flight — which is exactly the state a new process must treat as
 * [ScheduledOutcome.Unknown] rather than as "not started".
 */
data class AttemptRecord(
    /** The window key, `triggerId:dueAtMs`: the same key the plan store uses, so the two can never disagree. */
    val key: String,
    val triggerId: String,
    val dueAtMs: Long,
    /** 1-based per key. A second try of the same slot is attempt 2 and does not overwrite attempt 1. */
    val attempt: Int,
    val outcome: ScheduledOutcome? = null,
    val reason: String? = null,
    val atMs: Long = 0L,
) {
    /** Whether this attempt is over (an in-flight one is not). */
    val settled: Boolean get() = outcome != null

    /** Whether this attempt's effect on the phone is unproven. */
    val unsure: Boolean get() = outcome == null || outcome == ScheduledOutcome.Unknown

    /**
     * One line the owner reads in the list: the slot, the try, the ending.
     *
     * No goal text and no sentence from the screen: this is a ledger line, and the plan's own row carries the words.
     */
    fun describe(): String = buildString {
        append(key)
        append(" #").append(attempt)
        append(' ')
        append(outcome?.name?.lowercase() ?: "running")
        if (!reason.isNullOrBlank()) append(" (").append(reason.take(80)).append(')')
    }

    companion object {
        /** The window key for a slot: one spelling, shared with the plan store's own [dev.pocketagent.trigger.TriggerWindow.key]. */
        fun keyOf(triggerId: String, dueAtMs: Long): String = "$triggerId:$dueAtMs"
    }
}

/** Where attempts live; a test swaps in the in-memory one. */
interface AttemptStore {
    fun load(): List<AttemptRecord>
    fun save(items: List<AttemptRecord>)
}

/** The default, for tests and previews. */
class MemoryAttemptStore(initial: List<AttemptRecord> = emptyList()) : AttemptStore {
    private var items = initial.toList()
    @Synchronized override fun load(): List<AttemptRecord> = items
    @Synchronized override fun save(items: List<AttemptRecord>) { this.items = items.toList() }
}

/** The ledger file: temp file, fsync, atomic replace — the same discipline as every other record here. */
class FileAttemptStore(private val file: File) : AttemptStore {

    @Synchronized override fun load(): List<AttemptRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = Json.parse(file.readText()) as? JsonValue.JsonObject ?: return emptyList()
            val version = (root["version"] as? JsonValue.JsonNumber)?.value?.toInt() ?: return emptyList()
            // A ledger from another format is *empty*, not fatal: the plans it describes are still runnable, they simply
            // start with no attempt history. Refusing to read it would make the whole plans page fail on a downgrade.
            if (version != VERSION) return emptyList()
            (root["attempts"] as? JsonValue.JsonArray)?.items.orEmpty().mapNotNull { element ->
                val o = (element as? JsonValue.JsonObject)?.fields ?: return@mapNotNull null
                val key = (o["key"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                val triggerId = (o["triggerId"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                val dueAt = (o["dueAtMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: return@mapNotNull null
                val attempt = (o["attempt"] as? JsonValue.JsonNumber)?.value?.toInt() ?: return@mapNotNull null
                AttemptRecord(
                    key = key,
                    triggerId = triggerId,
                    dueAtMs = dueAt,
                    attempt = attempt,
                    outcome = (o["outcome"] as? JsonValue.JsonString)?.value
                        ?.let { name -> ScheduledOutcome.entries.firstOrNull { it.name == name } },
                    reason = (o["reason"] as? JsonValue.JsonString)?.value,
                    atMs = (o["atMs"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized override fun save(items: List<AttemptRecord>) {
        file.parentFile?.mkdirs()
        val json = Json.stringify(
            jsonObject(
                "version" to JsonValue.JsonNumber(VERSION.toDouble()),
                "attempts" to jsonArray(
                    items.map { a ->
                        jsonObject(
                            "key" to JsonValue.JsonString(a.key),
                            "triggerId" to JsonValue.JsonString(a.triggerId),
                            "dueAtMs" to JsonValue.JsonNumber(a.dueAtMs.toDouble()),
                            "attempt" to JsonValue.JsonNumber(a.attempt.toDouble()),
                            "outcome" to (a.outcome?.let { JsonValue.JsonString(it.name) } ?: JsonValue.JsonNull),
                            "reason" to (a.reason?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                            "atMs" to JsonValue.JsonNumber(a.atMs.toDouble()),
                        )
                    },
                ),
            ),
        )
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        runCatching {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    private companion object {
        /** The ledger's own version, independent of the plan store's (see the file header). */
        const val VERSION = 1
    }
}

/**
 * The attempt ledger: one claim per (slot, try), four endings, and the replay rule.
 *
 * Everything here is synchronous and small; the caller (TriggerRuntime) owns the Android side.
 */
class AttemptLedger(
    private val store: AttemptStore = MemoryAttemptStore(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** How many settled attempts one plan keeps; older ones are dropped, the newest are the ones the list shows. */
    private val keepPerPlan: Int = 50,
) {
    private var items: List<AttemptRecord> = store.load()

    /** Every attempt, newest first — the list's data. */
    @Synchronized
    fun all(): List<AttemptRecord> = items.sortedByDescending { it.atMs }

    /** One plan's attempts, newest first. */
    @Synchronized
    fun forPlan(triggerId: String, limit: Int = 10): List<AttemptRecord> =
        all().filter { it.triggerId == triggerId }.take(limit)

    /**
     * Claims a try at [key], or null when the slot must not run.
     *
     * Null in exactly two cases, and both are the rule rather than an accident:
     *  - the slot's latest attempt ended in [ScheduledOutcome.Succeeded]/[ScheduledOutcome.Failed]/
     *    [ScheduledOutcome.NeedsPerson] — it is over, and running it again would be a second dispatch of one slot;
     *  - the slot's latest attempt is still in flight (a second alarm for the same slot, or two callers racing).
     *
     * A slot whose only attempt is [ScheduledOutcome.Unknown] **is** claimable, and that is deliberate: the *plan* is
     * not blocked — a later slot may run — but [mayReplay] is how a caller asks about the plan's own unknown work.
     */
    @Synchronized
    fun claim(triggerId: String, dueAtMs: Long): AttemptRecord? {
        val key = AttemptRecord.keyOf(triggerId, dueAtMs)
        val mine = items.filter { it.key == key }
        val last = mine.maxByOrNull { it.attempt } ?: return record(triggerId, dueAtMs, key, attempt = 1)
        if (!last.settled) return null
        if (last.outcome != ScheduledOutcome.Unknown) return null
        return record(triggerId, dueAtMs, key, attempt = last.attempt + 1)
    }

    private fun record(triggerId: String, dueAtMs: Long, key: String, attempt: Int): AttemptRecord {
        val item = AttemptRecord(key, triggerId, dueAtMs, attempt, atMs = clock())
        write(items + item)
        return item
    }

    /**
     * Records the ending of the newest attempt at [key]. False when there is nothing in flight.
     *
     * A settled attempt is never re-settled: a late callback from a run the owner already stopped must not turn a
     * `Failed` into a `Succeeded`.
     */
    @Synchronized
    fun finish(key: String, outcome: ScheduledOutcome, reason: String? = null): Boolean {
        val index = items.indexOfLast { it.key == key && !it.settled }
        if (index < 0) return false
        val next = items.toMutableList()
        next[index] = next[index].copy(outcome = outcome, reason = reason?.take(160), atMs = clock())
        write(next)
        return true
    }

    /**
     * What a new process does: every attempt with no ending becomes [ScheduledOutcome.Unknown].
     *
     * Not "resume it" and not "forget it". The process that started a screen action is the only one that could have
     * seen whether it landed, and it is gone; the honest record is that the phone may have done something.
     *
     * Returns the attempts that were open, so the caller can tell the owner which plans need a look.
     */
    @Synchronized
    fun recover(nowMs: Long = clock()): List<AttemptRecord> {
        val open = items.filter { !it.settled }
        if (open.isEmpty()) return emptyList()
        write(items.map {
            if (it.settled) it else it.copy(
                outcome = ScheduledOutcome.Unknown,
                reason = "the process ended before the result was confirmed",
                atMs = nowMs,
            )
        })
        return open
    }

    /**
     * Whether this plan may be replayed at all.
     *
     * False while any of its attempts is [ScheduledOutcome.Unknown]: the phone may be halfway through a write, and a
     * replay of the same plan would repeat it. This is the rule the FULL-PLAN's SAFE01 states for single actions,
     * applied to a whole saved plan.
     */
    @Synchronized
    fun mayReplay(triggerId: String): Boolean = items.none { it.triggerId == triggerId && it.unsure }

    /**
     * The owner looked at an unknown attempt and said what it was.
     *
     * The only way an unknown attempt stops blocking replay: a person who knows the screen state can say "it did
     * happen" or "it did not", and neither is something this app may guess.
     */
    @Synchronized
    fun resolve(key: String, outcome: ScheduledOutcome, reason: String? = null): Boolean {
        val index = items.indexOfLast { it.key == key && it.outcome == ScheduledOutcome.Unknown }
        if (index < 0) return false
        val next = items.toMutableList()
        next[index] = next[index].copy(outcome = outcome, reason = reason?.take(160), atMs = clock())
        write(next)
        return true
    }

    /** The newest attempt for [key], or null. */
    @Synchronized
    fun latest(key: String): AttemptRecord? = items.filter { it.key == key }.maxByOrNull { it.attempt }

    private fun write(next: List<AttemptRecord>) {
        val pruned = prune(next)
        store.save(pruned)
        items = pruned
    }

    /**
     * Keeps the newest [keepPerPlan] settled attempts per plan, plus every unsettled one.
     *
     * An in-flight attempt is never dropped by pruning, only settled: it is the record that says "this may have
     * happened", and losing it would let a restart read the plan as untouched. A retried slot therefore keeps both
     * rows — attempt 1 settled and attempt 2 in flight — which is the history the list is showing.
     */
    private fun prune(list: List<AttemptRecord>): List<AttemptRecord> {
        val byPlan = list.groupBy { it.triggerId }
        return byPlan.values.flatMap { plan ->
            plan.filter { !it.settled } + plan.filter { it.settled }.sortedByDescending { it.atMs }.take(keepPerPlan)
        }.sortedBy { it.atMs }
    }
}
