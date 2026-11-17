package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.ApprovalTokenStore
import dev.pocketagent.engine.GestureCompletionRegistry
import dev.pocketagent.engine.ObservationStability
import dev.pocketagent.engine.SemanticClickPolicy
import dev.pocketagent.engine.SemanticIdentity
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.engine.TapPrimitive
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.TokenDecision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Round-5 frozen contract discriminators. */
class R5ContractTest {
    private fun approvalFor(ttlElapsed: Long): Approval {
        val world = ScenarioWorld("token")
        val request = world.sendTap()
        return Approval(
            approvalId = "ap-r5",
            taskId = TASK_ID,
            epoch = 1L,
            ttl = 1_000_000L,
            action = request,
            targetDigest = TargetDigests.compute(request.target),
            effectDigest = dev.pocketagent.contracts.EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
            issuedElapsed = 1_000L,
            ttlElapsed = ttlElapsed,
        )
    }

    @Test
    fun k01_rebind_publication_is_fenced() {
        val world = ScenarioWorld("K01")
        world.current = world.safeButtonObservation()
        world.onAuth = { throw AssertionError("safe action requested auth before the fence") }
        world.inputBackend.onRebind = { preparation: FakePreparation, _: Observation ->
            val changed = world.current.copy(
                generation = world.current.generation + 1,
                elements = world.current.elements.map {
                    if (it.ref == "safe") it.copy(label = "发送") else it
                },
            )
            world.current = changed
            world.observationBackend.observe(TASK_ID, 1L)
            InputPreparationResult.Ready(preparation)
        }
        val flow = world.engine.submit(world.sendTap(ref = "safe", label = "继续"))
        assertEquals(0, world.inputBackend.physicalInjections, "K01: no primitive after rebind publication")
        assertTrue(
            flow.state == TaskState.NEEDS_OWNER || flow.state == TaskState.HANDOFF ||
                flow.state == TaskState.UNKNOWN,
            "K01: owner handoff, was ${flow.state}",
        )
    }

    @Test
    fun k01b_concurrent_publisher_cannot_hide_race() {
        val world = ScenarioWorld("K01b")
        world.current = world.safeButtonObservation()
        world.onAuth = { AuthResult.CANCEL }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.inputBackend.onRebind = { preparation: FakePreparation, _: Observation ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            InputPreparationResult.Ready(preparation)
        }
        var flow: dev.pocketagent.engine.FlowResult? = null
        val worker = Thread { flow = world.engine.submit(world.sendTap(ref = "safe", label = "继续")) }
            .apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "K01b: rebind reached")
        world.current = world.current.copy(
            generation = world.current.generation + 1,
        )
        world.observationBackend.observe(TASK_ID, 1L)
        release.countDown()
        worker.join(5_000)
        assertEquals(0, world.inputBackend.physicalInjections, "K01b: concurrent publisher must fence")
    }

    @Test
    fun k02_stop_does_not_wait_for_admission() {
        val world = ScenarioWorld("K02")
        world.onAuth = { AuthResult.SUCCESS }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.inputBackend.onRebind = { preparation: FakePreparation, _: Observation ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            InputPreparationResult.Ready(preparation)
        }
        val worker = Thread { world.engine.submit(world.sendTap()) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "K02: admission rebind reached")
        var stopMs = -1L
        val stopper = Thread {
            val t0 = System.nanoTime()
            world.engine.stop()
            stopMs = (System.nanoTime() - t0) / 1_000_000
        }.apply { start() }
        Thread.sleep(600)
        release.countDown()
        stopper.join(5_000)
        worker.join(5_000)
        assertTrue(stopMs in 0..500, "K02: stop took $stopMs ms")
        assertTrue(world.inputBackend.physicalInjections <= 1, "K02: at most one primitive")
    }

    @Test
    fun k03_snapshot_has_content_version_and_backend_reports_it() {
        assertNotNull(
            Observation::class.java.methods.firstOrNull { it.name == "getContentVersion" },
            "K03: Observation must carry contentVersion",
        )
        assertNotNull(
            ObservationBackend::class.java.methods.firstOrNull { it.name == "latestContentVersion" },
            "K03: backend must expose latestContentVersion",
        )
    }

    @Test
    fun k05_delayed_epoch_restart_must_not_regress() {
        val world = ScenarioWorld("K05")
        world.onAuth = { AuthResult.SUCCESS }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.inputBackend.onRebind = { preparation: FakePreparation, _: Observation ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            InputPreparationResult.Ready(preparation)
        }
        val worker = Thread { runCatching { world.engine.submit(world.sendTap()) } }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "K05: admission reached")
        val delayed = Thread { world.engine.restartTask(newTaskId = "epoch-2", newEpoch = 2L) }
            .apply { start() }
        Thread.sleep(100)
        world.engine.restartTask(newTaskId = "epoch-3", newEpoch = 3L)
        release.countDown()
        worker.join(5_000)
        delayed.join(5_000)
        val field = ApprovalEngine::class.java.getDeclaredField("epoch").apply { isAccessible = true }
        assertEquals(3L, field.getLong(world.engine), "K05: delayed epoch 2 must be rejected")
    }

    @Test
    fun k06_delayed_set_text_stop_is_bounded_and_single_attempt() {
        val world = ScenarioWorld("K06")
        world.onAuth = { AuthResult.SUCCESS }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.inputBackend.onRebind = { preparation: FakePreparation, _: Observation ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            InputPreparationResult.Ready(preparation)
        }
        val worker = Thread { world.engine.submit(world.setTextRequest()) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "K06: SetText admission reached")
        var stopMs = -1L
        val stopper = Thread {
            val t0 = System.nanoTime()
            world.engine.stop()
            stopMs = (System.nanoTime() - t0) / 1_000_000
        }.apply { start() }
        Thread.sleep(600)
        release.countDown()
        stopper.join(5_000)
        worker.join(5_000)
        assertTrue(stopMs in 0..500, "K06: stop took $stopMs ms")
        assertTrue(world.inputBackend.requests.size <= 1, "K06: exactly one admitted attempt")
    }

    @Test
    fun k07_prepare_and_rebind_are_input_free() {
        val actions = listOf(
            "tap" to { w: ScenarioWorld -> w.sendTap() },
            "tapAt" to { w: ScenarioWorld -> w.tapAtRequest(750, 460) },
            "editor" to { w: ScenarioWorld -> w.imeRequest() },
            "setText" to { w: ScenarioWorld -> w.setTextRequest() },
        )
        for ((name, make) in actions) {
            val world = ScenarioWorld("K07-$name")
            world.onAuth = { AuthResult.SUCCESS }
            var sawInput = false
            world.inputBackend.onPrepare = {
                if (world.inputBackend.requests.isNotEmpty() ||
                    world.inputBackend.physicalInjections != 0
                ) {
                    sawInput = true
                }
            }
            world.inputBackend.onRebind = { preparation, _ ->
                if (world.inputBackend.requests.isNotEmpty() ||
                    world.inputBackend.physicalInjections != 0
                ) {
                    sawInput = true
                }
                InputPreparationResult.Ready(preparation)
            }
            runCatching { world.engine.submit(make(world)) }
            assertFalse(sawInput, "K07 $name: prepare/rebind injected input")
            assertTrue(world.inputBackend.requests.size <= 1, "K07 $name: more than one primitive")
        }
    }

    @Test
    fun k09_expiry_boundary_elapsed_equals_expires_rejects() {
        val approval = approvalFor(ttlElapsed = 2_000L)
        val decision = ApprovalTokenStore().consume(
            approval = approval,
            nowWall = 1_500L,
            nowElapsed = 2_000L,
            epoch = 1L,
            targetDigest = approval.targetDigest,
            effectDigest = approval.effectDigest,
        )
        assertTrue(decision is TokenDecision.Rejected, "K09: boundary must reject")
        assertEquals("expired", (decision as TokenDecision.Rejected).reason)
    }

    @Test
    fun k10_ambiguous_actionable_overlap_is_not_safe() {
        val world = ScenarioWorld("K10")
        val base = world.inboxObservation().let {
            it.copy(elements = it.elements.filter { element -> element.ref != "send" })
        }
        val observation = base.copy(
            elements = base.elements + listOf(
                Element("harmless", ElementRole.BUTTON, "设置", null, false, TARGET_PKG, 10, dev.pocketagent.contracts.Bounds(700, 420, 800, 500), true, true),
                Element("danger", ElementRole.BUTTON, "发送", null, false, TARGET_PKG, 10, dev.pocketagent.contracts.Bounds(700, 420, 800, 500), true, true),
            ),
        )
        val reason = SensitivityRules.classify(world.tapAtRequest(750, 460), observation)
        assertTrue(reason != dev.pocketagent.engine.SensitivityReason.NONE, "K10: ambiguous overlap must fail closed")
    }

    @Test
    fun k11_rebind_contract_is_pure_and_data_only() {
        val method = InputBackend::class.java.methods.first { it.name == "rebind" }
        assertEquals(2, method.parameterCount, "K11: rebind must take only preparation + observation")
        assertFalse(
            method.parameterTypes.any { it.name.contains("Function") || it.name.contains("Closure") },
            "K11: rebind must not take a callback that can wait",
        )
    }

    @Test
    fun k12_late_auth_after_stop_and_ambiguous_ack_never_double_inject() {
        val world = ScenarioWorld("K12")
        world.onAuth = {
            world.engine.stop()
            AuthResult.SUCCESS
        }
        val flow = world.engine.submit(world.sendTap())
        assertEquals(TaskState.STOPPED, flow.state, "K12: late auth after stop")
        assertEquals(0, world.inputBackend.physicalInjections)

        val world2 = ScenarioWorld("K12b")
        world2.onAuth = { AuthResult.SUCCESS }
        world2.onDispatch = { ActionResult(ActionStatus.UNKNOWN, "ack_unknown") }
        val flow2 = world2.engine.submit(world2.sendTap())
        assertTrue(
            flow2.state == TaskState.UNKNOWN || flow2.state == TaskState.NEEDS_OWNER ||
                flow2.state == TaskState.NEEDS_RECONCILE,
            "K12: ambiguous ack => owner",
        )
        assertEquals(1, world2.inputBackend.requests.size, "K12: no retry")
    }
    @Test
    fun k13_sensitive_tap_uses_semantic_click_never_gesture() {
        assertEquals(TapPrimitive.SEMANTIC_CLICK, SemanticClickPolicy.primitiveFor(true, ActionParams.Tap))
        assertEquals(TapPrimitive.COORDINATE_TAP, SemanticClickPolicy.primitiveFor(false, ActionParams.Tap))
        assertEquals(TapPrimitive.NONE, SemanticClickPolicy.primitiveFor(true, ActionParams.TapAt(10, 10)))
    }

    @Test
    fun k14_semantic_identity_mismatch_is_rejected() {
        val expected = SemanticIdentity(TARGET_PKG, 7, "$TARGET_PKG:id/send", ElementRole.BUTTON, "发送", true, true, true)
        assertTrue(SemanticClickPolicy.matches(expected, expected.copy()))
        assertFalse(SemanticClickPolicy.matches(expected, expected.copy(label = "继续")))
        assertFalse(SemanticClickPolicy.matches(expected, expected.copy(ref = "$TARGET_PKG:id/other")))
        assertFalse(SemanticClickPolicy.matches(expected, expected.copy(enabled = false)))
        assertFalse(SemanticClickPolicy.matches(expected, expected.copy(clickable = false)))
        assertFalse(SemanticClickPolicy.matches(expected, expected.copy(onScreen = false)))
    }

    @Test
    fun k15_perform_action_false_is_unknown_and_never_retried() {
        assertEquals(ActionStatus.UNKNOWN, SemanticClickPolicy.resultFor(false))
        assertEquals(ActionStatus.COMPLETED, SemanticClickPolicy.resultFor(true))
    }

    @Test
    fun k16_commit_exception_releases_service_flight_slot() {
        val world = ScenarioWorld("K16")
        var thrown = false
        world.inputBackend.onCommit = { thrown = true; throw IllegalStateException("commit boom") }
        runCatching { world.engine.submit(world.sendTap()) }
        assertTrue(thrown, "commit was not reached")
        assertTrue(
            world.serviceFlight.activePermit() == null,
            "flight slot leaked after commit exception",
        )
        world.inputBackend.onCommit = null
        val second = world.engine.submit(world.sendTap())
        assertTrue(second.action.status != ActionStatus.NOT_DISPATCHED || second.state != TaskState.STOPPED)
    }

    @Test
    fun k17_moving_geometry_is_not_admitted_until_three_identical_signatures() {
        val guard = ObservationStability(3)
        assertFalse(guard.observe("A", 10, true), "first signature must not be admitted")
        assertFalse(guard.observe("B", 10, true), "changed geometry must reset")
        assertFalse(guard.observe("B", 10, true), "two samples are not enough")
        assertFalse(guard.observe("C", 10, true), "third distinct frame must reset")
        assertFalse(guard.observe("C", 10, true))
        assertTrue(guard.observe("C", 10, true), "three identical signatures must admit")
        assertFalse(guard.observe("C", 11, true), "changed live version must reset")
    }

    @Test
    fun k18_old_gesture_completion_cannot_satisfy_new_gesture() {
        val registry = GestureCompletionRegistry()
        val a = registry.begin()
        val b = registry.begin()
        registry.completed(a)
        assertFalse(registry.await(b, 10), "old completion must not complete B")
        registry.completed(b)
        assertTrue(registry.await(b, 10), "B own completion must satisfy")
    }

    @Test
    fun k19_rebind_exception_releases_service_flight_slot() {
        val world = ScenarioWorld("K19")
        world.inputBackend.onRebind = { _, _ -> throw IllegalStateException("rebind boom") }
        runCatching { world.engine.submit(world.sendTap()) }
        assertNull(world.serviceFlight.activePermit(), "flight slot leaked after rebind exception")
    }

    @Test
    fun k20_old_gesture_completion_cannot_wake_new_waiter() {
        val registry = GestureCompletionRegistry()
        val a = registry.begin()
        val b = registry.begin()
        val result = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val waiter = Thread { result.set(registry.await(b, 1500)) }
        waiter.start()
        Thread.sleep(100)
        registry.completed(a)
        registry.cancelled(a)
        Thread.sleep(300)
        assertNull(result.get(), "old A callbacks must not wake B")
        registry.completed(b)
        waiter.join(1000)
        assertTrue(result.get() == true, "B own completion must return true")
    }

    @Test
    fun k21_cancelled_wrong_id_does_not_wake_current_waiter() {
        val registry = GestureCompletionRegistry()
        val a = registry.begin()
        val b = registry.begin()
        val result = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val waiter = Thread { result.set(registry.await(b, 300)) }
        waiter.start()
        registry.cancelled(a)
        Thread.sleep(100)
        assertNull(result.get(), "old cancelled must not wake B")
        waiter.join(1000)
        assertTrue(result.get() == false, "B times out false")
    }

}
