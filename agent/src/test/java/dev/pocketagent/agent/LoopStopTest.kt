package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE-FIX1 P0-2: stopping a run stops the loop.
 *
 * Two things have to be true, and both are about what the loop does *after* the owner says stop:
 *  - the job is cancelled, so the loop cannot call submit again;
 *  - the engine's stop is still sent, because the gate is the thing holding an approval and it must be told.
 *
 * A loop that keeps its job alive after stop keeps spending (a model call per turn) and can submit an action the
 * owner believed they had cancelled.
 */
class LoopStopTest {

    @Test
    fun stopCancelsTheLoopAndStillTellsTheEngine() {
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val stop = src.substringAfter("override fun stop()", "")
        assertTrue("stop must cancel the loop job", "loopJob?.cancel()" in stop)
        assertTrue("and must forget it, so a later stop does not act on a finished run", "loopJob = null" in stop)
        assertTrue("the engine is still told to stop", "\"stop\"" in stop)
    }

    @Test
    fun aFinishedRunEndsItsEngine() {
        // P1-7: the engine holds the observation backend and the pending approval, so it belongs to one run.
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("finishRun must release the engine", "endEngineFor(runId)" in src)

        val service = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt").readText()
        assertTrue("the service must offer that release", "fun endEngineFor(taskId: String)" in service)
        val release = service.substringAfter("fun endEngineFor(taskId: String)", "").take(600)
        assertTrue("it must stop the engine", "currentEngine?.stop()" in release)
        assertTrue("it must drop the reference", "currentEngine = null" in release)
        assertTrue("it must abandon a pending approval", "abortPending()" in release)
        // The display is not ours: a lease outlives the task and is released by the helper or by unregistering.
        assertTrue(
            "it must not close the display lease",
            "unregisterVirtualDisplay" !in release && "close()" !in release,
        )
    }
}
