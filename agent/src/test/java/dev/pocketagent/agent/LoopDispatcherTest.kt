package dev.pocketagent.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE-FIX1 P0-1: the loop must not run on the thread that draws the approval card.
 *
 * The loop blocks by design — `submit` waits for the owner, `observe` reads the accessibility tree. On the main
 * thread that makes the approval card unanswerable, and the run deadlocks against the person it is waiting for.
 */
class LoopDispatcherTest {

    @Test
    fun theLoopRunsOnItsOwnThreadNotTheCallers() = runBlocking {
        val caller = Thread.currentThread().name
        var inside = ""
        withContext(LoopDispatcher.single) { inside = Thread.currentThread().name }
        assertTrue("the loop thread has its own name: $inside", inside.startsWith(LoopDispatcher.LOOP_THREAD))
        assertFalse("and it is not the caller's thread", inside == caller)
    }

    @Test
    fun theCallerIsNotBlockedWhileTheLoopWorks() = runBlocking {
        // The property the ANR comes from: a blocking step on the loop thread must leave the caller free.
        var finished = false
        val scope = CoroutineScope(SupervisorJob() + LoopDispatcher.single)
        val job = scope.launch {
            Thread.sleep(300)
            finished = true
        }
        // The caller gets control back immediately: this line runs while the loop is still sleeping.
        assertFalse("the caller must not wait for the loop", finished)
        job.join()
        scope.cancel()
        assertTrue("the loop did finish", finished)
    }

    @Test
    fun oneThreadKeepsObserveAndSubmitInOrder() = runBlocking {
        // Two concurrent submissions would interleave observations and actions; one thread makes that impossible.
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val scope = CoroutineScope(SupervisorJob() + LoopDispatcher.single)
        val jobs = (1..6).map { index ->
            scope.launch {
                order.add(index)
                Thread.sleep(5)
                order.add(index * 10)
            }
        }
        jobs.forEach { it.join() }
        scope.cancel()
        // Each piece is immediately followed by its own follow-up, never by another piece's.
        order.chunked(2).forEach { pair ->
            assertTrue("a step must complete before the next starts: $order", pair[1] == pair[0] * 10)
        }
    }
}
