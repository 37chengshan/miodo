package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5-B: the loop a task runs is frozen when it starts.
 *
 * The rule is the same one the run mode has, and it exists for the same reason: two engines driving one screen is not
 * a configuration, it is a race. A preference that can change mid-run would let a task start on the old loop and end
 * on Mika's, or the reverse, with the gate, the stop latch and the card all describing different runs.
 *
 * What these pin is the *shape* of the freeze — one read per task, stored on the session, never re-read while the task
 * runs — because that is what makes the rule true rather than a promise. The preference readers themselves are the
 * host's (debug-only, release always Old) and are tested where they live.
 */
class EngineChoiceFrozenTest {

    @Test
    fun theChoiceIsOneValueNotAFlagPair() {
        // Two values, both meaningful, and the default is the shipped loop. A third value would need a third path; a
        // boolean would need a reader that decides what "absent" means at every call site.
        assertEquals(listOf("Old", "Mika"), EngineChoice.entries.map { it.name })
        assertEquals(EngineChoice.Old, EngineChoice.entries.first())
    }

    /**
     * The freeze is a property of where the read happens, not of a test: `sendInternal` calls the reader once, next
     * to `activeRunMode`, and no other code path reads it. Asserted against the source because the alternative is a
     * test that changes a preference mid-run and hopes the timing of a coroutine shows it — which is exactly the kind
     * of test that passes for the wrong reason.
     */
    @Test
    fun theChoiceIsReadOncePerTaskBesideTheMode() {
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        // Call sites only: the declaration itself also contains the name.
        val reads = Regex("""^\s*chooseEngine\(\)$""", RegexOption.MULTILINE).findAll(src).count()
        assertEquals("exactly one read of the engine preference per task", 1, reads)
        val block = src.substringAfter("activeRunMode = options.resolveMode(preferredRunMode())", "").take(600)
        assertTrue(
            "the freeze must sit with the mode's, so neither can be edited without the other in view",
            "chooseEngine()" in block,
        )
        assertTrue("the frozen value is a field, not a local", "var activeEngine: EngineChoice" in src)
    }

    @Test
    fun theRunReadsTheFrozenFieldAndNeverThePreference() {
        // `startEngine` is the only place that decides which loop a task gets. If it read the preference instead of
        // the frozen field, a task could switch engines between planning and its first step.
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val start = src.substringAfter("val run = DisplayRun(", "").take(1_200)
        assertTrue("the run is given the frozen choice", "engineChoice = activeEngine" in start)
        assertTrue("and only on the Mika path", "activeEngine == EngineChoice.Mika" in start)
    }
}
