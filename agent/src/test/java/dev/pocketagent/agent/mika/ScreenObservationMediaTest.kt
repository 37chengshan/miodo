package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.uistate.ScreenState
import com.wangzan101.mika.core.visual.FrameGrid
import com.wangzan101.mika.core.visual.FrameTuning
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.AccessibilityEventHub
import dev.pocketagent.engine.AccessibilitySignal
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.m0c.display.OcrLine
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LANE OBS Item 3 (Gap #7): JVM unit tests for [ScreenObservationMedia], [AccessibilityEventHub],
 * [GateScreenPort] media/event overrides, and withholding [MikaRun.UNBACKED_PHONE_TOOLS].
 *
 * Red-before baseline:
 *  - `GateScreenPort.screenshotPng()` unconditionally returned `null`, `frameGrid()` returned `null`,
 *    `readVisibleText()` returned `null`, `checkScreen()` returned `null`, `isProtected()` returned `false`,
 *    `awaitChange()` slept the entire timeout and returned `false`, and `nextEvent()`/`watchEvents()` returned
 *    `null`/`emptyList()`.
 *  - `toolDispatcher` offered all 9 unbacked phone tools (`phone_gesture`, `phone_set_wheel`,
 *    `phone_system_command`, `phone_share_text`, `phone_set_alarm`, `phone_set_timer`, `phone_show_alarms`,
 *    `phone_add_calendar_event`, `phone_calendar_bulk_insert`) even though `GateScreenPort` could only fail them.
 */
class ScreenObservationMediaTest {

    @Test
    fun screenshotPngAndFrameGridReturnDataAndRefuseBlockedApps() = runBlocking {
        // Red before: GateScreenPort.screenshotPng() and frameGrid() always returned null, and isProtected() was false.
        val pngBytes = byteArrayOf(1, 2, 3, 4)
        val grid = FrameGrid(
            FrameTuning.GRID_COLS,
            FrameTuning.GRID_ROWS,
            IntArray(FrameTuning.GRID_COLS * FrameTuning.GRID_ROWS) { 180 },
        )
        var currentObs = normalObs()
        var secureFlag = false
        val media = ScreenObservationMedia(
            captureFrame = { if (secureFlag) null else CapturedScreenFrame(png = pngBytes, windowWidth = 1000, windowHeight = 2000) },
            captureWasProtected = { secureFlag },
            sampleGrid = { grid },
            sleep = { },
        )
        val port = newPort(observe = { currentObs }, media = media)

        assertArrayEquals(pngBytes, port.screenshotPng())
        assertEquals(grid, port.frameGrid())
        assertFalse(port.isProtected())

        // FLAG_SECURE reported by the service marks the screen protected.
        secureFlag = true
        assertTrue(port.isProtected())

        // Blocked apps must never leak pixels or grids even if captureFrame would otherwise return bytes.
        secureFlag = false
        currentObs = normalObs(blockedApp = true)
        assertNull(port.screenshotPng())
        assertNull(port.frameGrid())
        assertTrue(port.isProtected())
    }

    @Test
    fun readVisibleTextNormalizesOcrBoundsWithWindowOrigin() = runBlocking {
        // Red before: GateScreenPort.readVisibleText() inherited ScreenPort's default null.
        val media = ScreenObservationMedia(
            captureFrame = {
                CapturedScreenFrame(
                    png = byteArrayOf(9, 8, 7),
                    originX = 100,
                    originY = 200,
                    windowWidth = 800,
                    windowHeight = 1600,
                )
            },
            ocrRead = {
                listOf(
                    OcrLine(text = "  Wi-Fi  ", bounds = listOf(0, 0, 400, 100), confidence = 0.95f),
                    OcrLine(text = "   ", bounds = listOf(0, 0, 10, 10), confidence = 0.5f),
                )
            },
            displaySize = { 1000 to 2000 },
            sleep = { },
        )
        val port = newPort(observe = { normalObs() }, media = media)

        val lines = port.readVisibleText()
        assertNotNull(lines)
        assertEquals(1, lines!!.size)
        val line = lines.single()
        assertEquals("Wi-Fi", line.text)
        assertEquals(0.95f, line.confidence)
        // Origin (100,200) + box [0,0,400,100] -> [100,200,500,300] on 1000x2000 -> ~[100,100,500,150] in 0..999.
        assertEquals(100, line.bounds[0])
        assertEquals(100, line.bounds[1])
        assertEquals(500, line.bounds[2])
        assertEquals(150, line.bounds[3])
    }

    @Test
    fun checkScreenClassifiesNormalBlankPasswordPaymentProtectedAndBlackFrames() = runBlocking {
        // Red before: GateScreenPort.checkScreen() returned null so phone_diagnose lacked protected/human/black checks.
        var obs = normalObs()
        var secureFlag = false
        var blackFrame = false
        val darkGrid = FrameGrid(
            FrameTuning.GRID_COLS,
            FrameTuning.GRID_ROWS,
            IntArray(FrameTuning.GRID_COLS * FrameTuning.GRID_ROWS) { 0 },
        )
        val media = ScreenObservationMedia(
            captureFrame = { if (secureFlag) null else CapturedScreenFrame(png = byteArrayOf(1)) },
            captureWasProtected = { secureFlag },
            sampleGrid = { if (blackFrame) darkGrid else null },
            sleep = { },
        )
        val port = newPort(observe = { obs }, media = media)

        // 1. Normal readable screen
        val normal = port.checkScreen()
        assertEquals(ScreenState.NORMAL, normal.state)
        assertFalse(normal.needsHuman)

        // 2. Password field triggers NEEDS_HUMAN (login)
        obs = normalObs(
            elements = listOf(
                Element(
                    ref = "pwd",
                    role = ElementRole.EDIT_TEXT,
                    label = "Password",
                    value = null,
                    sensitive = true,
                    pkg = PKG,
                    windowId = 1,
                    bounds = Bounds(10, 10, 400, 100),
                    visible = true,
                    actionable = true,
                    sensitiveField = true,
                ),
            ),
        )
        val pwd = port.checkScreen()
        assertEquals(ScreenState.NEEDS_HUMAN, pwd.state)
        assertTrue(pwd.needsHuman)
        assertEquals("login", pwd.takeoverReason)

        // 3. Payment prompt triggers NEEDS_HUMAN (payment)
        obs = normalObs(
            elements = listOf(
                Element(
                    ref = "pay",
                    role = ElementRole.BUTTON,
                    label = "确认支付",
                    value = null,
                    sensitive = false,
                    pkg = PKG,
                    windowId = 1,
                    bounds = Bounds(10, 10, 400, 100),
                    visible = true,
                    actionable = true,
                ),
            ),
        )
        val payment = port.checkScreen()
        assertEquals(ScreenState.NEEDS_HUMAN, payment.state)
        assertTrue(payment.needsHuman)
        assertEquals("payment", payment.takeoverReason)

        // 4. Empty window with persistent black frames -> CAPTURE_UNAVAILABLE
        obs = normalObs(elements = emptyList())
        blackFrame = true
        val black = port.checkScreen()
        assertEquals(ScreenState.CAPTURE_UNAVAILABLE, black.state)
        assertTrue(black.needsHuman)

        // 5. No window at all -> BLANK
        blackFrame = false
        obs = normalObs(windows = emptyList(), elements = emptyList())
        val blank = port.checkScreen()
        assertEquals(ScreenState.BLANK, blank.state)
        assertFalse(blank.needsHuman)

        // 6. FLAG_SECURE -> PROTECTED
        secureFlag = true
        obs = normalObs()
        val protectedCheck = port.checkScreen()
        assertEquals(ScreenState.PROTECTED, protectedCheck.state)
        assertTrue(protectedCheck.needsHuman)
        assertEquals("protected", protectedCheck.takeoverReason)
    }

    @Test
    fun awaitChangeNextEventAndWatchEventsDeliverSignalsAndCleanUpSubscribers() = runBlocking {
        // Red before: awaitChange always slept and returned false; nextEvent/watchEvents returned null/empty.
        val hub = AccessibilityEventHub()
        val media = ScreenObservationMedia(eventHub = hub, sleep = { })
        val port = newPort(observe = { normalObs() }, media = media)

        // awaitChange wakes up when any signal is published
        val changeJob = async { port.awaitChange(timeoutMs = 2_000L) }
        delay(20L)
        assertEquals(1, hub.subscriberCount())
        hub.publish(
            AccessibilitySignal(
                kind = AccessibilityEventHub.KIND_CONTENT,
                type = "TYPE_WINDOW_CONTENT_CHANGED",
                packageName = PKG,
                text = "Loaded",
                atMs = 1L,
            ),
        )
        assertTrue(changeJob.await())
        assertEquals(0, hub.subscriberCount())

        // nextEvent filters by kind and packageName
        val nextJob = async {
            port.nextEvent(kind = AccessibilityEventHub.KIND_WINDOW, packageName = PKG, timeoutMs = 2_000L)
        }
        delay(20L)
        // Non-matching kind and non-matching package are ignored
        hub.publish(AccessibilitySignal(AccessibilityEventHub.KIND_CONTENT, "TYPE_VIEW_SCROLLED", PKG, "scroll", 2L))
        hub.publish(AccessibilitySignal(AccessibilityEventHub.KIND_WINDOW, "TYPE_WINDOW_STATE_CHANGED", "other.app", "Other", 3L))
        // Matching event resolves nextEvent
        hub.publish(AccessibilitySignal(AccessibilityEventHub.KIND_WINDOW, "TYPE_WINDOW_STATE_CHANGED", PKG, "Details", 4L))
        val ev = nextJob.await()
        assertNotNull(ev)
        assertEquals("TYPE_WINDOW_STATE_CHANGED", ev!!.type)
        assertEquals(PKG, ev.packageName)
        assertEquals("Details", ev.text)
        assertEquals(0, hub.subscriberCount())

        // watchEvents collects up to maxEvents and returns early once full
        val watchJob = async {
            port.watchEvents(
                kind = AccessibilityEventHub.KIND_NOTIFICATION,
                packageName = null,
                durationMs = 2_000L,
                maxEvents = 2,
            )
        }
        delay(20L)
        hub.publish(AccessibilitySignal(AccessibilityEventHub.KIND_NOTIFICATION, "TYPE_NOTIFICATION_STATE_CHANGED", "a.pkg", "N1", 5L))
        hub.publish(AccessibilitySignal(AccessibilityEventHub.KIND_NOTIFICATION, "TYPE_NOTIFICATION_STATE_CHANGED", "b.pkg", "N2", 6L))
        val watched = watchJob.await()
        assertEquals(2, watched.size)
        assertEquals("N1", watched[0].text)
        assertEquals("N2", watched[1].text)
        assertEquals(0, hub.subscriberCount())
    }

    @Test
    fun unbackedPhoneToolsAreWithheldWhileBackedToolsRemainOffered() {
        // Red before: toolDispatcher offered all 9 unbacked phone tools, letting the model call tools that always fail.
        val port = newPort(observe = { normalObs() }, media = ScreenObservationMedia())
        val dispatcher = toolDispatcher(
            screen = port,
            inlineScreen = MikaRun.DEFAULT_SPEED_FLAGS.inlineScreen,
            disabledTools = MikaRun.UNBACKED_PHONE_TOOLS,
        )
        val offeredNames = dispatcher.offeredNow(all = true).map { it.name }.toSet()

        // Every unbacked tool must be withheld
        for (tool in MikaRun.UNBACKED_PHONE_TOOLS) {
            assertFalse("unbacked tool $tool must not be offered", tool in offeredNames)
        }

        // Backed observation/action tools and CAP-2/CAP-3/G4 tools must stay offered
        val expectedBacked = listOf(
            "phone_observe",
            "phone_tap",
            "phone_type_text",
            "phone_clear_text",
            "phone_scroll",
            "phone_back",
            "phone_press_key",
            "phone_diagnose",
            "phone_query",
            "phone_find",
            "phone_extract",
            "phone_dialog",
            "phone_wait",
            "phone_event",
            "phone_gesture",
            "phone_app_after_task",
            "phone_list_apps",
            "phone_launch_app",
        )
        for (tool in expectedBacked) {
            assertTrue("backed tool $tool must remain offered", tool in offeredNames)
        }
    }

    // ---- helpers -------------------------------------------------------------------------

    private fun normalObs(
        windows: List<Window> = listOf(Window(PKG, WindowType.APPLICATION, ownedByUs = false, windowId = 1)),
        elements: List<Element> = listOf(
            Element(
                ref = "btn",
                role = ElementRole.BUTTON,
                label = "Settings",
                value = null,
                sensitive = false,
                pkg = PKG,
                windowId = 1,
                bounds = Bounds(0, 0, 500, 120),
                visible = true,
                actionable = true,
            ),
        ),
        blockedApp: Boolean = false,
    ): Observation = Observation(
        taskId = "t1",
        epoch = 1L,
        generation = 1L,
        capturedAt = 1_000L,
        windows = windows,
        elements = elements,
        displayId = MAIN_DISPLAY_ID,
        blockedApp = blockedApp,
    )

    private fun newPort(
        observe: () -> Observation,
        media: ScreenObservationMedia,
    ): GateScreenPort {
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t1",
                ownPackage = "dev.pocketagent.m0c",
                targetPackage = PKG,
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
                override fun append(event: JournalEvent) = Unit
                override fun readAll(): List<JournalEvent> = emptyList()
            },
        )
        return GateScreenPort(
            engine = engine,
            displayId = MAIN_DISPLAY_ID,
            packageName = PKG,
            runId = "r1",
            clock = { 1_000L },
            observe = observe,
            latestStamp = { null },
            media = media,
        )
    }

    private companion object {
        const val PKG = "com.example.app"
    }
}
