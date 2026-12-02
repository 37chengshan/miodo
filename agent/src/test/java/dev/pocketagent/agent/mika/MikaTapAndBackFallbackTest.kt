package dev.pocketagent.agent.mika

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
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.kind
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G4 (Gaps #9 and #10): JVM unit tests for [GateScreenPort]'s tap fallbacks, ref relocation, clickable-ancestor
 * point resolution, double-tap, and back affordance fallback — plus proofs that no fallback can skip [ApprovalEngine].
 *
 * Each test comments on what fails without the G4 changes.
 */
class MikaTapAndBackFallbackTest {

    private val display = 7
    private val pkg = "com.android.settings"
    private val winId = 370

    private inner class World(
        var current: Observation,
        var authAnswer: AuthResult = AuthResult.SUCCESS,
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
        val store = InMemoryJournalStore()
        val prepared = mutableListOf<ActionRequest>()
        val approvals = mutableListOf<Approval>()

        private val observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = current
        }

        private val inputBackend = object : InputBackend {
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
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "$pkg:id/recipient",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    approvals += approval
                    return authAnswer
                }
            },
            clock = clock,
            store = store,
        )
    }

    private fun port(world: World, callId: () -> String? = { null }): GateScreenPort = GateScreenPort(
        engine = world.engine,
        displayId = display,
        packageName = pkg,
        runId = "run-g4",
        clock = { world.wall },
        observe = { world.current },
        latestStamp = { null },
        toolCallId = callId,
    )

    private fun obs(elements: List<Element>, generation: Long = 1L): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = generation,
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = winId, displayId = display)),
        elements = elements,
    )

    private fun el(
        ref: String,
        label: String?,
        bounds: Bounds,
        actionable: Boolean = true,
        role: ElementRole = ElementRole.BUTTON,
        value: String? = null,
    ): Element = Element(
        ref = ref,
        role = role,
        label = label,
        value = value,
        pkg = pkg,
        windowId = winId,
        bounds = bounds,
        actionable = actionable,
        displayId = display,
    )

    // ---- Gap #9: ACTION_CLICK + touch fallback -----------------------------------------------

    @Test
    fun tapRefFallsBackToTouchWhenAccessibilityClickLeavesScreenUnchanged() = runBlocking {
        // Without Gap #9: GateScreenPort.tapRef returns after the single ActionParams.Tap even when
        // accessibility_click had no effect on the screen, so prepared.size stays 1 and no TapAt runs.
        val screen = obs(
            listOf(
                el("path:370:0.1", "Display", Bounds(0, 400, 1080, 560)),
            ),
        )
        val w = World(screen) { req, world ->
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            if (req.params is ActionParams.Tap) {
                ActionResult(ActionStatus.COMPLETED, "accessibility_click")
            } else {
                ActionResult(ActionStatus.COMPLETED, "gesture_completed")
            }
        }
        val p = port(w) { "call_1" }
        val snap = p.snapshot()
        val alias = snap.elements.first { it.name == "Display" }.ref

        val result = p.tapRef(alias, snap.snapshotId)

        assertTrue("fallback touch must succeed, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("first ACTION_CLICK, then TapAt fallback", 2, w.prepared.size)
        assertEquals(ActionKind.TAP, w.prepared[0].params.kind)
        assertEquals(ActionKind.TAP_XY, w.prepared[1].params.kind)
        assertEquals("call_1", w.prepared[0].toolCallId)
        assertEquals("call_1:fallback", w.prepared[1].toolCallId)
    }

    @Test
    fun tapRefWaitsForASlowPageChangeBeforeFallingBack() = runBlocking {
        // S9 (tt 11-30): Settings opened its sub-page about 1 s after the click. Judged at 300 ms the click looked
        // like it had done nothing, and the fallback tapped the old page's container (an approval held for 90 s).
        val screen = obs(listOf(el("path:370:0.1", "Display", Bounds(0, 400, 1080, 560))))
        val next = obs(listOf(el("path:370:0.2", "Font size", Bounds(0, 200, 1080, 300))), generation = 9L)
        var clickedAt = 0L
        val w = World(screen) { _, _ ->
            clickedAt = System.nanoTime()
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val p = GateScreenPort(
            engine = w.engine, displayId = display, packageName = pkg, runId = "run-s9",
            clock = { w.wall },
            observe = { if (clickedAt > 0 && System.nanoTime() - clickedAt > 400_000_000L) next else w.current },
            latestStamp = { null }, toolCallId = { "call_s9" },
        )
        val snap = p.snapshot()
        val alias = snap.elements.first { it.name == "Display" }.ref

        p.tapRef(alias, snap.snapshotId)

        assertEquals("only the click: the page changed on its own, a little late", 1, w.prepared.size)
    }

    @Test
    fun tapRefSensitiveActionNeverSkipsApprovalOrFallsBackUnapproved() = runBlocking {
        // Gate invariant: a sensitive target ("提交订单") goes through ApprovalEngine. When denied, zero inputs
        // reach the backend and no touch fallback runs. When approved, the sensitive click never emits a second
        // unapproved TapAt fallback even if the screen stays unchanged.
        val screen = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("path:370:0.2", "提交订单", Bounds(0, 400, 1080, 560)),
            ),
        )

        // 1. Denied by owner: 0 prepared, 1 approval requested, no fallback.
        val deniedWorld = World(screen, authAnswer = AuthResult.CANCEL)
        val deniedPort = port(deniedWorld)
        val snap1 = deniedPort.snapshot()
        val submitAlias1 = snap1.elements.first { it.name == "提交订单" }.ref
        val deniedResult = deniedPort.tapRef(submitAlias1, snap1.snapshotId)

        assertTrue(deniedResult is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals(1, deniedWorld.approvals.size)
        assertEquals("denied sensitive tap must never reach InputBackend", 0, deniedWorld.prepared.size)

        // 2. Approved by owner: even if commit returns accessibility_click with unchanged screen, NO TapAt fallback.
        val approvedWorld = World(screen, authAnswer = AuthResult.SUCCESS) { _, world ->
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val approvedPort = port(approvedWorld)
        val snap2 = approvedPort.snapshot()
        val submitAlias2 = snap2.elements.first { it.name == "提交订单" }.ref
        approvedPort.tapRef(submitAlias2, snap2.snapshotId)

        assertEquals(1, approvedWorld.approvals.size)
        assertEquals("sensitive tap must never trigger a second touch fallback", 1, approvedWorld.prepared.size)
        assertEquals(ActionKind.TAP, approvedWorld.prepared.single().params.kind)
    }

    // ---- Gap #9: ref relocation when a node moved --------------------------------------------

    @Test
    fun tapRefRelocatesNodeWhenBannerShiftsRowDown() = runBlocking {
        // Without Gap #9: tapRef submits the stale ref `path:370:0.2` from snapshot(), which no longer exists
        // after a banner shifts the row to `path:370:0.3`, causing ApprovalEngine to reject with target_unobservable.
        val before = obs(
            listOf(
                el("path:370:0.1", "Network", Bounds(0, 200, 1080, 360)),
                el("path:370:0.2", "Display", Bounds(0, 400, 1080, 560)),
                el("path:370:0.3", "Battery", Bounds(0, 600, 1080, 760)),
            ),
            generation = 1L,
        )
        val w = World(before)
        val p = port(w)
        val snap = p.snapshot()
        val displayAlias = snap.elements.first { it.name == "Display" }.ref

        // Screen shifts down by 80px (< 15% of 1080) and path index increments.
        w.current = obs(
            listOf(
                el("path:370:0.0", "Promo banner", Bounds(0, 100, 1080, 180)),
                el("path:370:0.2", "Network", Bounds(0, 280, 1080, 440)),
                el("path:370:0.3", "Display", Bounds(0, 480, 1080, 640)),
                el("path:370:0.4", "Battery", Bounds(0, 680, 1080, 840)),
            ),
            generation = 2L,
        )

        val result = p.tapRef(displayAlias, snap.snapshotId)

        assertTrue("relocated tap must succeed, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        val ok = result as com.wangzan101.mika.core.uistate.ActionResult.Ok
        assertTrue("result must report relocated=true", ok.relocated)
        assertEquals("Display", ok.relocatedTo)
        assertEquals("submitted target must be the moved ref", "path:370:0.3", w.prepared.single().target.ref)
    }

    @Test
    fun tapRefFailsRefExpiredWhenNodeMovedTooFar() = runBlocking {
        // Without Gap #9: stale ref would be submitted anyway instead of refusing cleanly before the gate.
        val before = obs(
            listOf(
                el("path:370:0.1", "Network", Bounds(0, 200, 1080, 360)),
                el("path:370:0.2", "Display", Bounds(0, 400, 1080, 560)),
            ),
            generation = 1L,
        )
        val w = World(before)
        val p = port(w)
        val snap = p.snapshot()
        val displayAlias = snap.elements.first { it.name == "Display" }.ref

        // Shift by 600px (> 15% of 1080 = 162px): relocation must refuse.
        w.current = obs(
            listOf(
                el("path:370:0.1", "Network", Bounds(0, 800, 1080, 960)),
                el("path:370:0.2", "Display", Bounds(0, 1000, 1080, 1160)),
            ),
            generation = 2L,
        )

        val result = p.tapRef(displayAlias, snap.snapshotId)

        assertEquals("ref_expired", (result as com.wangzan101.mika.core.uistate.ActionResult.Failed).reason)
        assertEquals("must commit nothing when relocation refuses", 0, w.prepared.size)
    }

    @Test
    fun relocatedSensitiveNodeStillRequiresApproval() = runBlocking {
        // Gate invariant: relocating a moved sensitive button ("提交订单") still routes through ApprovalEngine.
        val before = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("path:370:0.2", "提交订单", Bounds(0, 400, 1080, 560)),
            ),
            generation = 1L,
        )
        val w = World(before, authAnswer = AuthResult.CANCEL)
        val p = port(w)
        val snap = p.snapshot()
        val submitAlias = snap.elements.first { it.name == "提交订单" }.ref

        w.current = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("path:370:0.3", "提交订单", Bounds(0, 460, 1080, 620)),
            ),
            generation = 2L,
        )

        val result = p.tapRef(submitAlias, snap.snapshotId)

        assertTrue(result is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("relocated sensitive button must still trigger approval", 1, w.approvals.size)
        assertEquals("denied relocated tap must not reach InputBackend", 0, w.prepared.size)
    }

    // ---- Gap #9: tapXY on non-actionable child resolves to clickable ancestor ----------------

    @Test
    fun tapXYOnOverhangingNonActionableChildResolvesToClickablePathAncestor() = runBlocking {
        // Without Gap #9: controlAt() only checks actionable elements containing (x, y). When a non-actionable
        // child (`path:370:0.1.0`) overhangs its clickable parent (`path:370:0.1`), tapping (540, 680) failed with
        // `point_not_addressable`.
        val screen = obs(
            listOf(
                el("path:370:0.1", "Display", Bounds(0, 500, 1080, 650), actionable = true),
                el("path:370:0.1.0", "Display subtitle", Bounds(0, 500, 1080, 700), actionable = false, role = ElementRole.TEXT),
            ),
        )
        val w = World(screen)
        val p = port(w)
        p.snapshot()

        val result = p.tapXY(540, 680)

        assertTrue("must resolve child to clickable ancestor, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("path:370:0.1", w.prepared.single().target.ref)
        assertEquals(ActionKind.TAP, w.prepared.single().params.kind)
    }

    @Test
    fun tapXYResolvedToSensitiveAncestorStillRequiresApproval() = runBlocking {
        // Gate invariant: resolving a point inside a non-actionable child to a sensitive clickable ancestor
        // must still be gated by ApprovalEngine.
        val screen = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("path:370:0.1", "立即购买", Bounds(0, 500, 1080, 650), actionable = true),
                el("path:370:0.1.0", "¥99", Bounds(0, 500, 1080, 700), actionable = false, role = ElementRole.TEXT),
            ),
        )
        val w = World(screen, authAnswer = AuthResult.CANCEL)
        val p = port(w)
        p.snapshot()

        val result = p.tapXY(540, 680)

        assertTrue(result is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("resolved sensitive ancestor must require approval", 1, w.approvals.size)
        assertEquals(0, w.prepared.size)
    }

    // ---- Gap #10: doubleTapRef / doubleTapXY -------------------------------------------------

    @Test
    fun doubleTapRefAndDoubleTapXYSubmitDoubleTapThroughGate() = runBlocking {
        // Without Gap #10: GateScreenPort inherited ScreenPort's default `Failed("double_tap_unsupported")`.
        val screen = obs(
            listOf(
                el("path:370:0.1", "Photo", Bounds(100, 300, 980, 1100), actionable = true, role = ElementRole.IMAGE),
                el("path:370:0.1.0", "Caption", Bounds(100, 1050, 980, 1150), actionable = false, role = ElementRole.TEXT),
            ),
        )
        val w = World(screen)
        val p = port(w)
        val snap = p.snapshot()
        val photoAlias = snap.elements.first { it.name == "Photo" }.ref

        val byRef = p.doubleTapRef(photoAlias, snap.snapshotId)
        assertTrue("doubleTapRef must succeed, was $byRef", byRef is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(ActionKind.DOUBLE_TAP, w.prepared[0].params.kind)
        assertEquals("path:370:0.1", w.prepared[0].target.ref)

        // Point inside overhanging non-actionable child resolves to clickable ancestor for doubleTapXY too.
        val byXY = p.doubleTapXY(500, 1130)
        assertTrue("doubleTapXY must succeed, was $byXY", byXY is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(ActionKind.DOUBLE_TAP, w.prepared[1].params.kind)
        assertEquals("path:370:0.1", w.prepared[1].target.ref)
    }

    @Test
    fun doubleTapOnSensitiveElementStillRequiresApproval() = runBlocking {
        // Gate invariant: doubleTapRef and doubleTapXY on a sensitive target must go through ApprovalEngine.
        val screen = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("path:370:0.2", "立即购买", Bounds(100, 400, 980, 560), actionable = true),
            ),
        )
        val w = World(screen, authAnswer = AuthResult.CANCEL)
        val p = port(w)
        val snap = p.snapshot()
        val buyAlias = snap.elements.first { it.name == "立即购买" }.ref

        val refResult = p.doubleTapRef(buyAlias, snap.snapshotId)
        val xyResult = p.doubleTapXY(500, 480)

        assertTrue(refResult is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertTrue(xyResult is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("both double-taps must hit approval", 2, w.approvals.size)
        assertEquals("neither denied double-tap may reach InputBackend", 0, w.prepared.size)
    }

    // ---- Gap #10: back() affordance fallback -------------------------------------------------

    @Test
    fun backDoesNotFallbackWhenGlobalBackChangesTheScreen() = runBlocking {
        // When global back changes the screen, back() must NOT tap the on-screen back button too.
        val detail = obs(
            listOf(
                el("$pkg:id/arrow_back", "Navigate up", Bounds(0, 80, 140, 220), actionable = true, role = ElementRole.BUTTON),
                el("path:370:0.2", "Display details", Bounds(0, 300, 1080, 2000), actionable = false, role = ElementRole.TEXT),
            ),
            generation = 1L,
        )
        val home = obs(
            listOf(
                el("path:370:0.1", "Settings home", Bounds(0, 300, 1080, 2000), actionable = false, role = ElementRole.TEXT),
            ),
            generation = 2L,
        )
        val w = World(detail) { _, world ->
            world.current = home
            ActionResult(ActionStatus.COMPLETED, "back")
        }
        val p = port(w)
        p.snapshot()

        val result = p.back()

        assertTrue(result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("global back worked, so only 1 action should run", 1, w.prepared.size)
        assertEquals(ActionKind.BACK, w.prepared.single().params.kind)
    }

    @Test
    fun backFallsBackToOnScreenBackAffordanceWhenGlobalBackIsSwallowed() = runBlocking {
        // Without Gap #10: GateScreenPort.back() stopped after ActionParams.Back even when global back was
        // swallowed (screen unchanged), leaving the page stuck despite a visible "Navigate up" control.
        val detail = obs(
            listOf(
                el("$pkg:id/arrow_back", "Navigate up", Bounds(0, 80, 140, 220), actionable = true, role = ElementRole.BUTTON),
                el("path:370:0.2", "Display details", Bounds(0, 300, 1080, 2000), actionable = false, role = ElementRole.TEXT),
            ),
            generation = 1L,
        )
        val w = World(detail) { _, world ->
            // Screen signature stays identical (global back swallowed).
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            ActionResult(ActionStatus.COMPLETED, "back")
        }
        val p = port(w) { "call_back" }
        p.snapshot()

        val result = p.back()

        assertTrue("fallback tap must succeed, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("first BACK, then fallback TAP on Navigate up", 2, w.prepared.size)
        assertEquals(ActionKind.BACK, w.prepared[0].params.kind)
        assertEquals(ActionKind.TAP, w.prepared[1].params.kind)
        assertEquals("$pkg:id/arrow_back", w.prepared[1].target.ref)
        assertEquals("call_back:fallback", w.prepared[1].toolCallId)
    }

    @Test
    fun backFallbackTapCannotBypassApprovalGate() = runBlocking {
        // Gate invariant: if global back is swallowed and the matched back affordance carries sensitive semantics
        // (e.g. "返回并提交订单" matches BackAffordance "返回" AND SensitivityRules "提交订单"), the fallback tap
        // MUST still go through ApprovalEngine and cannot execute when approval is denied.
        val screen = obs(
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 80), actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(200, 0, 1080, 80), actionable = true, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("$pkg:id/btn_back", "返回并提交订单", Bounds(0, 80, 180, 220), actionable = true, role = ElementRole.BUTTON),
                el("path:370:0.3", "Checkout", Bounds(0, 300, 1080, 2000), actionable = false, role = ElementRole.TEXT),
            ),
            generation = 1L,
        )
        val w = World(screen, authAnswer = AuthResult.CANCEL) { _, world ->
            world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
            ActionResult(ActionStatus.COMPLETED, "back")
        }
        val p = port(w)
        p.snapshot()

        val result = p.back()

        assertTrue("denied back fallback must fail, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Failed)
        assertEquals("fallback tap must request approval", 1, w.approvals.size)
        assertEquals("only the initial BACK reached InputBackend; fallback TAP was blocked", 1, w.prepared.size)
        assertEquals(ActionKind.BACK, w.prepared.single().params.kind)
        assertFalse(w.prepared.any { it.params.kind == ActionKind.TAP })
    }

    @Test
    fun typeTextOnFakeSearchBarTapsFirstThenTypesIntoOpenedEditText() = runBlocking {
        val jdPkg = "com.jingdong.app.mall"
        val homeScreen = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = display,
            windows = listOf(Window(jdPkg, WindowType.APPLICATION, windowId = winId, displayId = display)),
            elements = listOf(
                Element(
                    ref = "$jdPkg:id/search_bar_container",
                    role = ElementRole.BUTTON,
                    label = "搜索商品",
                    pkg = jdPkg,
                    windowId = winId,
                    bounds = Bounds(80, 100, 980, 200),
                    actionable = true,
                    displayId = display,
                ),
            ),
        )
        val searchPage = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_500L,
            generation = 2L,
            displayId = display,
            windows = listOf(Window(jdPkg, WindowType.APPLICATION, windowId = winId, displayId = display)),
            elements = listOf(
                Element(
                    ref = "$jdPkg:id/search_edit",
                    role = ElementRole.EDIT_TEXT,
                    label = "",
                    hint = "搜索商品",
                    pkg = jdPkg,
                    windowId = winId,
                    bounds = Bounds(80, 100, 900, 200),
                    actionable = true,
                    focused = true,
                    searchField = true,
                    displayId = display,
                ),
            ),
        )
        val w = World(homeScreen) { req, world ->
            if (req.params is ActionParams.Tap) {
                world.current = searchPage
                ActionResult(ActionStatus.COMPLETED, "gesture_completed")
            } else {
                world.current = world.current.copy(generation = world.current.generation + 1, capturedAt = world.wall)
                ActionResult(ActionStatus.COMPLETED, "set_text")
            }
        }
        val p = GateScreenPort(
            engine = w.engine,
            displayId = display,
            packageName = jdPkg,
            runId = "run-jd-search",
            clock = { w.wall },
            observe = { w.current },
            latestStamp = { null },
            toolCallId = { "call_jd_type" },
        )
        val snap = p.snapshot()
        val barAlias = snap.elements.first { it.name == "搜索商品" }.ref

        val result = p.typeText(barAlias, snap.snapshotId, "Mac mini M4")

        assertTrue("typing on fake search bar must succeed, was $result", result is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals("must tap fake search bar then SetText on opened EditText", 2, w.prepared.size)
        assertEquals(ActionKind.TAP, w.prepared[0].params.kind)
        assertEquals(ActionKind.SET_TEXT, w.prepared[1].params.kind)
        assertEquals("$jdPkg:id/search_edit", w.prepared[1].target.ref)
    }

    @Test
    fun tapRefPollingUsesLightweightObserveInsteadOfFullObserve() = runBlocking {
        val screen = obs(listOf(el("path:370:0.1", "Display", Bounds(0, 400, 1080, 560))))
        val next = obs(listOf(el("path:370:0.2", "Font size", Bounds(0, 200, 1080, 300))), generation = 9L)
        var fullObserves = 0
        var lightObserves = 0
        var clicked = false
        val w = World(screen) { _, _ ->
            clicked = true
            fullObserves = 0
            lightObserves = 0
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val p = GateScreenPort(
            engine = w.engine,
            displayId = display,
            packageName = pkg,
            runId = "run-light-poll",
            clock = { w.wall },
            observe = { fullObserves++; if (clicked) next else w.current },
            observeLight = { lightObserves++; if (clicked) next else w.current },
            latestStamp = { null },
            toolCallId = { "call_light" },
        )
        val snap = p.snapshot()
        fullObserves = 0
        lightObserves = 0
        val alias = snap.elements.first { it.name == "Display" }.ref

        val res = p.tapRef(alias, snap.snapshotId)

        assertTrue(res is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertTrue("tapRef poll should use observeLight", lightObserves >= 1)
        assertEquals("changed page on first light poll should not run extra full observe", 0, fullObserves)
    }
}
