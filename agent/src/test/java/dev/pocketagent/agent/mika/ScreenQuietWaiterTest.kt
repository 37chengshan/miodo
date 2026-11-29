package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3 / Gap #7: `waitStable` ends when accessibility content changes stay quiet for the quiet window (with a hard cap),
 * and `waitFor` (`phone_wait`) evaluates `stable` / `appear` / `disappear` / `activity` instead of returning false.
 */
class ScreenQuietWaiterTest {

    private val display = 7

    private fun screen(
        vararg labels: String,
        blockedApp: Boolean = false,
        activity: String? = ".MainActivity",
    ): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = 1L,
        displayId = display,
        blockedApp = blockedApp,
        windows = listOf(
            Window(
                pkg = "com.android.settings",
                type = WindowType.APPLICATION,
                windowId = 9,
                activity = activity,
                displayId = display,
            ),
        ),
        elements = labels.mapIndexed { i, text ->
            Element(
                ref = "n${i + 1}",
                role = ElementRole.TEXT,
                label = text,
                pkg = "com.android.settings",
                windowId = 9,
                bounds = Bounds(0, i * 100, 900, (i + 1) * 100),
                displayId = display,
            )
        },
    )

    private fun port(
        observe: () -> Observation,
        waiter: ScreenQuietWaiter,
    ): GateScreenPort {
        val clock = object : Clock {
            override fun now(): Long = 1_000L
            override fun elapsedRealtime(): Long = 1_000L
        }
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "ok",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = observe()
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult = InputPreparationResult.Ready(
                    object : InputPreparation {
                        override val description: String = "test"
                    },
                )

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "test")
                }
            },
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
        return GateScreenPort(
            engine = engine,
            displayId = display,
            packageName = "com.android.settings",
            runId = "run-wait",
            clock = { 1_000L },
            observe = observe,
            latestStamp = { null },
            waiter = waiter,
        )
    }

    @Test
    fun waitStableReturnsOnceContentVersionStaysQuietForWindow() = runBlocking {
        // Red-before: `GateScreenPort.waitStable` was `= true` (a no-op), so it returned at t=0 ms while
        // accessibility content events were still arriving at t=40 ms and t=120 ms — letting the next observation
        // race the transition instead of waiting for the 500 ms quiet window after the last change.
        var now = 0L
        val waiter = ScreenQuietWaiter(
            contentVersion = {
                when {
                    now < 40L -> 1L
                    now < 120L -> 2L
                    else -> 3L
                }
            },
            quietMs = 500L,
            pollMs = 50L,
            nowMs = { now },
            sleep = { ms -> now += ms },
        )

        val settled = waiter.waitStable(timeoutMs = 1_500L)

        assertTrue("screen quieted after t=120 ms and must return true", settled)
        // Last change observed on the poll at t=150 ms (version 2->3), so quiet window finishes at 150 + 500 = 650 ms,
        // well below the 1500 ms hard cap and strictly after the 120 ms transition finished.
        assertTrue("must wait at least quietMs after the last change (now=$now)", now >= 620L)
        assertTrue("must finish well before the 1500 ms hard cap (now=$now)", now < 1_500L)
    }

    @Test
    fun waitStableStopsAtHardCapWhenScreenKeepsChanging() = runBlocking {
        // Red-before: `waitStable` always returned `true` at t=0 ms and never enforced a hard cap against an
        // animating/noisy screen.
        var now = 0L
        var version = 0L
        val waiter = ScreenQuietWaiter(
            contentVersion = { ++version },
            quietMs = 500L,
            pollMs = 50L,
            nowMs = { now },
            sleep = { ms -> now += ms },
        )

        val settled = waiter.waitStable(timeoutMs = 1_500L)

        assertFalse("continuously changing screen must hit the hard cap and return false", settled)
        assertEquals("must stop exactly at the timeout cap", 1_500L, now)
    }

    @Test
    fun waitStableReturnsImmediatelyWhenNoContentVersionSourceIsWired() = runBlocking {
        // Tests that do not wire an accessibility service (contentVersion = { null }) must not sleep.
        var sleeps = 0
        val waiter = ScreenQuietWaiter(
            contentVersion = { null },
            quietMs = 500L,
            pollMs = 50L,
            nowMs = { 0L },
            sleep = { sleeps++ },
        )

        assertTrue(waiter.waitStable(1_500L))
        assertEquals(0, sleeps)
    }

    @Test
    fun waitForSupportsAppearDisappearActivityAndStableThroughGateScreenPort() = runBlocking {
        // Red-before: `GateScreenPort` did not override `ScreenPort.waitFor`, so `phone_wait` inherited `= false` and
        // immediately timed out for every condition (`appear`, `disappear`, `activity`, `stable`).
        var now = 0L
        val waiter = ScreenQuietWaiter(
            contentVersion = { if (now < 100L) 1L else 2L },
            quietMs = 500L,
            pollMs = 50L,
            nowMs = { now },
            sleep = { ms -> now += ms },
        )
        val p = port(
            observe = {
                when {
                    now < 200L -> screen("Loading...", activity = ".SplashActivity")
                    else -> screen("About emulated device", activity = ".SettingsActivity")
                }
            },
            waiter = waiter,
        )
        p.snapshot()

        assertTrue("appear matches once target text arrives", p.waitFor("appear", "About emulated", 1_000L))
        assertTrue("must have waited until t>=200 ms (now=$now)", now >= 200L)

        assertTrue("disappear succeeds once Loading... is gone", p.waitFor("disappear", "Loading", 1_000L))
        assertTrue("activity matches current window activity", p.waitFor("activity", "SettingsActivity", 1_000L))

        val beforeStable = now
        assertTrue("stable delegates to waitStable", p.waitFor("stable", null, 1_500L))
        assertEquals("quiet screen settles after quietMs", beforeStable + 500L, now)

        assertFalse("missing text times out cleanly", p.waitFor("appear", "NeverExists", 300L))
    }

    @Test
    fun waitForNeverLeaksBlockedAppLabels() = runBlocking {
        var now = 0L
        val waiter = ScreenQuietWaiter(
            contentVersion = { 1L },
            nowMs = { now },
            sleep = { ms -> now += ms },
        )
        val p = port(
            observe = { screen("Bank balance", blockedApp = true, activity = ".BankActivity") },
            waiter = waiter,
        )
        p.snapshot()

        assertFalse("blocked app must not match appear", p.waitFor("appear", "Bank", 200L))
        assertFalse("blocked app must not match activity", p.waitFor("activity", "BankActivity", 200L))
    }
}
