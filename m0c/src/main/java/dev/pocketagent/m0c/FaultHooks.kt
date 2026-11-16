package dev.pocketagent.m0c

import android.os.Process
import android.util.Log
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Stage

/**
 * Debug-only in-process fault injection. `authorized` kills right after the
 * journal line is persisted; `dispatched` is killed by the input backend after
 * the gesture has been performed (the gate persists `dispatched` before input).
 */
object FaultHooks {
    @Volatile
    private var killAfter: Stage? = null

    fun configure(stageName: String?) {
        killAfter = stageName?.takeIf { it.isNotBlank() }?.let { Stage.fromWire(it) }
        if (killAfter != null) Log.i(M0cService.TAG, "fault configured stage=${killAfter!!.wire}")
    }

    fun clear() {
        killAfter = null
    }

    fun afterJournal(stage: Stage) {
        if (!BuildConfig.DEBUG) return
        // `dispatched` must be killed after the input, never before it.
        if (stage == Stage.DISPATCHED) return
        if (killAfter == stage) killNow("journal:${stage.wire}")
    }

    fun afterDispatch(actionId: String) {
        if (!BuildConfig.DEBUG) return
        if (killAfter != Stage.DISPATCHED) return
        // The oracle's fault applies to the sensitive send, not to the plan's
        // preparatory setText action.
        if (actionId.contains("-set-text-")) return
        killNow("dispatch:${Stage.DISPATCHED.wire}")
    }

    private fun killNow(where: String) {
        Log.i(M0cService.TAG, "fault-kill where=$where pid=${Process.myPid()}")
        Process.killProcess(Process.myPid())
    }
}

/** JournalStore that lets the fault hook observe each persisted line. */
class HookedJournalStore(private val delegate: JournalStore) : JournalStore {
    override fun append(event: JournalEvent) {
        delegate.append(event)
        FaultHooks.afterJournal(event.stage)
    }

    override fun readAll(): List<JournalEvent> = delegate.readAll()
}
