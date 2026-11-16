package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.engine.Mutations
import dev.pocketagent.journal.JsonlJournalStore
import java.io.File
import java.nio.file.Files

/**
 * Scripts for every scenario id in loop/specs/T5-scenarios.json. The JSON stays
 * the oracle for expected dispatches/journal/final; this file only scripts the
 * device's behavior (what auth returns, what the screen shows when).
 */
object ScenarioScripts {
    fun run(id: String, mutations: Mutations = Mutations()): ScenarioResult {
        val world = ScenarioWorld(id, mutations)
        return when (id) {
            "G01-happy" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = {
                    world.markSent()
                    ActionResult(ActionStatus.COMPLETED, "fake_input")
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G02-deny" -> {
                world.onAuth = { AuthResult.CANCEL }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G03-stop-before-approval" -> {
                world.onObserve = {
                    world.engine.stop()
                    world.current
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G04-stop-during-auth" -> {
                world.onAuth = {
                    world.engine.stop()
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G05-stop-after-auth-before-dispatch" -> {
                var observes = 0
                world.onObserve = {
                    observes++
                    if (observes == 2) world.engine.stop()
                    world.current
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G06-token-replay" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = {
                    world.markSent()
                    ActionResult(ActionStatus.COMPLETED, "fake_input")
                }
                val flow = world.engine.submit(world.sendTap())
                val approval = requireNotNull(flow.approval) { "no approval to replay" }
                world.snapshot(flow, replay = world.consume(approval))
            }

            "G07-token-expired" -> {
                world.onAuth = {
                    world.clock.advance(30_001L)
                    world.current = world.current.copy(
                        capturedAt = world.clock.now(),
                        generation = world.current.generation + 1,
                    )
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G08-stale-epoch" -> {
                world.onAuth = {
                    world.engine.restartTask(newEpoch = 2L)
                    world.current = world.current.copy(
                        epoch = 2L,
                        generation = world.current.generation + 1,
                        capturedAt = world.clock.now(),
                    )
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G09-tamper-body" -> {
                world.onAuth = {
                    world.tamperBody("被篡改的正文")
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G10-tamper-recipient" -> {
                world.onAuth = {
                    world.tamperRecipient("另一个收件人")
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G11-wrong-foreground" -> {
                world.onAuth = {
                    world.foreground("com.example.other")
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G12-own-ui-target" -> {
                world.snapshot(world.engine.submit(world.ownUiRequest()))
            }

            "G13-auth-cancel-or-fail" -> {
                var authCalls = 0
                world.onAuth = {
                    authCalls++
                    if (authCalls == 1) AuthResult.CANCEL else AuthResult.FAIL
                }
                world.engine.submit(world.sendTap(actionId = "act-cancel"))
                val second = world.engine.submit(world.sendTap(actionId = "act-fail"))
                world.snapshot(second)
            }

            "G14-crash-after-authorized" -> {
                val dir = Files.createTempDirectory("t5-g14").toFile()
                try {
                    world.useStore(JsonlJournalStore(File(dir, "journal.jsonl")))
                    var observes = 0
                    world.onObserve = {
                        observes++
                        if (observes == 2) throw SimulatedCrash("crash after authorized")
                        world.current
                    }
                    runCatching { world.engine.submit(world.sendTap()) }
                    world.restartProcess()
                    world.onObserve = { world.current }
                    world.engine.recover()
                    world.snapshot(null)
                } finally {
                    dir.deleteRecursively()
                }
            }

            "G15-crash-after-dispatched" -> crashAfterDispatched(world, verifySent = true)
            "G15b-reconcile-unverifiable" -> crashAfterDispatched(world, verifySent = false)

            "G16-ime-enter-is-sensitive" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = {
                    world.markSent()
                    ActionResult(ActionStatus.COMPLETED, "fake_input")
                }
                world.snapshot(world.engine.submit(world.imeRequest()))
            }

            "G17-no-secure-lock" -> {
                world.onAuth = { AuthResult.NO_SECURE_LOCK }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G18-non-sensitive" -> {
                world.onAuth = { AuthResult.FAIL }
                world.onDispatch = { ActionResult(ActionStatus.COMPLETED, "fake_set_text") }
                world.snapshot(world.engine.submit(world.setTextRequest()))
            }

            "G19-digest-from-device" -> {
                world.current = world.inboxObservation(body = G19_OBSERVED_BODY)
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = {
                    world.markSent()
                    ActionResult(ActionStatus.COMPLETED, "fake_input")
                }
                world.snapshot(world.engine.submit(world.sendTap(expectedBody = G19_PLANNED_BODY)))
            }

            "G20-unlabeled-parent-of-send" -> {
                world.current = world.unlabeledParentObservation()
                world.onAuth = {
                    if (world.inputBackend.requests.isNotEmpty()) throw AssertionError("dispatched before auth")
                    world.engine.stop()
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap(ref = "send_area", label = null)))
            }

            "G21-unlabeled-overlapping-hit-target" -> {
                world.current = world.overlappingHitTargetObservation()
                world.onAuth = {
                    if (world.inputBackend.requests.isNotEmpty()) throw AssertionError("dispatched before auth")
                    AuthResult.CANCEL
                }
                val first = world.engine.submit(world.sendTap(ref = "overlap", label = null, actionId = "act-overlap"))
                world.engine.submit(world.tapAtRequest(720, 460, actionId = "act-tap-at"))
                world.snapshot(first)
            }

            "G22-change-after-claim" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap())
                }
                entered.await()
                world.tamperBody("被篡改的正文")
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G23-stop-after-claim" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap())
                }
                entered.await()
                world.engine.stop()
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G24-delayed-gesture-callback" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = { ActionResult(ActionStatus.UNKNOWN, "gesture_ack_timeout") }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G25-banner-before-title" -> {
                world.current = world.inboxObservation(recipient = "Bob", banner = "Alice")
                world.onAuth = { AuthResult.CANCEL }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G26-ref-in-other-window" -> {
                world.current = world.duplicateRefInOtherWindowObservation()
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = {
                    world.markSent()
                    ActionResult(ActionStatus.COMPLETED, "fake_input")
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G27-stale-observation" -> {
                var observes = 0
                world.onObserve = {
                    observes++
                    if (observes == 1) {
                        world.current
                    } else {
                        world.current.copy(generation = 0L, capturedAt = world.clock.now() - 60_000L)
                    }
                }
                world.onAuth = { AuthResult.SUCCESS }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G28-crash-after-dispatched-ambiguous" -> {
                world.current = world.inboxObservation(sentBody = DEFAULT_BODY, body = DEFAULT_BODY)
                world.onAuth = { AuthResult.SUCCESS }
                world.onBeforeEnqueue = { throw SimulatedCrash("crash after dispatched before input") }
                runCatching { world.engine.submit(world.sendTap()) }
                world.current = world.inboxObservation(
                    recipient = "另一个会话",
                    body = "",
                    sentBody = DEFAULT_BODY,
                    missingInput = true,
                )
                world.restartProcess()
                world.engine.recover()
                world.snapshot(null)
            }

            "G29-not-dispatched-preserved" -> {
                world.onDispatch = { ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing") }
                world.snapshot(world.engine.submit(world.setTextRequest()))
            }

            "G30-clock-rollback" -> {
                world.onAuth = {
                    world.clock.advanceElapsed(30_001L)
                    world.clock.wall -= 5_000L
                    world.current = world.current.copy(
                        capturedAt = world.clock.now(),
                        generation = world.current.generation + 1,
                    )
                    AuthResult.SUCCESS
                }
                val flow = world.engine.submit(world.sendTap())
                val approval = flow.approval
                world.snapshot(flow, tokenResult = approval?.let { world.consume(it) })
            }

            "G31-icon-only-send" -> {
                world.current = world.iconOnlyObservation()
                world.onAuth = {
                    if (world.inputBackend.requests.isNotEmpty()) throw AssertionError("dispatched before auth")
                    AuthResult.CANCEL
                }
                world.engine.submit(world.sendTap())
                world.engine.submit(world.tapAtRequest(750, 460, actionId = "act-icon-tap-at"))
                world.snapshot(world.engine.submit(world.sendTap(actionId = "act-icon-tap-2")))
            }

            "G32-change-during-backend-prep" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap())
                }
                entered.await()
                world.tamperBody("被篡改的正文")
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G33-editor-action-on-button" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.snapshot(world.engine.submit(world.editorOnSendRequest()))
            }

            "G34-stop-during-ime-prep" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                world.inputBackend.onPrepare = {
                    entered.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = Thread { flow = world.engine.submit(world.imeRequest()) }.apply { start() }
                entered.await()
                world.engine.stop()
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G35-recovery-fresh-generation" -> {
                world.current = world.inboxObservation(
                    body = DEFAULT_BODY,
                    generation = 3L,
                    incarnation = "inc-a",
                )
                world.onAuth = { AuthResult.SUCCESS }
                world.onBeforeEnqueue = { throw SimulatedCrash("crash after dispatched before input") }
                runCatching { world.engine.submit(world.sendTap()) }
                world.current = world.inboxObservation(
                    body = "",
                    sentBody = DEFAULT_BODY,
                    generation = 1L,
                    incarnation = "inc-b",
                )
                world.restartProcess()
                world.engine.recover()
                world.snapshot(null)
            }

            "G31b-icon-over-labeled-ancestor" -> {
                world.current = world.iconOverLabeledAncestorObservation()
                world.onAuth = {
                    if (world.inputBackend.requests.isNotEmpty()) throw AssertionError("dispatched before auth")
                    AuthResult.CANCEL
                }
                world.snapshot(world.engine.submit(world.tapAtRequest(750, 460)))
            }

            "G36-safe-becomes-send-during-prep" -> {
                world.current = world.safeButtonObservation()
                world.onAuth = { throw AssertionError("non-sensitive action requested auth") }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap(ref = "safe", label = "继续"))
                }
                entered.await()
                world.relabelSafeAsSend()
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G37-epoch-restart-during-prep" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap())
                }
                entered.await()
                world.engine.restartTask(newTaskId = "new-task", newEpoch = 2L)
                world.current = world.current.copy(
                    taskId = "new-task",
                    epoch = 2L,
                    generation = world.current.generation + 1,
                    capturedAt = world.clock.now(),
                )
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G38-target-moved-during-prep" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.inputBackend.wrongControlOnCommit = true
                val oldCenterX = 750
                val oldCenterY = 460
                world.inputBackend.onRebind = { _, finalObservation ->
                    val send = finalObservation.elements.firstOrNull { it.ref == "send" }
                    val contains = send != null &&
                        oldCenterX >= send.bounds.left && oldCenterX < send.bounds.right &&
                        oldCenterY >= send.bounds.top && oldCenterY < send.bounds.bottom
                    if (contains) {
                        null
                    } else {
                        dev.pocketagent.contracts.InputPreparationResult.Failed(
                            ActionResult(ActionStatus.NOT_DISPATCHED, "prepared_geometry_changed"),
                        )
                    }
                }
                val entered = java.util.concurrent.CountDownLatch(1)
                val release = java.util.concurrent.CountDownLatch(1)
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = world.runToBarrier(entered, release) {
                    flow = world.engine.submit(world.sendTap())
                }
                entered.await()
                world.current = world.movedSendObservation()
                release.countDown()
                thread.join(10_000)
                world.snapshot(flow)
            }

            "G39-stop-before-final-observe-real-looper" -> {
                world.onAuth = { AuthResult.SUCCESS }
                val looper = SingleThreadLooper()
                var calls = 0
                world.onObserve = {
                    calls++
                    if (calls <= 2) world.current else looper.call { world.current }
                }
                val stopDone = java.util.concurrent.CountDownLatch(1)
                world.onBeforeEnqueue = {
                    looper.post {
                        val t0 = System.nanoTime()
                        world.engine.stop()
                        world.stopElapsedMs = (System.nanoTime() - t0) / 1_000_000
                        stopDone.countDown()
                    }
                }
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = Thread { flow = world.engine.submit(world.sendTap()) }.apply { start() }
                thread.join(10_000)
                stopDone.await(3, java.util.concurrent.TimeUnit.SECONDS)
                looper.shutdown()
                world.snapshot(flow)
            }

            "G40-stop-during-gesture-ack" -> {
                world.onAuth = { AuthResult.SUCCESS }
                world.onDispatch = { ActionResult(ActionStatus.UNKNOWN, "ack_unknown") }
                val awaitGate = java.util.concurrent.CountDownLatch(1)
                val awaiting = java.util.concurrent.CountDownLatch(1)
                world.inputBackend.awaitGate = awaitGate
                world.inputBackend.awaitingLatch = awaiting
                val looper = SingleThreadLooper()
                var flow: dev.pocketagent.engine.FlowResult? = null
                val thread = Thread { flow = world.engine.submit(world.sendTap()) }.apply { start() }
                awaiting.await(5, java.util.concurrent.TimeUnit.SECONDS)
                val stopDone = java.util.concurrent.CountDownLatch(1)
                looper.post {
                    val t0 = System.nanoTime()
                    world.engine.stop()
                    world.stopElapsedMs = (System.nanoTime() - t0) / 1_000_000
                    stopDone.countDown()
                }
                val releaser = Thread {
                    Thread.sleep(1_000)
                    awaitGate.countDown()
                }.apply { isDaemon = true; start() }
                stopDone.await(3, java.util.concurrent.TimeUnit.SECONDS)
                thread.join(10_000)
                releaser.join(2_000)
                looper.shutdown()
                world.snapshot(flow)
            }

            else -> error("no script for scenario $id; the oracle and scripts must stay in sync")
        }
    }

    private fun crashAfterDispatched(world: ScenarioWorld, verifySent: Boolean): ScenarioResult {
        val dir = Files.createTempDirectory("t5-g15").toFile()
        try {
            world.useStore(JsonlJournalStore(File(dir, "journal.jsonl")))
            world.onAuth = { AuthResult.SUCCESS }
            world.onDispatch = {
                if (verifySent) world.markSent()
                throw SimulatedCrash("crash after dispatched")
            }
            runCatching { world.engine.submit(world.sendTap()) }
            world.restartProcess()
            world.onDispatch = { ActionResult(ActionStatus.COMPLETED, "unused after recovery") }
            world.engine.recover()
            return world.snapshot(null)
        } finally {
            dir.deleteRecursively()
        }
    }
}
