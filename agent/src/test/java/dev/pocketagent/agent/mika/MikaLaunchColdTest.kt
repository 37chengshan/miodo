package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * Review #3 (a): `phone_launch_app` carries `cold` to the host seam.
 *
 * The first wiring dropped it (`{ pkg, _ -> openAppDuringRun(pkg) }`), so a model that asked for a fresh task was
 * silently given "bring the existing one forward". This drives the real port. The host's flags are asserted in
 * EngineSession (source wiring) and by the service's `FLAG_ACTIVITY_CLEAR_TASK` use.
 */
class MikaLaunchColdTest {

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = 7,
        windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 9, displayId = 7)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "设置", pkg = "com.android.settings", windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = 7,
            ),
        ),
    )

    @Test
    fun thePortPassesColdToTheHostLaunch() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        var seen: Pair<String, Boolean>? = null
        val port = GateScreenPort(
            engine = world.engine,
            displayId = 7,
            packageName = "com.android.settings",
            runId = "run-cold",
            clock = { world.wall },
            observe = { world.current!! },
            latestStamp = { null },
            launchApp = { pkg, cold -> seen = pkg to cold; true },
        )
        val result = port.openApp("com.android.settings", cold = true)
        // CAP-3 23bbdee9: a done launch does not claim the screen changed; the next read says what it shows.
        assertEquals("the host launch is reported as done", MikaActionResult.Ok(changed = null), result)
        assertEquals("and cold was not dropped", "com.android.settings" to true, seen)
    }

    @Test
    fun aWarmLaunchKeepsColdFalse() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        var cold: Boolean? = null
        val port = GateScreenPort(
            engine = world.engine,
            displayId = 7,
            packageName = "com.android.settings",
            runId = "run-warm",
            clock = { world.wall },
            observe = { world.current!! },
            latestStamp = { null },
            launchApp = { _, c -> cold = c; true },
        )
        // Another app than the one in front: a warm open of the front app is a no-op and never reaches the host.
        port.openApp("com.android.chrome", cold = false)
        assertEquals(false, cold)
    }
}
