package dev.pocketagent.engine

import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Stage

/** Small write-through helper around a [JournalStore]. */
internal class JournalWriter(
    private val store: JournalStore,
    private val clock: Clock,
) {
    private val lock = Any()
    private val inMemory = mutableListOf<JournalEvent>()

    fun record(
        taskId: String,
        actionId: String?,
        stage: Stage,
        detail: Map<String, String> = emptyMap(),
    ): JournalEvent {
        val event = JournalEvent(
            at = clock.now(),
            taskId = taskId,
            actionId = actionId,
            stage = stage,
            detail = detail,
        )
        synchronized(lock) {
            store.append(event)
            inMemory += event
        }
        return event
    }

    val events: List<JournalEvent>
        get() = synchronized(lock) { inMemory.toList() }
}
