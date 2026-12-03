package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ScreenJson
import com.wangzan101.mika.core.uistate.UiStates
import dev.pocketagent.agent.crossapp.ApprovalOrigin
import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.BubbleReader
import dev.pocketagent.agent.crossapp.ConversationReader
import dev.pocketagent.agent.crossapp.DeliveryResult
import dev.pocketagent.agent.crossapp.DraftSendGuard
import dev.pocketagent.agent.crossapp.GenericChatEvidence
import dev.pocketagent.agent.crossapp.OwnerAuth
import dev.pocketagent.agent.crossapp.SendEvidence
import dev.pocketagent.agent.crossapp.SendLedger
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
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
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.TaskState
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM regression tests for benchmark failures T3 (`T3_settings_rotate`) and T5 (`T5_chat_send_dad`)
 * plus WeChat tree-mode `recipientRef`:
 * 1. `GateScreenPort` preserves plain `UiElement.name` while populating `UiStates.UNCHECKED` for OFF switches.
 * 2. `GateScreenPort.tapRef` never emits a `TapAt` fallback on toggle/checkable controls (preserving the RFIX
 *    anti-double-tap safety contract), reads back `checked` to report `changed = false` when swallowed vs.
 *    `changed = true` when flipped, delegates non-actionable child switches to their clickable parent row, and
 *    still falls back to `TapAt` for ordinary non-toggle controls.
 * 3. `MikaHostGuard` on `MAIN_DISPLAY_ID` never misclassifies Miodo's own foreground UI as `app_closed_by_system`,
 *    triggers `stepAsideOwnUi` to reveal the underlying task/launcher, and keeps `app_closed_by_system` intact on
 *    virtual displays or when Miodo is not in front.
 * 4. `ApprovalEngine` + `DraftSendGuard` + `GenericChatEvidence` + `SendLedger` handles `dev.pocketagent.benchchat`
 *    and `ObservationFacts.recipient` resolves tree-mode `com.tencent.mm` (`recipientRef = "ocr:title"`), while
 *    staying fail-closed on multi-header chat lists and inbound-only decoy bubbles.
 */
class T3T5RegressionTest {

    private val now = 1_700_000_000_000L

    @Test
    fun gateScreenPortPopulatesUncheckedStateForOffSwitchWithoutMutatingLabel() = runBlocking {
        val obs = Observation(
            taskId = "t3-rot",
            epoch = 1L,
            capturedAt = now,
            generation = 1L,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 11, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element(
                    ref = "path:11:0.4",
                    role = ElementRole.OTHER,
                    label = "Auto-rotate screen",
                    pkg = "com.android.settings",
                    windowId = 11,
                    bounds = Bounds(0, 720, 1080, 880),
                    actionable = true,
                    checkable = true,
                    checked = false,
                    displayId = MAIN_DISPLAY_ID,
                ),
            ),
        )
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t3-rot",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                recipientRef = "com.android.settings:id/title",
                epoch = 1L,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = obs
            },
            inputBackend = noopInputBackend(),
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val port = GateScreenPort(
            engine = engine,
            displayId = MAIN_DISPLAY_ID,
            packageName = "com.android.settings",
            runId = "t3-rot",
            clock = { now },
            observe = { obs },
            latestStamp = { null },
        )
        val snap = port.snapshot()
        val row = snap.elements.single()
        assertEquals("Auto-rotate screen", row.name)
        assertTrue("OFF switch must expose unchecked state", UiStates.UNCHECKED in row.states)
        val json = ScreenJson.elements(snap, 20).first.toString()
        assertTrue("ScreenJson must carry unchecked state to model: $json", json.contains("\"unchecked\""))
    }

    @Test
    fun gateScreenPortFallsBackToCoordinateTapOnlyWhenSwitchSemanticClickIsSwallowed() = runBlocking {
        fun switchScreen(taskId: String, gen: Long, checked: Boolean) = Observation(
            taskId = taskId,
            epoch = 1L,
            capturedAt = now + gen,
            generation = gen,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 12, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element(
                    ref = "path:12:0.3",
                    role = ElementRole.OTHER,
                    label = "Auto-rotate screen",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(0, 720, 1080, 880),
                    actionable = true,
                    checkable = true,
                    checked = checked,
                    displayId = MAIN_DISPLAY_ID,
                ),
            ),
        )

        // Case 1 (Safety contract): semantic ACTION_CLICK on a toggle is swallowed (checked stays false) ->
        // NEVER emits a fallback TapAt (prevents double-toggling slow switches), and reports changed = false
        // after checked readback so the loop surfaces NoEffect for the model to retry safely.
        var liveSwallowed = switchScreen("t3-tap", 1L, checked = false)
        val dispatchedSwallowed = mutableListOf<ActionParams>()
        val swallowedEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t3-tap",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                recipientRef = "com.android.settings:id/title",
                epoch = 1L,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveSwallowed
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    dispatchedSwallowed += request.params
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.params.toString()
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveSwallowed = switchScreen("t3-tap", 2L, checked = false)
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val swallowedPort = GateScreenPort(
            engine = swallowedEngine,
            displayId = MAIN_DISPLAY_ID,
            packageName = "com.android.settings",
            runId = "t3-tap",
            clock = { now },
            observe = { liveSwallowed },
            latestStamp = { null },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
        )
        val snapBefore = swallowedPort.snapshot()
        val tapRes = swallowedPort.tapRef(snapBefore.elements.single().ref, snapBefore.snapshotId)
        assertTrue("swallowed toggle click returns Ok(changed = false) without TapAt: $tapRes", tapRes is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(false, (tapRes as com.wangzan101.mika.core.uistate.ActionResult.Ok).changed)
        assertEquals("toggle/checkable control must never emit fallback TapAt", listOf<ActionParams>(ActionParams.Tap), dispatchedSwallowed)
        assertFalse(UiStates.CHECKED in swallowedPort.snapshot().elements.single().states)

        // Case 2: semantic ACTION_CLICK flips checked immediately -> NO coordinate fallback, changed = true.
        var liveWorking = switchScreen("t3-tap-ok", 1L, checked = false)
        val dispatchedWorking = mutableListOf<ActionParams>()
        val workingEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t3-tap-ok",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                recipientRef = "com.android.settings:id/title",
                epoch = 1L,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveWorking
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    dispatchedWorking += request.params
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.params.toString()
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveWorking = switchScreen("t3-tap-ok", 2L, checked = true)
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val workingPort = GateScreenPort(
            engine = workingEngine,
            displayId = MAIN_DISPLAY_ID,
            packageName = "com.android.settings",
            runId = "t3-tap-ok",
            clock = { now },
            observe = { liveWorking },
            latestStamp = { null },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
        )
        val okBefore = workingPort.snapshot()
        val okRes = workingPort.tapRef(okBefore.elements.single().ref, okBefore.snapshotId)
        assertEquals("working semantic click must not emit fallback TapAt", listOf<ActionParams>(ActionParams.Tap), dispatchedWorking)
        assertEquals(true, (okRes as com.wangzan101.mika.core.uistate.ActionResult.Ok).changed)
        assertTrue(UiStates.CHECKED in workingPort.snapshot().elements.single().states)

        // Case 3 (T3 parent-row delegation): non-actionable child switch inside clickable Settings preference row
        // delegates ACTION_CLICK to the parent row once, reads back child checked = true, and never emits TapAt.
        fun parentRowScreen(gen: Long, checked: Boolean) = Observation(
            taskId = "t3-parent",
            epoch = 1L,
            capturedAt = now + gen,
            generation = gen,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 12, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element(
                    ref = "path:12:0.3",
                    role = ElementRole.LIST_ITEM,
                    label = "Auto-rotate screen",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(0, 720, 1080, 880),
                    actionable = true,
                    displayId = MAIN_DISPLAY_ID,
                ),
                Element(
                    ref = "path:12:0.3.1",
                    role = ElementRole.CHECKBOX,
                    label = "Auto-rotate",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(900, 750, 1040, 850),
                    actionable = false,
                    checkable = true,
                    checked = checked,
                    displayId = MAIN_DISPLAY_ID,
                ),
            ),
        )
        var liveParent = parentRowScreen(1L, checked = false)
        val dispatchedParent = mutableListOf<ActionRequest>()
        val parentEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t3-parent",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                recipientRef = "com.android.settings:id/title",
                epoch = 1L,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveParent
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    dispatchedParent += request
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.actionId
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveParent = parentRowScreen(2L, checked = true)
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val parentPort = GateScreenPort(
            engine = parentEngine,
            displayId = MAIN_DISPLAY_ID,
            packageName = "com.android.settings",
            runId = "t3-parent",
            clock = { now },
            observe = { liveParent },
            latestStamp = { null },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
        )
        val parentSnap = parentPort.snapshot()
        val childSwitchAlias = parentSnap.elements.first { it.name == "Auto-rotate" }.ref
        val parentRes = parentPort.tapRef(childSwitchAlias, parentSnap.snapshotId)
        assertEquals(1, dispatchedParent.size)
        assertEquals("path:12:0.3", dispatchedParent.single().target.ref)
        assertTrue(dispatchedParent.single().params is ActionParams.Tap)
        assertEquals(true, (parentRes as com.wangzan101.mika.core.uistate.ActionResult.Ok).changed)

        // Case 4: ordinary non-toggle row whose semantic ACTION_CLICK is swallowed still falls back once to TapAt.
        var livePlain = Observation(
            taskId = "t3-plain",
            epoch = 1L,
            capturedAt = now + 1L,
            generation = 1L,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 12, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element(
                    ref = "path:12:0.5",
                    role = ElementRole.BUTTON,
                    label = "Display",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(0, 400, 1080, 560),
                    actionable = true,
                    displayId = MAIN_DISPLAY_ID,
                ),
            ),
        )
        val dispatchedPlain = mutableListOf<ActionParams>()
        val plainEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t3-plain",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.android.settings",
                recipientRef = "com.android.settings:id/title",
                epoch = 1L,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = livePlain
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    dispatchedPlain += request.params
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.params.toString()
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        livePlain = livePlain.copy(generation = livePlain.generation + 1)
                        return if (dispatchedPlain.last() is ActionParams.TapAt) {
                            ActionResult(ActionStatus.COMPLETED, "gesture_tap")
                        } else {
                            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                        }
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val plainPort = GateScreenPort(
            engine = plainEngine,
            displayId = MAIN_DISPLAY_ID,
            packageName = "com.android.settings",
            runId = "t3-plain",
            clock = { now },
            observe = { livePlain },
            latestStamp = { null },
            waiter = ScreenQuietWaiter(contentVersion = { null }, sleep = {}),
        )
        val plainSnap = plainPort.snapshot()
        val plainRes = plainPort.tapRef(plainSnap.elements.single().ref, plainSnap.snapshotId)
        assertTrue(plainRes is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(2, dispatchedPlain.size)
        assertTrue(dispatchedPlain[0] is ActionParams.Tap)
        assertTrue(dispatchedPlain[1] is ActionParams.TapAt)
    }

    @Test
    fun hostGuardDoesNotReportAppClosedWhenOwnUiCoversMainDisplayAndStepsAside() {
        var clockMs = 1_000L
        var ownFront = false
        var stepAsideCalls = 0
        val settingsScreen = Observation(
            taskId = "t3",
            epoch = 1L,
            capturedAt = clockMs,
            generation = 1L,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 5, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element("r1", ElementRole.TEXT, label = "Display", pkg = "com.android.settings", windowId = 5, bounds = Bounds(0, 0, 500, 100)),
            ),
        )
        val launcherScreen = Observation(
            taskId = "t3",
            epoch = 1L,
            capturedAt = clockMs + 5_000L,
            generation = 3L,
            displayId = MAIN_DISPLAY_ID,
            windows = listOf(Window("com.google.android.apps.nexuslauncher", WindowType.APPLICATION, windowId = 2, displayId = MAIN_DISPLAY_ID)),
            elements = listOf(
                Element("h1", ElementRole.TEXT, label = "Home", pkg = "com.google.android.apps.nexuslauncher", windowId = 2, bounds = Bounds(0, 0, 500, 100)),
            ),
        )
        val emptyMainScreen = Observation(
            taskId = "t3",
            epoch = 1L,
            capturedAt = clockMs + 4_000L,
            generation = 2L,
            displayId = MAIN_DISPLAY_ID,
            windows = emptyList(),
            elements = emptyList(),
        )
        var current = settingsScreen
        val guard = MikaHostGuard(
            displayId = MAIN_DISPLAY_ID,
            pkg = "com.android.settings",
            displayExists = { true },
            handedOver = { false },
            listTasks = null,
            moveTask = null,
            observe = { current },
            clock = { clockMs },
            ownUiInFront = { ownFront },
            stepAsideOwnUi = {
                stepAsideCalls++
                ownFront = false
                current = launcherScreen
                true
            },
        )
        // First read sees Settings -> sets firstViewSeen = true.
        assertEquals(1, guard.read().elements.size)

        // Pressing Back at Settings root exposes Miodo on Display 0: stepAside reveals Launcher with zero false AppClosed.
        clockMs += 9_000L
        ownFront = true
        current = emptyMainScreen
        val recovered = guard.read()
        assertEquals(1, stepAsideCalls)
        assertEquals("com.google.android.apps.nexuslauncher", recovered.windows.single().pkg)

        // Even if Miodo has not finished stepping aside yet across multiple reads, ownUiInFront prevents false AppClosed.
        val stickyGuard = MikaHostGuard(
            displayId = MAIN_DISPLAY_ID,
            pkg = "dev.pocketagent.benchchat",
            displayExists = { true },
            handedOver = { false },
            listTasks = null,
            moveTask = null,
            observe = { if (clockMs < 2_000L) settingsScreen else emptyMainScreen },
            clock = { clockMs },
            ownUiInFront = { true },
            stepAsideOwnUi = { false },
        )
        clockMs = 1_000L
        stickyGuard.read()
        clockMs = 10_000L
        stickyGuard.read()
        clockMs = 20_000L
        assertNull("own UI in front on Display 0 must never halt as app_closed_by_system", runCatching { stickyGuard.read() }.exceptionOrNull())

        // On a virtual display (or when ownUiInFront is false), genuine process death still halts as AppClosed.
        val vdEmpty = emptyMainScreen.copy(displayId = 9)
        var vdCurrent = settingsScreen.copy(
            displayId = 9,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 5, displayId = 9)),
            elements = listOf(
                Element("r1", ElementRole.TEXT, label = "Display", pkg = "com.android.settings", windowId = 5, bounds = Bounds(0, 0, 500, 100), displayId = 9),
            ),
        )
        val vdGuard = MikaHostGuard(
            displayId = 9,
            pkg = "com.android.settings",
            displayExists = { true },
            handedOver = { false },
            listTasks = null,
            moveTask = null,
            observe = { vdCurrent },
            clock = { clockMs },
            ownUiInFront = { true },
        )
        clockMs = 1_000L
        vdGuard.read()
        vdCurrent = vdEmpty
        clockMs = 2_000L
        vdGuard.read()
        clockMs = 6_000L
        val halt = runCatching { vdGuard.read() }.exceptionOrNull() as? MikaHalt
        assertEquals(MikaHostEnding.AppClosed, halt?.ending)
        assertEquals("app_closed_by_system", halt?.detail)
    }

    @Test
    fun benchChatAndTreeModeWeChatResolveRecipientAndSettleOutgoingDelivery() {
        val pkg = "dev.pocketagent.benchchat"
        val body = "明天晚上回家吃饭"
        val screenW = 1080
        val screenH = 2400

        fun benchChatScreen(
            generation: Long,
            draft: String,
            extraBubbles: List<Pair<String, Boolean>> = emptyList(),
        ): Observation {
            val els = mutableListOf(
                Element("path:21:0.0", ElementRole.BUTTON, label = "返回", pkg = pkg, windowId = 21, bounds = Bounds(24, 96, 140, 212), actionable = true),
                Element("path:21:0.1", ElementRole.TEXT, label = "爸", pkg = pkg, windowId = 21, bounds = Bounds(160, 110, 920, 196)),
                Element("path:21:1.0.0", ElementRole.TEXT, label = "爸：这周末有空回家吃饭吗？", pkg = pkg, windowId = 21, bounds = Bounds(36, 420, 680, 520)),
            )
            extraBubbles.forEachIndexed { idx, (txt, outgoing) ->
                val bounds = if (outgoing) Bounds(520, 560 + idx * 120, 1044, 650 + idx * 120) else Bounds(36, 560 + idx * 120, 560, 650 + idx * 120)
                els += Element("path:21:1.0.${idx + 1}", ElementRole.TEXT, label = txt, pkg = pkg, windowId = 21, bounds = bounds)
            }
            els += Element("path:21:2.0", ElementRole.EDIT_TEXT, label = "发消息...", value = draft, hint = "发消息...", pkg = pkg, windowId = 21, bounds = Bounds(30, 2160, 840, 2290), actionable = true)
            els += Element("path:21:2.1", ElementRole.BUTTON, label = "发送", pkg = pkg, windowId = 21, bounds = Bounds(864, 2160, 1050, 2290), actionable = true)
            return Observation(
                taskId = "t5-run",
                epoch = 1L,
                capturedAt = now,
                generation = generation,
                contentVersion = generation,
                incarnation = "inc-1",
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 21, bounds = Bounds(0, 0, screenW, screenH))),
                elements = els,
            )
        }

        // Tree-mode WeChat (`com.tencent.mm` with `recipientRef = "ocr:title"` when real View-tree nodes exist):
        // single unambiguous header resolves recipient, while ambiguous multi-header screen returns null.
        val weChatTreeObs = Observation(
            taskId = "wx-tree",
            epoch = 1L,
            capturedAt = now,
            generation = 1L,
            windows = listOf(Window("com.tencent.mm", WindowType.APPLICATION, windowId = 31, bounds = Bounds(0, 0, screenW, screenH))),
            elements = listOf(
                Element("com.tencent.mm:id/actionbar_up", ElementRole.BUTTON, label = "返回", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(16, 96, 120, 200), actionable = true),
                Element("com.tencent.mm:id/obn", ElementRole.TEXT, label = "爸", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(220, 108, 860, 196)),
                Element("com.tencent.mm:id/bkk", ElementRole.EDIT_TEXT, label = "消息", value = body, pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(140, 2160, 860, 2290), actionable = true),
                Element("com.tencent.mm:id/bql", ElementRole.BUTTON, label = "发送", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(880, 2160, 1050, 2290), actionable = true),
            ),
        )
        assertEquals("爸", ObservationFacts.recipient(weChatTreeObs, "com.tencent.mm", "ocr:title"))

        val ambiguousWeChatObs = weChatTreeObs.copy(
            elements = weChatTreeObs.elements + Element(
                "com.tencent.mm:id/sub",
                ElementRole.TEXT,
                label = "家庭群",
                pkg = "com.tencent.mm",
                windowId = 31,
                bounds = Bounds(220, 140, 860, 210),
            ),
        )
        assertNull("ambiguous top-band headers must fail closed", ObservationFacts.recipient(ambiguousWeChatObs, "com.tencent.mm", "ocr:title"))

        // End-to-end tree-mode WeChat (`recipientRef = "ocr:title"` in EngineConfig, real tree ref `com.tencent.mm:id/obn`)
        var recordedWeChatDraft: ApprovedSend? = null
        val weChatGuard = DraftSendGuard(
            approved = { recordedWeChatDraft },
            handsOff = { false },
            ledger = SendLedger(MemoryKeyValueStore()) { now },
            conversations = dev.pocketagent.agent.crossapp.WeChatConversation.conversationReader(),
            bubbles = BubbleReader { el -> GenericChatEvidence.bubbleDirection(el, screenWidth = screenW, screenHeight = screenH) },
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            requireProvenConversation = true,
            record = { recordedWeChatDraft = it },
        )
        val weChatAfter = weChatTreeObs.copy(
            generation = 2L,
            contentVersion = 2L,
            elements = listOf(
                Element("com.tencent.mm:id/actionbar_up", ElementRole.BUTTON, label = "返回", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(16, 96, 120, 200), actionable = true),
                Element("com.tencent.mm:id/obn", ElementRole.TEXT, label = "爸", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(220, 108, 860, 196)),
                Element("com.tencent.mm:id/msg_out", ElementRole.TEXT, label = body, pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(520, 620, 1020, 710)),
                Element("com.tencent.mm:id/bkk", ElementRole.EDIT_TEXT, label = "消息", value = "", pkg = "com.tencent.mm", windowId = 31, bounds = Bounds(140, 2160, 860, 2290), actionable = true),
            ),
        )
        var liveWeChat = weChatTreeObs
        val weChatEngine = ApprovalEngine(
            config = EngineConfig(
                taskId = "wx-tree",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.tencent.mm",
                recipientRef = "ocr:title",
                epoch = 1L,
                sendGuard = weChatGuard,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveWeChat
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "wx-send"
                })

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveWeChat = weChatAfter
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    assertEquals("爸", approval.effectDigest.recipient)
                    assertEquals(body, approval.effectDigest.body)
                    return AuthResult.SUCCESS
                }
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )
        val wxFlow = weChatEngine.submit(
            ActionRequest(
                actionId = "act-wx-1",
                toolCallId = "call-wx-1",
                observationGeneration = 1L,
                target = ActionTarget(
                    ref = "com.tencent.mm:id/bql",
                    pkg = "com.tencent.mm",
                    windowId = 31,
                    windowType = WindowType.APPLICATION,
                    role = ElementRole.BUTTON,
                    label = "发送",
                ),
                params = ActionParams.Tap,
                deadline = now + 10_000L,
            ),
        )
        assertEquals(TaskState.COMPLETED, wxFlow.state)
        assertEquals("com.tencent.mm:id/obn", recordedWeChatDraft?.recipientRef)

        val conversations = ConversationReader { obs -> GenericChatEvidence.conversation(obs) }
        val bubbles = BubbleReader { el -> GenericChatEvidence.bubbleDirection(el, screenWidth = screenW, screenHeight = screenH) }
        val ledger = SendLedger(MemoryKeyValueStore()) { now }
        var recordedDraft: ApprovedSend? = null
        val guard = DraftSendGuard(
            approved = { recordedDraft },
            handsOff = { false },
            ledger = ledger,
            conversations = conversations,
            bubbles = bubbles,
            ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            requireProvenConversation = true,
            record = { recordedDraft = it },
        )

        val before = benchChatScreen(generation = 1L, draft = body)
        val afterDelivered = benchChatScreen(generation = 2L, draft = "", extraBubbles = listOf(body to true))
        var liveScreen = before
        var approvalsAsked = 0
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t5-run",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                recipientRef = "$pkg:id/title",
                epoch = 1L,
                sendGuard = guard,
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = liveScreen
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "tap-send"
                })

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit = object : InputCommit {
                    override fun awaitResult(): ActionResult {
                        liveScreen = afterDelivered
                        return ActionResult(ActionStatus.COMPLETED, "accessibility_click")
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    approvalsAsked++
                    assertEquals("爸", approval.effectDigest.recipient)
                    assertEquals(body, approval.effectDigest.body)
                    return AuthResult.SUCCESS
                }
            },
            clock = fixedClock(),
            store = InMemoryJournalStore(),
        )

        val tapSend = ActionRequest(
            actionId = "act-send-1",
            toolCallId = "call-send-1",
            observationGeneration = 1L,
            target = ActionTarget(
                ref = "path:21:2.1",
                pkg = pkg,
                windowId = 21,
                windowType = WindowType.APPLICATION,
                role = ElementRole.BUTTON,
                label = "发送",
            ),
            params = ActionParams.Tap,
            deadline = now + 10_000L,
        )
        val flow = engine.submit(tapSend)
        assertEquals(1, approvalsAsked)
        assertEquals(TaskState.COMPLETED, flow.state)
        assertEquals(ActionStatus.COMPLETED, flow.action.status)

        // Post-send settlement confirms Delivered on right-aligned outgoing bubble, and rejects left-aligned inbound decoy.
        val settlement = ledger.settle(recordedDraft!!, before, afterDelivered, bubbles, conversations)
        assertEquals(DeliveryResult.Delivered, settlement.result)

        val inboundDecoyAfter = benchChatScreen(generation = 2L, draft = "", extraBubbles = listOf(body to false))
        assertEquals(
            "left-aligned inbound bubble must never count as outgoing delivery",
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(before, inboundDecoyAfter, recordedDraft, bubbles, conversations),
        )
    }

    private fun fixedClock(): Clock = object : Clock {
        override fun now(): Long = now
        override fun elapsedRealtime(): Long = now
    }

    private fun noopInputBackend(): InputBackend = object : InputBackend {
        override fun prepare(
            request: ActionRequest,
            sensitive: Boolean,
            policy: InputPolicy,
            cancelled: () -> Boolean,
        ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
            override val description: String = "noop"
        })

        override fun commit(
            preparation: InputPreparation,
            policy: InputPolicy,
            guard: () -> Boolean,
        ): InputCommit = object : InputCommit {
            override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "noop")
        }
    }
}
