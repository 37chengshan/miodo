/*
 * Derived from two upstreams, both permissive: see NOTICE.
 *
 *  - wangzan101/Mika, core/src/main/kotlin/com/wangzan101/mika/core/usage/{UsageLedger,UsageQuery}.kt and
 *    app/src/main/java/com/wangzan101/mika/ui/UsageScreen.kt (Apache-2.0, commit
 *    6408516c6639e474fbd9953be4c4bf7f0e21b763). Taken: the UTC-hour cell model, the atomic write-then-rename
 *    flush, the keep-N-days prune read on both load and save, and "a provider that reported no usage is counted
 *    separately rather than as zero".
 *  - HKUDS/PhoneGo, phoneagent/usage.py (MIT, commit c46fc0b). Taken: the by-run and by-model summaries a task card
 *    and a usage page show (total / today / by model / by provider), and the idea that every entry is attributed to
 *    the request that caused it.
 *
 * Rewritten for this app: one flat JSON array of entries instead of Mika's bucketed rows (this app's totals per day
 * and per model are small enough that a list of calls is the honest store, and it lets one attempt be found by its
 * own id), an allow-list of fields on load, and the run summary the plan asks a task card to show.
 */
package dev.pocketagent.agent.usage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Who and what one call belonged to.
 *
 * [attemptId] is what makes "the same attempt is not counted twice" checkable rather than asserted: a retry is a new
 * attempt with a new id, and a call that both succeeded and ended is two records with one id — which [UsageBook]
 * refuses to store.
 */
data class UsageWho(
    /** The run this call was made for, or null for a call that belongs to no run (a probe, a model-list fetch). */
    val runId: String? = null,
    /**
     * The **user message** this call belongs to, issued once before the first planner request and carried through
     * the task that follows it. Distinct requests today count these, not attempts or runs: one message is one
     * request even when it failed over twice, and a chat answer without a task still counts.
     */
    val requestId: String? = null,
    /** The account, as a store id (not a provider display name): two accounts of one vendor are two accounts. */
    val accountId: String = "",
    /** The provider id whose wire format was used, when the account is gone. */
    val providerId: String = "",
    val model: String = "",
    /** Which role the call was for; the settings page's per-model ranking uses it. */
    val role: String = "",
    /** One logical attempt's identity: two records with the same id are the same attempt, not two. */
    val attemptId: String = "",
    /** True when the provider reported no token block at all; such a call is counted, and its tokens are not zero. */
    val usageMissing: Boolean = false,
)

/**
 * One call's cost. All fields are cumulative over a retry's HTTP requests, never per request.
 *
 * [reasoningTokens] and [cachedInputTokens] are subsets of [outputTokens] / [inputTokens] respectively — providers
 * report them that way — so adding them to a total would count those tokens twice. The book keeps them for the page
 * ("how much of this was thinking") and never folds them into a sum.
 */
data class UsageCost(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val calls: Int = 0,
    /** Which of [calls] the provider reported no usage for. */
    val callsWithoutUsage: Int = 0,
) {
    /** What a person means by "tokens": the billable input plus output. */
    val tokens: Int get() = inputTokens + outputTokens

    /** The thinking share of the output; already inside [outputTokens]. */
    val visibleOutputTokens: Int get() = (outputTokens - reasoningTokens).coerceAtLeast(0)

    operator fun plus(other: UsageCost) = UsageCost(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        cachedInputTokens = cachedInputTokens + other.cachedInputTokens,
        reasoningTokens = reasoningTokens + other.reasoningTokens,
        calls = calls + other.calls,
        callsWithoutUsage = callsWithoutUsage + other.callsWithoutUsage,
    )

    companion object {
        val ZERO = UsageCost()

        /** The cost of one attempt; [usage] null means the provider sent no token block, which is not zero tokens. */
        fun of(usage: dev.pocketagent.llm.Usage?, calls: Int = 1): UsageCost = UsageCost(
            inputTokens = usage?.inputTokens ?: 0,
            outputTokens = usage?.outputTokens ?: 0,
            cachedInputTokens = usage?.cachedInputTokens ?: 0,
            reasoningTokens = usage?.reasoningTokens ?: 0,
            calls = calls.coerceAtLeast(0),
            callsWithoutUsage = if (usage == null) 1 else 0,
        )
    }
}

/** One stored call. [atMs] is when it finished, epoch millis in UTC; the local day is derived on read (see [UsageBook]). */
data class UsageEntry(val atMs: Long, val who: UsageWho, val cost: UsageCost)

/** A total, plus the window it covers. */
data class UsageTotals(val cost: UsageCost, val calls: Int = 0, val entries: Int = 0) {
    val tokens: Int get() = cost.tokens
}

/** One row of a ranking, sorted by spend. */
data class UsageRank(val key: String, val cost: UsageCost) {
    val tokens: Int get() = cost.tokens
}

/** What one run cost: the two numbers a task card puts beside the run's own wall time. */
data class RunUsage(
    val runId: String,
    val cost: UsageCost,
    /** Wall time from the first to the last recorded call; the card's own timer is the run's, not this. */
    val spanMs: Long,
    val models: List<UsageRank> = emptyList(),
) {
    val tokens: Int get() = cost.tokens
}

/** The whole usage picture a page asks for: today, a window, and the rankings. */
data class UsageSummary(
    val today: UsageTotals,
    /** The requested window's totals, inclusive of today. */
    val window: UsageTotals,
    val byModel: List<UsageRank>,
    val byProvider: List<UsageRank>,
    val byDay: List<Pair<LocalDate, UsageTotals>>,
    /** Every call that reported no token block, so a page can say the total is a floor rather than a bill. */
    val callsWithoutUsage: Int,
)

/**
 * M9: the token book. Every call both engines make is written down here and added up per run, per day and per model.
 *
 * **Why a book and not a counter.** `ChatClient` has produced a `Usage` on every turn since M0-D (`ChatClient.kt:57`,
 * `decodeUsage` :736) and nothing summed it, so "what did that task cost" was unanswerable from the app. This is the
 * one place that answers it, for both engines, without either engine learning about the other.
 *
 * **Storage.** One JSON array in an app-private file, written whole by a background thread a couple of seconds after
 * the last change (temp file + rename, so a crash cannot leave half a file). The array is capped by
 * [keepDays], read and enforced on both load and save.
 *
 * **Counted once per attempt.** [record] refuses a second entry with the same [UsageWho.attemptId], because a
 * transport reports a call's cost when it finishes and a loop reports it when it ends — recording both is the doubled
 * total the review names as the failure signal.
 *
 * **Thread safe.** Every entry point synchronises on one lock; the flush runs on its own daemon thread and takes the
 * same lock, so a read never sees a half-pruned list.
 */
class UsageBook(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** Days of history kept; older entries are dropped on every load and save. */
    private val keepDays: Int = KEEP_DAYS,
    private val flushDelayMs: Long = 2_000L,
) {
    private val lock = Any()
    private val writeLock = Any()
    private val entries = ArrayList<UsageEntry>()

    /** Every attempt id this book has seen; loaded from the file so a restart does not re-accept one. */
    private val knownAttempts = HashSet<String>()

    @Volatile
    private var dirty = false
    @Volatile
    private var flushQueued = false

    private val version = AtomicLong(0)

    private val writer: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "usage-book").apply { isDaemon = true } }
    }

    init {
        load()
    }

    /**
     * Writes one call down.
     *
     * @return false when this attempt id was already recorded — the caller may ignore it, and a test asserts it, so
     * "the same attempt counted twice" cannot happen silently.
     */
    fun record(who: UsageWho, cost: UsageCost): Boolean {
        if (cost.calls <= 0 && cost.tokens == 0 && cost.callsWithoutUsage == 0) {
            // A call that was never made (a local build failure before any request) is not a call.
            return false
        }
        val at = now()
        val queue: Boolean
        synchronized(lock) {
            if (who.attemptId.isNotEmpty()) {
                if (!knownAttempts.add(who.attemptId)) return false
            }
            val stored = UsageEntry(at, who.copy(usageMissing = who.usageMissing || cost.callsWithoutUsage > 0), cost)
            entries += stored
            dirty = true
            queue = !flushQueued
            flushQueued = true
        }
        version.incrementAndGet()
        if (queue) writer.schedule({ runCatching { flush() } }, flushDelayMs, TimeUnit.MILLISECONDS)
        return true
    }

    /** Convenience for the two engines: the transport's own [dev.pocketagent.llm.Usage], or null when it sent none. */
    fun record(who: UsageWho, usage: dev.pocketagent.llm.Usage?, calls: Int = 1): Boolean =
        record(who, UsageCost.of(usage, calls))

    /** What one run cost, or null when the run made no recorded call. */
    fun runUsage(runId: String): RunUsage? = synchronized(lock) {
        val mine = entries.filter { it.who.runId == runId }
        if (mine.isEmpty()) return null
        RunUsage(
            runId = runId,
            cost = mine.fold(UsageCost.ZERO) { total, entry -> total + entry.cost },
            spanMs = (mine.maxOf { it.atMs } - mine.minOf { it.atMs }).coerceAtLeast(0),
            models = rank(mine) { it.who.model },
        )
    }

    /** Today's totals in the local calendar, and the same information per day for [days] days including today. */
    fun summary(days: Int = 7): UsageSummary = synchronized(lock) {
        val z = zone()
        val today = Instant.ofEpochMilli(now()).atZone(z).toLocalDate()
        val firstDay = today.minusDays((days.coerceAtLeast(1) - 1).toLong())
        val windowStart = firstDay.atStartOfDay(z).toInstant().toEpochMilli()

        val todayStart = today.atStartOfDay(z).toInstant().toEpochMilli()
        val tomorrow = today.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()

        val inWindow = entries.filter { it.atMs >= windowStart }
        fun totals(list: List<UsageEntry>) = UsageTotals(
            cost = list.fold(UsageCost.ZERO) { total, entry -> total + entry.cost },
            calls = list.sumOf { it.cost.calls },
            entries = list.size,
        )

        val byDay = (0 until days.coerceAtLeast(1)).map { offset ->
            val day = firstDay.plusDays(offset.toLong())
            val start = day.atStartOfDay(z).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()
            day to totals(entries.filter { it.atMs in start until end })
        }.reversed() // newest first, which is what a page lists

        UsageSummary(
            today = totals(entries.filter { it.atMs in todayStart until tomorrow }),
            window = totals(inWindow),
            byModel = rank(inWindow) { it.who.model },
            byProvider = rank(inWindow) { it.who.providerId.ifEmpty { it.who.accountId } },
            byDay = byDay,
            callsWithoutUsage = inWindow.sumOf { it.cost.callsWithoutUsage },
        )
    }

    /**
     * How many distinct user messages were sent in the last [days] local days, including today.
     *
     * The settings page's "today N requests" reads this: a plan that failed over twice is one message, and a task
     * that follows its plan shares the planner's request id, so the run's rows do not add a second one. Entries with
     * no request id (a probe, a model-list fetch, a caller that passed none) are not requests and are not counted.
     */
    fun distinctRequests(days: Int = 1): Int = synchronized(lock) {
        if (entries.isEmpty()) return 0
        val z = zone()
        val today = Instant.ofEpochMilli(now()).atZone(z).toLocalDate()
        val firstDay = today.minusDays((days.coerceAtLeast(1) - 1).toLong())
        val start = firstDay.atStartOfDay(z).toInstant().toEpochMilli()
        entries.asSequence()
            .filter { it.atMs >= start }
            .mapNotNull { it.who.requestId?.takeIf { id -> id.isNotBlank() } }
            .distinct()
            .count()
    }

    /** Every entry loaded, oldest first; a page that wants detail asks for this rather than a summary. */
    fun all(): List<UsageEntry> = synchronized(lock) { entries.toList() }

    /** True when [who]'s attempt is already recorded. */
    fun has(who: UsageWho): Boolean = synchronized(lock) { who.attemptId.isEmpty() || knownAttempts.contains(who.attemptId) }

    /** Writes everything now; the scheduled writer calls this itself. A failure keeps the changes for the next try. */
    fun flush() {
        synchronized(writeLock) {
            val text = synchronized(lock) {
                flushQueued = false
                if (!dirty) return
                dirty = false
                prune()
                serialize()
            }
            try {
                writeAtomically(text)
            } catch (e: Exception) {
                synchronized(lock) { dirty = true }
                throw e
            }
        }
    }

    /** Drops entries older than [keepDays]. */
    private fun prune() {
        val cutoff = now() - keepDays.toLong() * DAY_MS
        entries.removeAll { it.atMs < cutoff }
    }

    private fun serialize(): String = JSONArray().apply {
        entries.forEach { entry ->
            put(
                JSONObject().apply {
                    put("at", entry.atMs)
                    put("run", entry.who.runId.orEmpty())
                    put("request", entry.who.requestId.orEmpty())
                    put("account", entry.who.accountId)
                    put("provider", entry.who.providerId)
                    put("model", entry.who.model)
                    put("role", entry.who.role)
                    put("attempt", entry.who.attemptId)
                    put("missing", entry.who.usageMissing)
                    put("in", entry.cost.inputTokens)
                    put("out", entry.cost.outputTokens)
                    put("cached", entry.cost.cachedInputTokens)
                    put("reasoning", entry.cost.reasoningTokens)
                    put("calls", entry.cost.calls)
                    put("noUsage", entry.cost.callsWithoutUsage)
                },
            )
        }
    }.toString()

    private fun load() {
        if (!file.isFile) return
        runCatching {
            val array = JSONArray(file.readText())
            val cutoff = now() - keepDays.toLong() * DAY_MS
            val loaded = ArrayList<UsageEntry>(array.length())
            for (index in 0 until array.length()) {
                val o = array.optJSONObject(index) ?: continue
                val at = o.optLong("at", 0L)
                if (at < cutoff) continue
                loaded += UsageEntry(
                    atMs = at,
                    who = UsageWho(
                        runId = o.optString("run").takeIf { it.isNotEmpty() },
                        requestId = o.optString("request").takeIf { it.isNotEmpty() },
                        accountId = o.optString("account"),
                        providerId = o.optString("provider"),
                        model = o.optString("model"),
                        role = o.optString("role"),
                        attemptId = o.optString("attempt"),
                        usageMissing = o.optBoolean("missing", false),
                    ),
                    cost = UsageCost(
                        inputTokens = o.optInt("in"),
                        outputTokens = o.optInt("out"),
                        cachedInputTokens = o.optInt("cached"),
                        reasoningTokens = o.optInt("reasoning"),
                        calls = o.optInt("calls"),
                        callsWithoutUsage = o.optInt("noUsage"),
                    ),
                )
            }
            synchronized(lock) {
                entries.clear()
                entries.addAll(loaded)
                knownAttempts.clear()
                loaded.map { it.who.attemptId }.filter { it.isNotEmpty() }.forEach { knownAttempts += it }
            }
        }.onFailure {
            // A corrupt file is not a reason the app cannot start using the book; it starts from empty, and the bytes
            // are kept under a name that will not be read again, because they are the evidence of the bug.
            runCatching { file.renameTo(File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")) }
            synchronized(lock) {
                entries.clear()
                knownAttempts.clear()
            }
        }
    }

    private fun writeAtomically(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "cannot write ${file.name}" }
        }
    }

    /** Ranks one field's totals, highest spend first; the page shows the top few and hides the rest behind "expand". */
    private fun rank(list: List<UsageEntry>, key: (UsageEntry) -> String): List<UsageRank> =
        list.groupBy { key(it).ifEmpty { "unknown" } }
            .map { (name, group) -> UsageRank(name, group.fold(UsageCost.ZERO) { total, e -> total + e.cost }) }
            .sortedWith(compareByDescending<UsageRank> { it.tokens }.thenByDescending { it.cost.calls }.thenBy { it.key })

    companion object {
        /**
         * The process's one book over the app's own file.
         *
         * **One instance per file, process-wide.** Two books over one file each hold their own list and each flush
         * writes the whole file, so the page's next save silently erases every entry the engines recorded since it was
         * created — a loss with no symptom but a total that keeps shrinking. The session and the settings page
         * therefore ask this, never `UsageBook(File(...))` themselves.
         */
        fun forApp(context: android.content.Context): UsageBook = shared(
            File(context.applicationContext.filesDir, "usage/usage.json"),
        )

        private val shared = HashMap<File, UsageBook>()

        /** [forApp] for an explicit file; a test that wants its own directory gets its own instance. */
        fun shared(file: File): UsageBook {
            val one = java.io.File(file.absolutePath).normalize()
            return synchronized(shared) { shared.getOrPut(one) { UsageBook(one) } }
        }

        /** What the settings page asks for: a month of history, so a seven-day and a monthly question both answer. */
        const val KEEP_DAYS = 30

        private const val DAY_MS = 86_400_000L
    }
}

/**
 * The run a model call belongs to, for a caller that has no session (the planner a chat send is routed through).
 *
 * A thread-local because a task runs on its own coroutine/thread and two tasks can overlap while one waits in a queue:
 * a process-wide field would attribute one run's calls to another's card. [EngineSession] sets it when a run starts and
 * clears it when the run ends, so a planning call made inside a task is charged to that task; a chat send outside any
 * task has none, and its calls land in the book with no run id (still counted, still in today's total).
 */
/**
 * M9: the identity one model call is recorded under, **unique per call across planner instances and restarts**.
 *
 * The attempt id's send half used to be an `AtomicInteger` on the planner, and `PrefsPlanner` builds a fresh
 * [dev.pocketagent.agent.LlmPlanner] for every plan — so every chat send after the first restarted at `1/1`, the book
 * refused it as a duplicate of the one already in the file, and a day of chat was recorded as one call. Because the
 * book also reloads its seen ids from the file, even the first send after a restart collided with yesterday's.
 *
 * Three facts are mixed into one id, and each has to be there:
 *
 *  - a **process-unique monotonic counter** (per JVM), so two sends in one process can never share an id however the
 *    planner instances are built;
 *  - the process's **start time**, so the counter starting at 1 in a *new* process cannot collide with the previous
 *    process's ids still sitting in the file;
 *  - a **random tag per boot**, so two processes that started in the same millisecond (an app and its test JVM, two
 *    tablets restoring one backup) are still distinguishable.
 *
 * The retry half is left to the caller: it only has to be unique *within one send*, because a transport retry stays one
 * entry while "asked again" is two.
 */
class UsageAttempts(
    /**
     * This process's boot tag: a random per-process prefix, so two processes never mint the same id.
     *
     * Random rather than derived from the start time alone: two processes really can start in one millisecond (an app
     * and the test JVM that drives it), and a collision there is the same silent drop as the original bug.
     */
    private val boot: String = java.util.UUID.randomUUID().toString().take(8),
) {
    /** Strictly increasing within this process; [boot] is what makes it meaningful across restarts. */
    private val next = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * A fresh attempt id for one logical send under [runId].
     *
     * [role] keeps a planner's call distinguishable from a screen step's in the file; [withinSend] is the caller's own
     * counter (the attempt number of one send), so the whole id is `run/role/boot-n/try`.
     */
    fun next(runId: String?, role: String, withinSend: Int): String =
        "${runId ?: "no-run"}/$role/$boot-${next.incrementAndGet()}/$withinSend"

    /** The process's own instance; a test that wants a *second* process builds its own. */
    companion object {
        val current = UsageAttempts()
    }
}

/**
 * The id of one **user message**, issued once before its first model request.
 *
 * Different from [UsageAttempts]: that mints a fresh id per attempt for de-duplication, while the request id is the
 * same across a plan's failover attempts and the task that follows the plan. The settings page counts distinct
 * request ids today; two attempts of one message must therefore share one id, and the next message gets a new one.
 *
 * The boot tag keeps two process lifetimes from colliding in a persisted book, exactly as [UsageAttempts] does.
 */
class UsageRequestIds(
    private val boot: String = java.util.UUID.randomUUID().toString().take(8),
) {
    private val next = java.util.concurrent.atomic.AtomicLong(0)

    /** A fresh request id: `req-<boot>-<n>`. Never empty, so it survives a round trip through the book file. */
    fun next(): String = "req-$boot-${next.incrementAndGet()}"

    companion object {
        /** The app's issuer; the session asks it once per user message. */
        val current = UsageRequestIds()
    }
}

object UsageScope {
    private val current = ThreadLocal<String?>()

    fun enter(runId: String) = current.set(runId)
    fun exit() = current.remove()
    fun currentRunId(): String? = current.get()
}
