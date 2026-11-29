package dev.pocketagent.agent.runui

/**
 * F5-B: the one [TaskRunLedger] the process draws cards from.
 *
 * The app builds the ledger in `EngineHost` and passes it into `ChatPage`; a run started by the same session has to
 * publish into **that** instance, or the card the UI collects is a different object from the one the loop writes to
 * and the card never moves. A process-wide holder is how one object reaches both without making `:agent` know about
 * Compose or `:appui` know about the loop:
 *
 *  - the host calls [install] once, with the ledger it also hands to `ChatPage`;
 *  - a Mika run asks [current], which is null before the host has installed one (a service without a UI, a test);
 *  - a caller that has its own ledger (a test, a replayed run) passes it directly and never reads this.
 *
 * Thread-safe because the loop writes from its own coroutine while the UI collects on Main; the field is volatile and
 * the holder never duplicates the ledger, so a card has exactly one source of truth.
 */
object TaskRunHold {
    @Volatile
    private var installed: TaskRunLedger? = null

    /** Publishes the process's ledger. Idempotent: installing the same instance twice keeps it. */
    @Synchronized
    fun install(ledger: TaskRunLedger) {
        installed = ledger
    }

    /** The process's ledger, or null when no UI has been built in this process (a service, a test). */
    fun current(): TaskRunLedger? = installed

    /** A cold service and every recreated Activity acquire the same process ledger. */
    @Synchronized
    fun getOrCreate(): TaskRunLedger = installed ?: TaskRunLedger().also { installed = it }

    /** Drops the installed ledger, for a test that must not leak one into the next. */
    @Synchronized
    fun clear() {
        installed = null
    }
}
