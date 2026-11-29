package dev.pocketagent.agent.queue

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue
import dev.pocketagent.contracts.json.jsonArray
import dev.pocketagent.contracts.json.jsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the per-conversation follow-up queue.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/FollowUpQueue.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Edits of substance, all three because this app has one conversation per session rather than a
 * conversation table:
 *   - no `RunProvenance` / `ChannelPeer` / `channelMessageId`: there is no channel layer, and the run origin
 *     is implied by who enqueued (the owner, or a scheduled task), which [QueuedFollowUp.source] already says;
 *   - the JSON is written through this module's own tree (`dev.pocketagent.contracts.json`) instead of
 *     kotlinx.serialization, and the store is a [File] that the host supplies;
 *   - [FollowUpQueue.claimNext] keeps Mika's rule (one item per conversation, only when that conversation
 *     is free) but the free test is a `Boolean` supplied by the caller, since this session runs one task.
 */

/** Where a queued item came from: the owner chose to queue it, or a scheduled run landed while one was running. */
enum class QueuedSource { Explicit, Fallback, Scheduled }

/**
 * D3: one attachment waiting with a queued line.
 *
 * [uri] is the content resolver URI the owner picked; [mimeType] and [name] are what the run's prompt/attachment
 * header needs to describe it without opening it. The URI is the recoverable reference — the file stays where the
 * picker put it, and a revoked grant is the run's to report, not this store's to hide.
 */
data class QueuedAttachment(
    val uri: String,
    val mimeType: String? = null,
    val name: String? = null,
)

/**
 * One line waiting for the next run to start.
 *
 * [claimed] lives only in memory: the session has taken it and is registering the run. If the process dies
 * right now, the item is still pending after the restart (Better to run it twice than to lose it — except that
 * the run ledger's `followUpId` is what actually de-duplicates, so a restart does not re-run it).
 */
data class QueuedFollowUp(
    val id: String,
    /** Which conversation the line belongs to. One session can hold one conversation; this is the owner's id. */
    val conversationId: String,
    val text: String,
    val createdAt: Long = 0L,
    val source: QueuedSource = QueuedSource.Explicit,
    /**
     * For a line a scheduled task put here: the trigger window it belongs to.
     *
     * Mika carries the whole run provenance through the queue for the same reason ("a queued item does not change
     * the task's identity"): the run that finally happens must report its outcome to the same window, or the plan
     * page shows a run that never resolved. Null for a line the owner queued.
     */
    val windowKey: String? = null,
    /**
     * For a scheduled *check*: the read-only instruction the loop runs. [text] is the plan's own goal, which is what
     * the conversation shows; the check is what the loop is asked to do.
     *
     * Without this the queued check would be run as its action on the next drain — the plan would "act" by
     * performing a read-only check and then be retired as delivered, which is the one way a conditional plan can
     * look like it worked while never having done anything.
     */
    val checkGoal: String? = null,
    /**
     * For a scheduled line: the app its plan belongs to, carried the same way as [windowKey] (TOOLS-1124 §3).
     *
     * A queued plan runs later than it was due; the app must still be the one it was saved with, not whatever the
     * model resolves from the goal when the queue finally drains.
     */
    val targetPkg: String? = null,
    /**
     * The mode the owner chose for *this sentence*, when they chose one (c17).
     *
     * `send(text, RunOptions(mode))` during a running task is queued, and the queue used to keep only the text —
     * so a long-press "run this one in the foreground / on the virtual display" was silently replaced by whatever
     * preference was set when the queue drained. Null means "the owner did not override for this line": the
     * preference at drain time decides, which is the right answer for a line typed with no choice attached.
     *
     * A **new** entry field, so an existing queue file simply has no `modeOverride` and loads as null (the old
     * behaviour). [RunMode] is stored by name, like [source], so a renamed value is dropped rather than guessed.
     */
    val modeOverride: dev.pocketagent.agent.RunMode? = null,
    val hasAttachments: Boolean = false,
    /**
     * D3: the attachments themselves, not only the flag.
     *
     * The session used to keep the owner's files in a process-memory map keyed by this item's id; a restart lost
     * them while [hasAttachments] stayed true, so the run that drained the line had a marker and no file. A file
     * written before this field has no key and loads with an empty list while keeping the flag: the old entry is not
     * invented back, and the run that cannot find its file reports it.
     */
    val attachments: List<QueuedAttachment> = emptyList(),
    val claimed: Boolean = false,
)

/** Where the queue is persisted; a test swaps in an in-memory implementation. */
interface FollowUpQueueStore {
    fun load(): List<QueuedFollowUp>
    fun save(items: List<QueuedFollowUp>)
}

/** In-memory queue: the default dependency of [FollowUpQueue] for tests and previews. */
class MemoryFollowUpQueueStore(initial: List<QueuedFollowUp> = emptyList()) : FollowUpQueueStore {
    private var items = initial.toList()

    @Synchronized override fun load(): List<QueuedFollowUp> = items

    @Synchronized override fun save(items: List<QueuedFollowUp>) {
        this.items = items.toList()
    }
}

/**
 * The queue as a file in the app's private directory: every change writes a temp file, syncs it, then replaces
 * the real one atomically.
 *
 * A file that cannot be read is renamed to `.corrupt-<time>` and treated as an empty queue, so the next write
 * cannot be what destroys the owner's pending lines. `claimed` is not written: an item taken but not yet
 * registered is still pending after a restart.
 */
class FileFollowUpQueueStore(private val file: File) : FollowUpQueueStore {

    @Synchronized override fun load(): List<QueuedFollowUp> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = Json.parse(file.readText()) as? JsonValue.JsonArray
                ?: error("follow-up queue is not an array")
            root.items.mapNotNull { element ->
                val o = (element as? JsonValue.JsonObject)?.fields ?: return@mapNotNull null
                val id = (o["id"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                val conversationId = (o["conversationId"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                val text = (o["text"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                QueuedFollowUp(
                    id = id,
                    conversationId = conversationId,
                    text = text,
                    createdAt = (o["createdAt"] as? JsonValue.JsonNumber)?.value?.toLong() ?: 0L,
                    source = QueuedSource.entries.firstOrNull { it.name == (o["source"] as? JsonValue.JsonString)?.value }
                        ?: QueuedSource.Explicit,
                    windowKey = (o["windowKey"] as? JsonValue.JsonString)?.value,
                    checkGoal = (o["checkGoal"] as? JsonValue.JsonString)?.value,
                    targetPkg = (o["targetPkg"] as? JsonValue.JsonString)?.value,
                    // A file written before c17 has no key at all: null, which is the pre-c17 behaviour.
                    hasAttachments = (o["hasAttachments"] as? JsonValue.JsonBoolean)?.value == true,
                    // D3: the URIs a newer file carries; an older file has no key and keeps the flag above.
                    attachments = (o["attachments"] as? JsonValue.JsonArray)?.items?.mapNotNull { element ->
                        val a = (element as? JsonValue.JsonObject)?.fields ?: return@mapNotNull null
                        val uri = (a["uri"] as? JsonValue.JsonString)?.value ?: return@mapNotNull null
                        QueuedAttachment(
                            uri = uri,
                            mimeType = (a["mimeType"] as? JsonValue.JsonString)?.value,
                            name = (a["name"] as? JsonValue.JsonString)?.value,
                        )
                    }.orEmpty(),
                    modeOverride = (o["modeOverride"] as? JsonValue.JsonString)?.value
                        ?.let { name -> dev.pocketagent.agent.RunMode.entries.firstOrNull { it.name == name } },
                )
            }.distinctBy { it.id }
        }.getOrElse {
            // Keep the bad file: whatever is in it may still be what the owner wants, and a later write must not
            // be the thing that erases it.
            var backup = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
            var n = 1
            while (backup.exists()) backup = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis() + "-" + n++)
            runCatching { file.renameTo(backup) }
            emptyList()
        }
    }

    @Synchronized override fun save(items: List<QueuedFollowUp>) {
        file.parentFile?.mkdirs()
        val json = Json.stringify(
            jsonArray(
                items.map { q ->
                    jsonObject(
                        "id" to JsonValue.JsonString(q.id),
                        "conversationId" to JsonValue.JsonString(q.conversationId),
                        "text" to JsonValue.JsonString(q.text),
                        "createdAt" to JsonValue.JsonNumber(q.createdAt.toDouble()),
                        "source" to JsonValue.JsonString(q.source.name),
                        "windowKey" to (q.windowKey?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                        "checkGoal" to (q.checkGoal?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                        "targetPkg" to (q.targetPkg?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                        "hasAttachments" to JsonValue.JsonBoolean(q.hasAttachments),
                        "attachments" to jsonArray(q.attachments.map { a ->
                            jsonObject(
                                "uri" to JsonValue.JsonString(a.uri),
                                "mimeType" to (a.mimeType?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                                "name" to (a.name?.let { JsonValue.JsonString(it) } ?: JsonValue.JsonNull),
                            )
                        }),
                        "modeOverride" to (q.modeOverride?.let { JsonValue.JsonString(it.name) } ?: JsonValue.JsonNull),
                    )
                },
            ),
        )
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!temp.renameTo(file)) {
            temp.delete()
            error("follow-up queue rename failed")
        }
    }
}

/**
 * The next tasks in this conversation, in order.
 *
 * The session takes one per conversation with [claimNext] and removes it with [remove] once the run is
 * registered. [changes] is what the UI reads — including items that are claimed but not yet removed, which the
 * UI hides by [QueuedFollowUp.claimed], so a line never disappears from the list before its run starts.
 */
class FollowUpQueue(private val store: FollowUpQueueStore = MemoryFollowUpQueueStore()) {
    private val _changes = MutableStateFlow(store.load())
    val changes: StateFlow<List<QueuedFollowUp>> = _changes.asStateFlow()

    /** Idempotent by id: the same line enqueued twice replaces the old one unclaimed (send races with run end). */
    @Synchronized
    fun add(item: QueuedFollowUp): Boolean {
        val current = _changes.value
        val next = if (current.any { it.id == item.id }) {
            current.map { if (it.id == item.id) item.copy(claimed = false) else it }
        } else {
            current + item.copy(claimed = false)
        }
        return publish(next)
    }

    /** The owner cancels: an item already claimed (its run is starting) cannot be cancelled. */
    @Synchronized
    fun cancel(id: String): QueuedFollowUp? {
        val item = _changes.value.firstOrNull { it.id == id && !it.claimed } ?: return null
        return if (publish(_changes.value.filterNot { it.id == id })) item else null
    }

    /**
     * Takes the next item: only for a free conversation and not yet claimed. With [onlyConversation], only that
     * one is considered. Without it, at most one item per conversation is taken, in queue order.
     *
     * The claim is not persisted: a death before registration retries, and one after registration is
     * de-duplicated by the run ledger's own record of the item.
     */
    @Synchronized
    fun claimNext(
        isFree: (String) -> Boolean,
        onlyConversation: String? = null,
        alreadyStarted: (QueuedFollowUp) -> Boolean = { false },
    ): List<QueuedFollowUp> {
        val picked = mutableListOf<QueuedFollowUp>()
        val conversations = mutableSetOf<String>()
        for (item in _changes.value) {
            if (item.claimed || alreadyStarted(item)) continue
            if (onlyConversation != null && item.conversationId != onlyConversation) continue
            if (!conversations.add(item.conversationId)) continue
            if (!isFree(item.conversationId)) {
                conversations.remove(item.conversationId)
                continue
            }
            picked += item
            if (onlyConversation != null) break
        }
        if (picked.isEmpty()) return emptyList()
        val ids = picked.map { it.id }.toSet()
        _changes.value = _changes.value.map { if (it.id in ids) it.copy(claimed = true) else it }
        return picked
    }

    /** The run started, or a capacity queue was cancelled: take this one out of the ledger and write it. */
    @Synchronized
    fun remove(id: String): Boolean {
        val current = _changes.value
        if (current.none { it.id == id }) return false
        return publish(current.filterNot { it.id == id })
    }

    @Synchronized
    fun dropConversation(conversationId: String) {
        val current = _changes.value
        if (current.none { it.conversationId == conversationId }) return
        publish(current.filterNot { it.conversationId == conversationId })
    }

    /**
     * Startup housekeeping (b11 D4).
     *
     * Two kinds of leftovers, two different answers, and the difference is ownership:
     *  - **Explicit/Fallback** belong to the conversation they were typed in. That conversation is over (its rows are
     *    gone), so the line can never be shown or run again: it is deleted rather than kept as a row nobody can see
     *    or cancel. (The coordinator's answer to the earlier question: no entry point for them.)
     *  - **Scheduled** items belong to a *plan*, not to a chat. A plan still exists after a restart, so its pending
     *    run must not be thrown away with the chat — but it also must not leave its window hanging. They are moved
     *    into [intoConversation] (the conversation this process is showing) so the run happens now and the plan's
     *    window is resolved. Chosen over "report missed to the ledger" because the queue already holds a runnable
     *    line and TriggerRuntime has no way to re-dispatch one; dropping it would silently lose a plan's run.
     */
    @Synchronized
    fun carryOver(intoConversation: String): List<QueuedFollowUp> {
        val current = _changes.value
        val keep = mutableListOf<QueuedFollowUp>()
        val moved = mutableListOf<QueuedFollowUp>()
        for (item in current) {
            when {
                item.conversationId == intoConversation -> keep += item
                item.source == QueuedSource.Scheduled -> {
                    val carried = item.copy(conversationId = intoConversation)
                    keep += carried
                    moved += carried
                }
                // Explicit/Fallback of a conversation that is over: nothing can ever show or run it again.
                else -> Unit
            }
        }
        if (keep.size != current.size || moved.isNotEmpty()) publish(keep)
        return moved
    }

    /** This conversation's items that have not been taken yet, in order. */
    @Synchronized
    fun pendingFor(conversationId: String): List<QueuedFollowUp> =
        _changes.value.filter { it.conversationId == conversationId && !it.claimed }

    @Synchronized
    fun containsId(id: String): Boolean = _changes.value.any { it.id == id }

    @Synchronized
    fun contains(conversationId: String): Boolean =
        _changes.value.any { it.conversationId == conversationId && !it.claimed }

    /**
     * Writes to disk before publishing memory state; a caller must not report an item as durably queued when
     * the write failed. Returns whether it was written.
     */
    private fun publish(items: List<QueuedFollowUp>): Boolean {
        val next = items.toList()
        return runCatching {
            store.save(next)
            _changes.value = next
        }.isSuccess
    }

    companion object {
        /** A fresh id for a line the owner queued. */
        fun newId(): String = UUID.randomUUID().toString()
    }
}
