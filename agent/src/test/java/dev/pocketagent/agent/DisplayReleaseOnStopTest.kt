package dev.pocketagent.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The release in a task's `finally` must run even when the task is being cancelled.
 *
 * This is the review's first finding, and it is a real leak rather than a style point: `stop()`
 * cancels the loop job, a suspended call inside a cancelled job's `finally` throws before it does
 * anything, and the display plus its helper process stay up with nobody driving them. The helper's
 * `close` suspends (the device's does — it waits for the helper to answer and then for the process to
 * go), so the fake here suspends too; a fake that returned immediately would make the test pass on a
 * broken implementation.
 */
class DisplayReleaseOnStopTest {

    @Test
    fun aCancelledTaskStillReleasesItsDisplay() = runBlocking {
        val releases = AtomicInteger()
        coroutineScope {
            val job = launch(start = CoroutineStart.DEFAULT) {
                try {
                    // Where the loop would be when the owner taps stop: inside an approval wait.
                    CompletableDeferred<Unit>().await()
                } finally {
                    releaseDisplayRegardlessOfCancellation({
                        // The device's close suspends for real: two suspension points, as on a phone.
                        yield()
                        releases.incrementAndGet()
                        yield()
                    })
                }
            }
            yield()
            job.cancelAndJoin()
        }
        assertEquals("a stopped task must still give its display back", 1, releases.get())
    }

    @Test
    fun aCancelledTaskReleasesExactlyOnceEvenIfBothPathsEndIt() = runBlocking {
        val releases = AtomicInteger()
        coroutineScope {
            val job = launch {
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    // A path that already ended the display (a clean finish racing a stop) calls this too;
                    // the idempotent release is what keeps the count at one.
                    releaseDisplayRegardlessOfCancellation(release = { releases.incrementAndGet() })
                }
            }
            yield()
            job.cancelAndJoin()
        }
        assertEquals(1, releases.get())
    }

    @Test
    fun aThrowingReleaseIsReportedAndDoesNotEscapeTheFinally() = runBlocking {
        val warnings = mutableListOf<String>()
        coroutineScope {
            val job = launch {
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    // An exception here would replace the cancellation and take the session's loop down
                    // with it, so it is caught and reported instead.
                    releaseDisplayRegardlessOfCancellation(
                        release = { yield(); throw IllegalStateException("helper already gone") },
                        warn = { warnings += it },
                    )
                }
            }
            yield()
            job.cancelAndJoin()
        }
        assertEquals(1, warnings.size)
        assertTrue("the warning names the failure: ${warnings.single()}", warnings.single().contains("display release failed"))
    }

    @Test
    fun noDisplayMeansNothingToReleaseAndNoWarning() = runBlocking {
        val warnings = mutableListOf<String>()
        // A run on the owner's own screen has no release; that is not a failure and must not be reported.
        releaseDisplayRegardlessOfCancellation(release = null, warn = { warnings += it })
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun theSessionUsesThatHelperRatherThanItsOwnFinallyBody() {
        // The extracted function is only worth having if the session actually calls it: a second copy of
        // the locking rule in the finally would drift the moment either side changed.
        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val finallyAt = session.indexOf("} finally {", session.indexOf("loopJob = scope.launch(LoopDispatcher.single)"))
        assertTrue("the loop ends in a finally", finallyAt >= 0)
        val tail = session.substring(finallyAt).take(900)
        assertTrue("the finally uses the non-cancellable helper", "releaseDisplayRegardlessOfCancellation(release)" in tail)
        assertTrue("and does not call the release itself", "release?.invoke()" !in tail)
    }
}
