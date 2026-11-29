package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.assembly.toolDispatcher
import dev.pocketagent.agent.mika.capabilities.MikaCapabilityRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane C5 wiring: a saved route is Mika's, not the old `RoutinesForTasks` format, and the run offers it only when the
 * replay switch is on.
 *
 * The learner's own rules are `MikaRouteLearningTest`; what could silently fall back here is the session's store
 * (the old routines directory is a different format), the sink composition (learning and the card must both see the
 * events), and the matcher gate (`flags.replay` alone must not feed the loop a route the owner did not enable).
 */
class MikaRouteWiringTest {
    private val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
    private val mika = java.io.File("src/main/java/dev/pocketagent/agent/mika/MikaRun.kt").readText()

    @Test
    fun theSessionOwnsAMikaRouteStoreAndFreezesTheSwitches() {
        assertTrue("the session creates the store in Mika's own directory",
            "MikaRouteStore(File(context.filesDir, \"routes\"))" in session)
        val factory = session.substringAfter("private fun mikaRunFactory(", "").substringBefore("private fun taskRowFor")
        assertTrue("the store reaches the run", "routeStore = mikaRouteStore," in factory)
        assertTrue("recording is its own switch", "routeRecordEnabled = routeSettings.recordEnabled," in factory)
        assertTrue("replay is its own switch", "routeReplayEnabled = routeSettings.replayEnabled," in factory)
        assertTrue("flags.replay is on for either switch",
            "replay = routeSettings.recordEnabled || routeSettings.replayEnabled," in factory)
    }

    @Test
    fun theRunComposesTheLearningSinkAndOnlyReplaysWhenEnabled() {
        assertTrue("learning is built per run from the store", "MikaRouteLearning(" in mika)
        assertTrue("both sinks see the events", "routeLearning.event(e)" in mika && "bridgeSink.event(e)" in mika)
        assertTrue("the composed sink is the loop's", "sink = runSink," in mika)
        assertTrue("the matcher is gated by the replay switch", "if (options.routeReplayEnabled && routeLearning != null)" in mika)
        assertTrue("the matcher is the learning adapter's", "routeLearning.matcher(options.model)" in mika)
        assertTrue("the route is finished after the loop", "routeLearning?.finish(" in mika)
        assertTrue("only a clean success counts as Done",
            "ending is com.wangzan101.mika.core.agent.TaskState.Succeeded &&\n                            !ending.doubtful && ending.unconfirmed.isEmpty()" in mika)
    }

    @Test
    fun theStandardCapabilitiesAreAllBackedByTheLiveDispatcher() {
        // C5 item (c): every capability this lane advertises must name a tool the real dispatcher knows. A prompt
        // section that claims a tool nothing registered fails here, before a model spends a turn calling it.
        val index = toolDispatcher(MikaFolderFilesTest.SilentScreen()).index
        assertEquals(
            "nothing in the standard set is missing from the live tool index",
            emptyList<String>(),
            MikaCapabilityRegistry.STANDARD.missingTools(index),
        )
    }
}
