package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import com.wangzan101.mika.core.uistate.ScreenDiagnosis
import com.wangzan101.mika.core.uistate.ScreenState
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.JournalEntry
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LANE FRAME Item 3: specific, actionable "cannot read the screen" outcomes on the Mika path.
 *
 * Red-before baseline:
 *  - `ScreenObservationMedia.checkScreen` returned generic `BLANK("no window")` regardless of whether the target
 *    app jumped to the main screen (vivo H17: Taobao), its process died (vivo H8: Notion), or the virtual display
 *    disconnected.
 *  - When a window exposed 0 accessibility nodes (vivo C3/H3: WeChat) and capture failed, `checkScreen` returned
 *    generic `BLANK("no readable elements")` and `ScreenSnapshot.captureError` was always `null`.
 *  - `GateScreenPort.submitGlobalWithFlow` always returned generic `"no_foreground_window"` with no distinction
 *    between `escaped_to_main`, `display_lost`, and `app_process_gone`.
 */
class ScreenUnreadableDiagnosisTest {

    @Test
    fun appJumpedToMainScreenIsDiagnosedSpecifically() = runBlocking {
        // Red before: returned generic BLANK("no window") and submitGlobal returned "no_foreground_window".
        val emptyVdObs = obs(displayId = VIRTUAL_DISPLAY_ID, windows = emptyList())
        val media = ScreenObservationMedia(
            displayId = VIRTUAL_DISPLAY_ID,
            targetPackage = "com.taobao.taobao",
            displayExists = { true },
            mainScreenTopPackage = { "com.taobao.taobao" },
            sleep = { },
        )
        val port = newPort(displayId = VIRTUAL_DISPLAY_ID, pkg = "com.taobao.taobao", observe = { emptyVdObs }, media = media)

        val check = port.checkScreen()
        assertEquals(ScreenState.BLANK, check.state)
        assertTrue(check.needsHuman)
        assertEquals("escaped_to_main", check.takeoverReason)
        assertTrue("cause should name main screen jump: ${check.cause}", check.cause?.contains("main screen", ignoreCase = true) == true)

        val backRes = port.back() as MikaActionResult.Failed
        assertEquals("escaped_to_main", backRes.reason)
        assertNotNull(backRes.hint)
        assertTrue(backRes.hint!!.contains("main screen", ignoreCase = true))
    }

    @Test
    fun virtualDisplayLostIsDiagnosedSpecifically() = runBlocking {
        // Red before: returned generic BLANK("no window") even after the virtual display vanished.
        val emptyVdObs = obs(displayId = VIRTUAL_DISPLAY_ID, windows = emptyList())
        val media = ScreenObservationMedia(
            displayId = VIRTUAL_DISPLAY_ID,
            targetPackage = "notion.id",
            displayExists = { false },
            sleep = { },
        )
        val port = newPort(displayId = VIRTUAL_DISPLAY_ID, pkg = "notion.id", observe = { emptyVdObs }, media = media)

        val check = port.checkScreen()
        assertEquals(ScreenState.CAPTURE_UNAVAILABLE, check.state)
        assertTrue(check.needsHuman)
        assertEquals("display_lost", check.takeoverReason)
        assertTrue("cause should mention disconnected display: ${check.cause}", check.cause?.contains("virtual display", ignoreCase = true) == true)

        val keyRes = port.pressKey(66) as MikaActionResult.Failed
        assertEquals("display_lost", keyRes.reason)
        assertNotNull(keyRes.hint)
    }

    @Test
    fun appProcessGoneOnEmptyVirtualDisplayIsDiagnosedSpecifically() = runBlocking {
        // Red before: returned generic BLANK("no window") without distinguishing closed/killed app from main-screen jump.
        val emptyVdObs = obs(displayId = VIRTUAL_DISPLAY_ID, windows = emptyList())
        val media = ScreenObservationMedia(
            displayId = VIRTUAL_DISPLAY_ID,
            targetPackage = "notion.id",
            displayExists = { true },
            mainScreenTopPackage = { "dev.pocketagent.appui" },
            sleep = { },
        )
        val port = newPort(displayId = VIRTUAL_DISPLAY_ID, pkg = "notion.id", observe = { emptyVdObs }, media = media)

        val check = port.checkScreen()
        assertEquals(ScreenState.BLANK, check.state)
        assertFalse(check.needsHuman)
        assertTrue("cause should mention closed/killed process: ${check.cause}", check.cause?.contains("process", ignoreCase = true) == true)

        val keyRes = port.pressKey(66) as MikaActionResult.Failed
        assertEquals("app_process_gone", keyRes.reason)
        assertNotNull(keyRes.hint)
        assertTrue(keyRes.hint!!.contains("phone_launch_app"))
    }

    @Test
    fun zeroNodesWithCaptureFailureReportsSpecificCaptureUnavailableAndSnapshotCaptureError() = runBlocking {
        // Red before: WeChat 0-node window with failed capture returned BLANK and snapshot.captureError was null.
        val zeroNodeObs = obs(
            displayId = VIRTUAL_DISPLAY_ID,
            windows = listOf(Window("com.tencent.mm", WindowType.APPLICATION, ownedByUs = false, windowId = 7, active = true)),
        )
        val media = ScreenObservationMedia(
            captureFrame = { null },
            displayId = VIRTUAL_DISPLAY_ID,
            targetPackage = "com.tencent.mm",
            displayExists = { true },
            captureRefusal = { "helper_error:ERROR frame-write SecurityException" },
            sleep = { },
        )
        val port = newPort(displayId = VIRTUAL_DISPLAY_ID, pkg = "com.tencent.mm", observe = { zeroNodeObs }, media = media)

        val check = port.checkScreen()
        assertEquals(ScreenState.CAPTURE_UNAVAILABLE, check.state)
        assertTrue(check.needsHuman)
        assertEquals(ScreenDiagnosis.DISPLAY_CAPTURE, check.takeoverReason)
        assertTrue("cause must include exact refusal: ${check.cause}", check.cause?.contains("helper_error:ERROR frame-write") == true)

        val snap = port.snapshot()
        assertEquals("helper_error:ERROR frame-write SecurityException", snap.captureError)
        assertNotNull(GateFailureMessages.hintFor("helper_error:ERROR frame-write SecurityException"))
    }

    @Test
    fun flagSecureScreenMarksSnapshotProtectedAndGivesActionableHint() = runBlocking {
        // Red before: GateScreenPort.render only set protected = obs.blockedApp, ignoring captureWasProtected().
        val secureObs = obs(
            displayId = VIRTUAL_DISPLAY_ID,
            windows = listOf(Window("com.example.bank", WindowType.APPLICATION, ownedByUs = false, windowId = 9, active = true)),
        )
        val media = ScreenObservationMedia(
            captureWasProtected = { true },
            displayId = VIRTUAL_DISPLAY_ID,
            targetPackage = "com.example.bank",
            sleep = { },
        )
        val port = newPort(displayId = VIRTUAL_DISPLAY_ID, pkg = "com.example.bank", observe = { secureObs }, media = media)

        val snap = port.snapshot()
        assertTrue("FLAG_SECURE must mark snapshot.protected", snap.protected)
        val check = port.checkScreen()
        assertEquals(ScreenState.PROTECTED, check.state)
        assertTrue(check.needsHuman)
        assertTrue("cause must name FLAG_SECURE: ${check.cause}", check.cause?.contains("FLAG_SECURE") == true)
        assertNotNull(GateFailureMessages.hintFor("screenshot_secure"))
    }

    // ---- helpers -------------------------------------------------------------------------

    private fun obs(displayId: Int, windows: List<Window>, blockedApp: Boolean = false): Observation = Observation(
        taskId = "t-frame",
        epoch = 1L,
        generation = 1L,
        capturedAt = 1_000L,
        windows = windows,
        elements = emptyList(),
        displayId = displayId,
        blockedApp = blockedApp,
    )

    private fun newPort(
        displayId: Int,
        pkg: String,
        observe: () -> Observation,
        media: ScreenObservationMedia,
    ): GateScreenPort {
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t-frame",
                ownPackage = "dev.pocketagent.m0c",
                targetPackage = pkg,
                epoch = 1L,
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
                ): InputPreparationResult = InputPreparationResult.Failed(ActionResult(ActionStatus.NOT_DISPATCHED, "noop"))

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, "noop")
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.CANCEL
            },
            clock = object : Clock {
                override fun now(): Long = 1_000L
            },
            store = object : JournalStore {
                override fun append(entry: JournalEntry) = Unit
                override fun readAll(): List<JournalEntry> = emptyList()
            },
        )
        return GateScreenPort(
            engine = engine,
            displayId = displayId,
            packageName = pkg,
            runId = "r-frame",
            clock = { 1_000L },
            observe = observe,
            latestStamp = { null },
            media = media,
        )
    }

    private companion object {
        const val VIRTUAL_DISPLAY_ID = 19
    }
}
