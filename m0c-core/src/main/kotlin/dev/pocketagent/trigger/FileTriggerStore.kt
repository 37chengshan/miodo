package dev.pocketagent.trigger

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the file-backed plan store.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/FileTriggerStore.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Edits: one file instead of a primary file plus a `.conditions` sidecar (see [TriggerCodec]); the write is
 * still temp-file + fsync + atomic replace, and a claim is persisted before [claimDue] returns it, so an alarm
 * that arrives twice cannot dispatch a slot twice.
 */

/**
 * Plans and their ledger in one file, replaced atomically.
 *
 * [claimDue] and [claimNow] write to disk before returning the window: a window that came back but did not
 * reach the file would be dispatched again after a restart, and a ledger that says "dispatched" is the only
 * thing that stops that. A save that fails puts the in-memory state back to the last committed snapshot and
 * rethrows, so memory never claims something the disk does not hold.
 */
class FileTriggerStore(
    private val file: File,
) : TriggerStore {
    private var committed = load()
    private var memory = MemoryTriggerStore(committed)

    @Synchronized override fun upsert(trigger: TriggerDefinition) {
        memory.upsert(trigger)
        save()
    }

    /** Saves an edit and keeps the ledger; see [MemoryTriggerStore.edit]. */
    @Synchronized fun edit(trigger: TriggerDefinition): Boolean = memory.edit(trigger).also { if (it) save() }

    @Synchronized override fun remove(id: String) {
        memory.remove(id)
        save()
    }

    @Synchronized override fun get(id: String) = memory.get(id)
    @Synchronized override fun all() = memory.all()
    @Synchronized override fun windows() = memory.windows()

    @Synchronized override fun claimDue(nowMs: Long, eligible: (TriggerDefinition) -> Boolean): List<TriggerWindow> =
        memory.claimDue(nowMs, eligible).also { if (it.isNotEmpty()) save() }

    @Synchronized override fun claimNow(id: String, nowMs: Long): TriggerWindow? =
        memory.claimNow(id, nowMs)?.also { save() }

    @Synchronized override fun mark(key: String, state: TriggerWindowState, reason: String?): Boolean =
        memory.mark(key, state, reason).also { if (it) save() }

    @Synchronized override fun retireDeliveredOneShots() {
        memory.retireDeliveredOneShots()
        save()
    }

    /** The current snapshot, for a host that wants to publish it to the UI after a change. */
    @Synchronized fun snapshot(): TriggerSnapshot = memory.snapshot()

    private fun load(): TriggerSnapshot {
        val empty = TriggerSnapshot(emptyList(), emptyList())
        if (!file.isFile) return empty
        val text = runCatching { file.readText() }.getOrNull() ?: return empty
        return runCatching { TriggerCodec.decode(text) }.getOrNull() ?: run {
            // Keep the unreadable file: the plans in it may still be what the owner wants, and the next save
            // must not be the thing that destroys them.
            runCatching { file.copyTo(File(file.parentFile, file.name + ".corrupt"), overwrite = true) }
            empty
        }
    }

    private fun save() {
        val snapshot = memory.snapshot()
        val bytes = TriggerCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
        try {
            writeAtomic(file, bytes)
            committed = snapshot
        } catch (e: Exception) {
            // The disk did not take it: forget the change, so a later claim cannot act on state that is not
            // stored and rethrow, so the caller does not report it as saved.
            memory = MemoryTriggerStore(committed)
            throw e
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        runCatching {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse {
            // A file system without atomic replace (a few emulated storage layouts) still needs the file written
            // before the caller reports success.
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
