package dev.pocketagent.journal

import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import java.io.File

/**
 * Append-only JSONL journal on disk. Each [append] is flushed before returning,
 * which is what lets the gate journal `dispatched` write-ahead of the input
 * backend.
 *
 * [readAll] tolerates a truncated or malformed final line: a crash in the middle
 * of an append must not make the journal unreadable. Malformed lines elsewhere
 * are also skipped, because the journal is evidence, not a checksum.
 */
class JsonlJournalStore(private val file: File) : JournalStore {
    private val lock = Any()

    init {
        file.parentFile?.mkdirs()
    }

    override fun append(event: JournalEvent) {
        synchronized(lock) {
            file.appendText(JournalCodec.encode(event) + "\n", Charsets.UTF_8)
        }
    }

    override fun readAll(): List<JournalEvent> =
        synchronized(lock) {
            if (!file.exists()) return emptyList()
            file.readLines(Charsets.UTF_8)
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { line -> runCatching { JournalCodec.decode(line) }.getOrNull() }
                .toList()
        }
}

/** In-memory [JournalStore] for tests and for dry runs. */
class InMemoryJournalStore(initial: List<JournalEvent> = emptyList()) : JournalStore {
    private val lock = Any()
    private val events = initial.toMutableList()

    override fun append(event: JournalEvent) {
        synchronized(lock) { events += event }
    }

    override fun readAll(): List<JournalEvent> = synchronized(lock) { events.toList() }
}
