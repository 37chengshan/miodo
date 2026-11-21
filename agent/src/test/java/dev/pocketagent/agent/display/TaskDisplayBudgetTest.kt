package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayRefusal
import dev.pocketagent.m0c.display.TaskDisplayStart
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUTO-STALL: an arming attempt must not be able to hold a task.
 *
 * The reported run sat on "Launch the Settings app…" for 1:40 because `TaskDisplay.start()` called
 * `armTransport()` and waited for it, and on that phone one arming attempt is a TLS handshake plus a full
 * ephemeral-port scan — 27 to 44 seconds each, three of them. The task card, the chat and the owner's screen
 * all looked frozen for two minutes, and then the target app appeared on the owner's screen unannounced.
 *
 * So the contract this pins is a *decision*, not an attempt: when a virtual display cannot be had within the
 * budget, the task is told so and continues (Auto) — it is never left waiting for an arm that may never return.
 */
class TaskDisplayBudgetTest {

    private val spec = dev.pocketagent.m0c.display.DisplaySpec(1080, 2400, 420)

    /** An arm that never comes back in time — the shape every stuck attempt had on the device. */
    private fun slowArm(holdMs: Long): () -> Boolean = {
        Thread.sleep(holdMs)
        false
    }

    private fun display(arm: () -> Boolean, budgetMs: Long) = TaskDisplay(
        mode = DisplayMode.Auto,
        armTransport = arm,
        currentTransport = { null },
        newDevice = { error("no display can exist without a shell") },
        register = { _, _, _ -> false },
        unregister = { _, _ -> },
        spec = spec,
        armBudgetMs = budgetMs,
    )

    @Test
    fun aStuckArmIsADecisionNotAWait() = runBlocking {
        val budget = 300L
        val target = display(slowArm(holdMs = 5_000), budgetMs = budget)
        val startedAt = System.nanoTime()
        val started = target.start()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(
            "a display that cannot be armed in time is the no-transport path",
            TaskDisplayRefusal.NO_TRANSPORT,
            (started as TaskDisplayStart.FellBackToMain).reason,
        )
        assertTrue(
            "start() must return within its budget, not after the arm finishes: took ${elapsedMs}ms for a ${budget}ms budget",
            elapsedMs < budget * 5,
        )
    }

    @Test
    fun anArmThatAnswersInTimeIsStillUsed() = runBlocking {
        // The budget must not turn a working arming into a fallback: the same seam, answered quickly.
        val installed = java.util.concurrent.atomic.AtomicBoolean(false)
        val target = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { Thread.sleep(20); installed.set(true); true },
            currentTransport = { if (installed.get()) FakeShell else null },
            newDevice = { _ -> FakeDevice() },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            armBudgetMs = 2_000L,
        )
        val started = target.start()
        assertTrue("a shell that arrived inside the budget must be used", started is TaskDisplayStart.OnVirtual)
    }

    private val FakeShell: dev.pocketagent.m0c.display.ShellTransport = object : dev.pocketagent.m0c.display.ShellTransport {
        override fun exec(command: String, timeoutMs: Int): String = ""
        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
        override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
        override fun open(command: String, timeoutMs: Int): dev.pocketagent.m0c.display.ShellSession =
            error("not used")
    }

    private class FakeDevice : dev.pocketagent.m0c.display.VirtualDisplayDevice {
        override suspend fun create(
            connection: dev.pocketagent.m0c.display.DebugConnectionId,
            spec: dev.pocketagent.m0c.display.DisplaySpec,
        ): dev.pocketagent.m0c.display.DisplayCreation =
            dev.pocketagent.m0c.display.DisplayCreation.Created(
                dev.pocketagent.m0c.display.VirtualDisplayLease(9, "lease-9", connection),
            )

        override suspend fun launch(
            lease: dev.pocketagent.m0c.display.VirtualDisplayLease,
            component: dev.pocketagent.m0c.display.LaunchComponent,
        ): dev.pocketagent.m0c.display.DisplayLaunch = dev.pocketagent.m0c.display.DisplayLaunch.Uncertain

        override suspend fun moveTask(
            lease: dev.pocketagent.m0c.display.VirtualDisplayLease,
            task: dev.pocketagent.m0c.display.DisplayAppTask,
            direction: dev.pocketagent.m0c.display.TaskMoveDirection,
        ): dev.pocketagent.m0c.display.DisplayTaskMove = dev.pocketagent.m0c.display.DisplayTaskMove.Refused

        override suspend fun capturePreviewPng(
            lease: dev.pocketagent.m0c.display.VirtualDisplayLease,
        ): ByteArray? = null

        override suspend fun close(lease: dev.pocketagent.m0c.display.VirtualDisplayLease) = Unit
    }
}
