package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import com.wangzan101.mika.core.uistate.ScreenState
import dev.pocketagent.contracts.ActionKind
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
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
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.kind
import dev.pocketagent.engine.AccessibilityEventHub
import dev.pocketagent.engine.AccessibilitySignal
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.ContentVersionTracker
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * LANE RFIX JVM unit tests covering every fix from REVIEW-VIVO-INT.md + GateFailureMessages tool-name audit.
 * Every test documents its red-before failure mode.
 */
class RfixReviewFindingsTest {

    private val vd = 7
    private val pkg = "com.example.shop"
    private val winId = 101

    private inner class World(
        var current: Observation,
        var onCommit: (ActionRequest, World) -> ActionResult = { _, w ->
            w.current = w.current.copy(
                generation = w.current.generation + 1,
                contentVersion = w.current.contentVersion + 1,
                capturedAt = w.wall,
            )
            ActionResult(ActionStatus.COMPLETED, "test")
        },
    ) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val prepared = mutableListOf<ActionRequest>()

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t-rfix",
                recipientRef = "$pkg:id/recipient",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = current
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    prepared += request
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.actionId
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit {
                    val req = prepared.last()
                    return object : InputCommit {
                        override fun awaitResult(): ActionResult = onCommit(req, this@World)
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
    }

    private fun obs(
        elements: List<Element>,
        generation: Long = 1L,
        windowId: Int = winId,
        displayId: Int = vd,
        blockedApp: Boolean = false,
    ): Observation = Observation(
        taskId = "t-rfix",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = generation,
        displayId = displayId,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = windowId, displayId = displayId)),
        elements = elements,
        blockedApp = blockedApp,
    )

    private fun el(
        ref: String,
        label: String?,
        bounds: Bounds = Bounds(100, 400, 900, 560),
        actionable: Boolean = true,
        role: ElementRole = ElementRole.BUTTON,
        checked: Boolean? = null,
        selected: Boolean = false,
        scrollable: Boolean = false,
    ): Element = Element(
        ref = ref,
        role = role,
        label = label,
        value = null,
        pkg = pkg,
        windowId = winId,
        bounds = bounds,
        actionable = actionable,
        scrollable = scrollable,
        checked = checked,
        selected = selected,
        displayId = vd,
    )

    // ---- P0 #1: sticky PROTECTED ------------------------------------------------------------

    @Test
    fun stickyProtectedClearsWhenFreshCaptureSucceedsOrWindowChanges() = runBlocking {
        // Red before: ScreenObservationMedia.checkScreen() and isProtected() short-circuited on the previous
        // capture's `captureWasProtected()` without trying a fresh capture or scoping to (displayId, windowId),
        // permanently latching PROTECTED on normal screens after any transient FLAG_SECURE window.
        var lastRefusalDisplay = vd
        var lastRefusalWindow: Int? = 200
        var lastRefusalReason = "screenshot_secure"
        var freshCaptureSucceeds = false

        val media = ScreenObservationMedia(
            displayId = vd,
            captureFrame = {
                if (freshCaptureSucceeds) {
                    lastRefusalReason = "none"
                    CapturedScreenFrame(png = byteArrayOf(1, 2, 3), windowWidth = 1080, windowHeight = 2400)
                } else {
                    lastRefusalReason = "screenshot_secure"
                    null
                }
            },
            captureWasProtectedFor = { dId, wId ->
                lastRefusalReason == "screenshot_secure" &&
                    lastRefusalDisplay == dId &&
                    (wId == null || lastRefusalWindow == null || lastRefusalWindow == wId)
            },
            sleep = { },
        )

        val secureWinObs = obs(listOf(el("btn", "输入密码")), windowId = 200)
        // On the secure window while capture fails -> PROTECTED.
        assertTrue(media.isProtected(secureWinObs))
        assertEquals(ScreenState.PROTECTED, media.checkScreen(secureWinObs).state)

        // Moving to a different normal window (windowId = 201) on the same display must NOT inherit PROTECTED.
        val normalWinObs = obs(listOf(el("btn", "首页")), windowId = 201)
        assertFalse(media.isProtectedCached(normalWinObs))
        assertFalse(media.isProtected(normalWinObs))
        assertEquals(ScreenState.NORMAL, media.checkScreen(normalWinObs).state)

        // Even on the SAME windowId (200), once FLAG_SECURE is dismissed and a fresh capture succeeds,
        // both isProtected() and checkScreen() must try a fresh capture and recover to NORMAL.
        lastRefusalReason = "screenshot_secure"
        freshCaptureSucceeds = true
        assertFalse("fresh capture succeeded, must not stay stuck PROTECTED", media.isProtected(secureWinObs))
        lastRefusalReason = "screenshot_secure"
        val check = media.checkScreen(secureWinObs)
        assertEquals("checkScreen must try fresh capture before reporting PROTECTED", ScreenState.NORMAL, check.state)
        assertFalse(check.needsHuman)
    }

    // ---- P0 #2: tapRef double-tap prevention (加购 / 点赞 / 开关) ----------------------------

    @Test
    fun tapRefNeverDoubleTapsToggleOrCheckableOrSelectedControl() = runBlocking {
        // Red before: tapRef fired a second TapAt fallback whenever ACTION_CLICK left screenSignature unchanged,
        // toggling a switch/checkbox ("开关") right back off.
        val screen = obs(
            listOf(
                el("path:101:0.1", "开关", role = ElementRole.CHECKBOX, checked = false),
                el("path:101:0.2", "点赞", role = ElementRole.BUTTON, selected = true),
            ),
        )
        val w = World(screen) { _, world ->
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-toggle",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
            waiter = ScreenQuietWaiter(contentVersion = { null }),
        )
        val snap = port.snapshot()

        val switchAlias = snap.elements.first { it.name == "开关" }.ref
        val likeAlias = snap.elements.first { it.name == "点赞" }.ref

        val r1 = port.tapRef(switchAlias, snap.snapshotId)
        assertTrue(r1 is MikaActionResult.Ok)
        assertEquals("toggle/checkable control must never trigger TapAt fallback", 1, w.prepared.size)
        assertEquals(ActionKind.TAP, w.prepared.single().params.kind)

        val r2 = port.tapRef(likeAlias, snap.snapshotId)
        assertTrue(r2 is MikaActionResult.Ok)
        assertEquals("selected control must never trigger TapAt fallback", 2, w.prepared.size)
        assertEquals(ActionKind.TAP, w.prepared[1].params.kind)
    }

    @Test
    fun tapRefWaitsForSettleAndSkipsFallbackWhenAddToCartUpdatesAsync() = runBlocking {
        // Red before: tapRef called observe() immediately after ACTION_CLICK with no settle wait, so an async
        // "加购" button that updated its label ("已加购") ~100ms later got double-tapped by TapAt.
        val screen = obs(listOf(el("path:101:0.1", "加购")))
        var now = 0L
        var version = 1L
        val w = World(screen) { _, world ->
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val waiter = ScreenQuietWaiter(
            contentVersion = { version },
            quietMs = 150L,
            pollMs = 50L,
            nowMs = { now },
            sleep = { ms ->
                now += ms
                if (now >= 100L && w.current.elements.single().label == "加购") {
                    version += 1L
                    w.current = obs(listOf(el("path:101:0.1", "已加购")), generation = w.current.generation + 1)
                }
            },
        )
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-cart",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
            waiter = waiter,
        )
        val snap = port.snapshot()
        val cartAlias = snap.elements.first { it.name == "加购" }.ref

        val res = port.tapRef(cartAlias, snap.snapshotId)

        assertTrue(res is MikaActionResult.Ok)
        assertEquals("async '加购' updated during settle must not double-tap", 1, w.prepared.size)
        assertEquals(ActionKind.TAP, w.prepared.single().params.kind)
    }

    // ---- P1 #4: per-display event & contentVersion isolation --------------------------------

    @Test
    fun eventsAndContentVersionAreIsolatedPerDisplay() = runBlocking {
        // Red before: AccessibilityEventHub had no displayId filter and ContentVersionTracker only tracked one
        // global counter, so main-screen activity reset virtual-display waitStable and leaked main-screen text.
        val tracker = ContentVersionTracker()
        var now = 0L
        val waiter = ScreenQuietWaiter(
            contentVersion = { tracker.currentForDisplay(vd) },
            quietMs = 200L,
            pollMs = 50L,
            nowMs = { now },
            sleep = { ms ->
                now += ms
                // Main display (0) keeps firing events on every tick; virtual display (7) is quiet.
                tracker.onReceivedEvent("TYPE_VIEW_SCROLLED", "com.tencent.mm", windowKnown = true, displayId = MAIN_DISPLAY_ID)
            },
        )
        assertTrue(
            "main-display activity must not prevent virtual-display waitStable from settling",
            waiter.waitStable(timeoutMs = 500L),
        )
        assertEquals(0L, tracker.currentForDisplay(vd))
        assertTrue(tracker.currentForDisplay(MAIN_DISPLAY_ID) > 0L)

        // Event hub isolation: virtual-display media must ignore main-display and untagged signals.
        val hub = AccessibilityEventHub()
        val vdMedia = ScreenObservationMedia(eventHub = hub, displayId = vd, sleep = { })

        val nextDeferred = async { vdMedia.nextEvent(AccessibilityEventHub.KIND_ANY, null, timeoutMs = 1_500L) }
        val awaitDeferred = async { vdMedia.awaitChange(timeoutMs = 1_500L) }
        delay(30L)
        // Main-display private event must NOT wake or leak into virtual-display waiters.
        hub.publish(
            AccessibilitySignal(
                kind = AccessibilityEventHub.KIND_CONTENT,
                type = "TYPE_VIEW_TEXT_CHANGED",
                packageName = "com.tencent.mm",
                text = "主屏私密消息",
                atMs = 1L,
                displayId = MAIN_DISPLAY_ID,
            ),
        )
        // Untagged event must NOT wake virtual-display waiters either.
        hub.publish(
            AccessibilitySignal(
                kind = AccessibilityEventHub.KIND_WINDOW,
                type = "TYPE_WINDOW_STATE_CHANGED",
                packageName = "com.android.launcher",
                text = null,
                atMs = 2L,
                displayId = null,
            ),
        )
        delay(30L)
        assertFalse("main-display event must not complete vd nextEvent", nextDeferred.isCompleted)
        assertFalse("main-display event must not complete vd awaitChange", awaitDeferred.isCompleted)

        // Virtual-display event wakes both cleanly.
        hub.publish(
            AccessibilitySignal(
                kind = AccessibilityEventHub.KIND_CONTENT,
                type = "TYPE_WINDOW_CONTENT_CHANGED",
                packageName = pkg,
                text = "虚拟屏加载完成",
                atMs = 3L,
                displayId = vd,
            ),
        )
        val received = nextDeferred.await()
        assertNotNull(received)
        assertEquals(pkg, received!!.packageName)
        assertEquals("虚拟屏加载完成", received.text)
        assertTrue(awaitDeferred.await())
    }

    // ---- P1 #6: waitFor appear/disappear uses light snapshot + timeout + cancellation -------

    @Test
    fun waitForAppearDisappearUsesLightSnapshotAndHonoursTimeoutAndCancellation() = runBlocking {
        // Red before: GateScreenPort.waitFor("appear"|"disappear") called full peek() -> observe() on every 100ms
        // poll, risking 8s stability blocks per poll and blowing past timeoutMs.
        val fullObserveCalls = AtomicInteger(0)
        val lightObserveCalls = AtomicInteger(0)
        var lightObs = obs(listOf(el("e1", "加载中")))
        var now = 0L

        val w = World(lightObs)
        val waiter = ScreenQuietWaiter(
            contentVersion = { null },
            nowMs = { now },
            sleep = { ms ->
                now += ms
                if (now >= 200L) {
                    lightObs = obs(listOf(el("e2", "提交成功")))
                }
            },
        )
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-light",
            clock = { w.wall },
            observe = {
                fullObserveCalls.incrementAndGet()
                w.current
            },
            observeLight = {
                lightObserveCalls.incrementAndGet()
                lightObs
            },
            latestStamp = { null },
            waiter = waiter,
        )

        assertTrue(port.waitFor("appear", "提交成功", timeoutMs = 1_000L))
        assertEquals("waitFor must not invoke full observe()", 0, fullObserveCalls.get())
        assertTrue("waitFor must poll observeLight()", lightObserveCalls.get() >= 2)

        // Timeout honoured when element never appears.
        now = 0L
        assertFalse(port.waitFor("appear", "永远不会出现", timeoutMs = 250L))
        assertEquals(0, fullObserveCalls.get())

        // Cancellation honoured immediately.
        val realWaiter = ScreenQuietWaiter(contentVersion = { null })
        val cancelPort = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-cancel",
            clock = { w.wall },
            observe = { w.current },
            observeLight = { obs(listOf(el("e1", "加载中"))) },
            latestStamp = { null },
            waiter = realWaiter,
        )
        var cancelled = false
        val job = launch {
            try {
                cancelPort.waitFor("appear", "never", timeoutMs = 10_000L)
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        delay(50L)
        job.cancel()
        job.join()
        assertTrue("waitFor must honour coroutine cancellation", cancelled)
    }

    // ---- P2 #7: phone_gesture offered; single-finger backed, multi-touch refused ------------

    @Test
    fun phoneGestureIsOfferedForSingleFingerAndRefusesMultiTouch() = runBlocking {
        // Red before: MikaRun.UNBACKED_PHONE_TOOLS included "phone_gesture", hiding GateScreenPort.gesture().
        assertFalse("phone_gesture must not be in UNBACKED_PHONE_TOOLS", "phone_gesture" in MikaRun.UNBACKED_PHONE_TOOLS)

        val screen = obs(listOf(el("e1", "Map", bounds = Bounds(100, 700, 900, 900))))
        val w = World(screen)
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-gesture",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
        )
        val offered = toolDispatcher(port, disabledTools = MikaRun.UNBACKED_PHONE_TOOLS).offeredNow(all = true).map { it.name }.toSet()
        assertTrue("phone_gesture must be offered to the model", "phone_gesture" in offered)

        port.snapshot()
        // Single-finger gesture routes through ApprovalEngine as ActionParams.Swipe.
        val single = port.gesture(listOf(listOf(200 to 800, 200 to 300)), durationMs = 350L) // starts on the Map control (C 9fd3526c)
        assertTrue("single-finger gesture must succeed, was $single", single is MikaActionResult.Ok)
        assertEquals(ActionKind.SWIPE, w.prepared.single().params.kind)

        // Multi-touch gesture is explicitly refused with a hint.
        val multi = port.gesture(
            listOf(listOf(200 to 500, 100 to 500), listOf(800 to 500, 900 to 500)),
            durationMs = 350L,
        ) as MikaActionResult.Failed
        assertEquals("multi_touch_unsupported", multi.reason)
        assertNotNull(multi.hint)
    }

    // ---- P2 #8: scroll_failed tries swipe once before atEnd + hint cleanup ------------------

    @Test
    fun scrollFailedTriesCoordinateSwipeOnceBeforeReportingAtEnd() = runBlocking {
        // Red before: GateScreenPort.scroll immediately turned scroll_failed into Ok(changed = false) (atEnd=true)
        // without trying a coordinate swipe on custom/non-standard scrollable containers.
        val listBefore = obs(
            listOf(
                el("path:101:0.1", "List", bounds = Bounds(0, 200, 1080, 2000), scrollable = true),
                el("path:101:0.1.0", "Item 1", bounds = Bounds(0, 220, 1080, 400)),
            ),
            generation = 1L,
        )
        val listAfter = obs(
            listOf(
                el("path:101:0.1", "List", bounds = Bounds(0, 200, 1080, 2000), scrollable = true),
                el("path:101:0.1.0", "Item 2", bounds = Bounds(0, 220, 1080, 400)),
            ),
            generation = 2L,
        )

        // Case 1: scroll_failed, but fallback coordinate swipe actually moves the list -> Ok(changed = true).
        val w1 = World(listBefore) { req, world ->
            when (req.params) {
                is ActionParams.Scroll -> ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")
                is ActionParams.Swipe -> {
                    world.current = listAfter
                    ActionResult(ActionStatus.COMPLETED, "gesture_completed")
                }
                else -> ActionResult(ActionStatus.COMPLETED, "ok")
            }
        }
        val p1 = GateScreenPort(
            engine = w1.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-scroll-1",
            clock = { w1.wall },
            observe = { w1.current },
            latestStamp = { null },
        )
        val snap1 = p1.snapshot()
        val r1 = p1.scroll(null, snap1.snapshotId, down = true) as MikaActionResult.Ok
        assertEquals(true, r1.changed)
        assertEquals(listOf(ActionKind.SCROLL, ActionKind.SWIPE), w1.prepared.map { it.params.kind })

        // Case 2: scroll_failed AND fallback swipe leaves screen unchanged -> truly atEnd (Ok(changed = false)).
        val w2 = World(listBefore) { req, world ->
            when (req.params) {
                is ActionParams.Scroll -> ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")
                is ActionParams.Swipe -> {
                    world.current = world.current.copy(generation = world.current.generation + 1)
                    ActionResult(ActionStatus.COMPLETED, "gesture_completed")
                }
                else -> ActionResult(ActionStatus.COMPLETED, "ok")
            }
        }
        val p2 = GateScreenPort(
            engine = w2.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-scroll-2",
            clock = { w2.wall },
            observe = { w2.current },
            latestStamp = { null },
        )
        val snap2 = p2.snapshot()
        val r2 = p2.scroll(null, snap2.snapshotId, down = true) as MikaActionResult.Ok
        assertEquals(false, r2.changed)
        assertEquals(listOf(ActionKind.SCROLL, ActionKind.SWIPE), w2.prepared.map { it.params.kind })

        // Hint cleanup checks: gesture_not_addressable accurate; launch_not_an_input removed.
        val gestureHint = GateFailureMessages.hintFor("gesture_not_addressable")!!
        assertFalse("stale hint must not claim raw swipes unsupported: $gestureHint", gestureHint.contains("not supported", ignoreCase = true))
        assertTrue("hint should reference phone_swipe: $gestureHint", gestureHint.contains("phone_swipe"))
        assertNull("dead launch_not_an_input hint must be removed", GateFailureMessages.hintFor("launch_not_an_input"))
    }

    // ---- P2 #9: sealed ElementResolution (no shared mutable lastResolutionFailure) ----------

    @Test
    fun elementResolutionRefusalsReturnExactCodesWithoutSharedMutableState() = runBlocking {
        // Red before: resolveElementForAction communicated errors through a shared mutable lastResolutionFailure field.
        val screen = obs(listOf(el("path:101:0.1", "Settings")))
        val w = World(screen)
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-sealed",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
        )
        val snap1 = port.snapshot()
        val snap2 = port.snapshot()

        val stale = port.tapRef("@e1", snap1.snapshotId) as MikaActionResult.Failed
        assertEquals("snapshot_stale", stale.reason)

        val unknown = port.doubleTapRef("@e1", "snap_999") as MikaActionResult.Failed
        assertEquals("snapshot_unknown", unknown.reason)

        val missingRef = port.tapRef("@e99", snap2.snapshotId) as MikaActionResult.Failed
        assertEquals("ref_not_in_observation", missingRef.reason)
    }

    // ---- NEW: every tool name mentioned in GateFailureMessages exists in offered tools ------

    @Test
    fun everyToolNameMentionedInGateFailureMessagesExistsInOfferedToolList() {
        // Red before: no automated check guaranteed that tool names recommended in GateFailureMessages hints
        // actually exist in the offered MikaRun tool list.
        val w = World(obs(listOf(el("e1", "Home"))))
        val port = GateScreenPort(
            engine = w.engine,
            displayId = vd,
            packageName = pkg,
            runId = "r-tools",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
        )
        val offered = toolDispatcher(port, disabledTools = MikaRun.UNBACKED_PHONE_TOOLS)
            .offeredNow(all = true)
            .map { it.name }
            .toSet()

        val toolNamePattern = Regex(
            """\b(phone_[a-z0-9_]+|hand_to_user|end_not_done|ask_user|request_confirmation|view_past_screens|handle_obstacle)\b""",
        )
        val allHints = buildMap<String, String> {
            putAll(GateFailureMessages.allStaticHints())
            listOf(
                "observation_stale",
                "occluded_custom",
                "semantic_target_gone",
                "accessibility_click_rejected",
                "helper_error:eof",
            ).forEach { code ->
                GateFailureMessages.hintFor(code)?.let { put(code, it) }
            }
        }

        val missing = mutableListOf<String>()
        for ((code, hint) in allHints) {
            for (match in toolNamePattern.findAll(hint)) {
                val tool = match.value
                if (tool !in offered) {
                    missing += "$code -> $tool"
                }
            }
        }
        assertTrue(
            "GateFailureMessages references tool(s) not in offered tool list ($offered): $missing",
            missing.isEmpty(),
        )
    }
}
