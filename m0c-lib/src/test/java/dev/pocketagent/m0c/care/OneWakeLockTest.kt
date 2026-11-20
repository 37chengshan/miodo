package dev.pocketagent.m0c.care

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * W1d: one screen lock, not two.
 *
 * The wake lock for a running task was already ported for the scheduled-task work
 * (`agent/src/main/java/dev/pocketagent/agent/KeepAwake.kt`). This task adds the CPU lock, the unlock gate, the
 * accessibility repair and the mute ledger — and it must *reuse* that lock rather than bring a second copy,
 * because two owners of one screen would fight: one releasing while the other still works is a dark screen in the
 * middle of a task, which is exactly the failure both files exist to prevent.
 *
 * A source-level check, deliberately: the duplication this guards against is an *addition to the tree*, so only
 * something that reads the tree can catch it in the commit that introduces it.
 */
class OneWakeLockTest {

    private val root = java.io.File("..").let { File(it, "").canonicalFile }

    /** The single allowed definition of a screen wake lock, and the one allowed acquisition of it. */
    private val owner = "agent/src/main/java/dev/pocketagent/agent/KeepAwake.kt"

    private fun sources(vararg dirs: String): List<File> = dirs.flatMap { dir ->
        File(root, dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    @Test
    fun onlyTheAgentModulesKeepAwakeCreatesAScreenWakeLock() {
        val offenders = sources("agent/src/main", "m0c-lib/src/main")
            .filter { it.path.replace(File.separatorChar, '/').let { path -> !path.endsWith(owner) } }
            .filter { it.readText().contains("SCREEN_DIM_WAKE_LOCK") || it.readText().contains("SCREEN_BRIGHT_WAKE_LOCK") }
            .map { it.name }
        assertTrue("a second screen wake lock exists: $offenders", offenders.isEmpty())
    }

    @Test
    fun theCareLayerHoldsTheCpuLockAndSaysWhy() {
        // The one lock this port adds. If it disappears, the "a ROM sleeps past the screen lock" case is back with
        // nothing recording the decision; if its bound disappears, a forgotten task pins the phone awake.
        val cpu = File(root, "m0c-lib/src/main/java/dev/pocketagent/m0c/care/WakeLock.kt")
        assertTrue("the CPU lock lives in the care layer", cpu.isFile)
        val text = cpu.readText()
        assertTrue(text.contains("PARTIAL_WAKE_LOCK"))
        assertTrue("bounded", text.contains("MAX_HOLD_MS"))
    }

    @Test
    fun theSessionStillOwnsExactlyOneKeepAwake() {
        val session = File(root, "agent/src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("the session holds the screen lock", session.contains("KeepAwake("))
        // The care handle must not take one too: RunCare's constructor has a CPU lock and no screen lock.
        val care = File(root, "m0c-lib/src/main/java/dev/pocketagent/m0c/care/DeviceCare.kt").readText()
        assertFalse("RunCare must not own a second screen lock", care.contains("ScreenWakeLock"))
    }
}
