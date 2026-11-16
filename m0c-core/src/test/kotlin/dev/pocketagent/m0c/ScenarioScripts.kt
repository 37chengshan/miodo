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
                    AuthResult.SUCCESS
                }
                world.snapshot(world.engine.submit(world.sendTap()))
            }

            "G08-stale-epoch" -> {
                world.onAuth = {
                    world.engine.restartTask(newEpoch = 2L)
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
