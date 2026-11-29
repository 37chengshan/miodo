package dev.pocketagent.agent.mika

import dev.pocketagent.agent.display.BudgetMeter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MikaBudgetTimeout : CancellationException("task_time_budget")

/** A stalled model cannot escape the host's task-wide clock; owner waits pause that same clock. */
internal suspend fun <T> withinMikaBudget(meter: BudgetMeter, block: suspend () -> T): T = coroutineScope {
    val work = async { block() }
    val watcher = launch {
        while (work.isActive) {
            if (meter.timeLeftMs() == 0L) {
                work.cancel(MikaBudgetTimeout())
                break
            }
            delay(50)
        }
    }
    try { work.await() } finally { watcher.cancel() }
}
