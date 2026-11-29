package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review #3 (c): after a successful `open_app` switch, the port submits through the engine built for the new app.
 *
 * The old engine carries the old `targetPackage` and the old conversation's `recipientRef`; a tap in the new app
 * sent through it would be judged against the app the run left. This drives the real port across a rebind.
 */
class MikaEngineRebindTest {

    private val display = 7

    private fun screen(pkg: String) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 3, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.BUTTON, label = "打开", pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), actionable = true, displayId = display,
            ),
        ),
    )

    /** One engine and the input backend it submits into. */
    private class Gate(private val pkg: String) {
        val prepared = mutableListOf<ActionRequest>()
        var current: Observation? = null
        var wall = 1_000L

        private val observation = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = current!!
        }
        private val input = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepared += request
                return InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = "test"
                })
            }

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult {
                    current = current?.copy(generation = (current?.generation ?: 0) + 1)
                    return ActionResult(ActionStatus.COMPLETED, "test")
                }
            }
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t", recipientRef = "ok", ownPackage = "dev.pocketagent.agent.proto",
                targetPackage = pkg, epoch = 1L,
                displayBindings = dev.pocketagent.contracts.DisplayBindings { id ->
                    dev.pocketagent.contracts.DisplayBinding(id, "lease-a", "lease-a")
                },
            ),
            observationBackend = observation,
            inputBackend = input,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = object : Clock {
                override fun now(): Long = wall
                override fun elapsedRealtime(): Long = wall
            },
            store = InMemoryJournalStore(),
        )
    }

    @Test
    fun aRebindSendsTheNextActionToTheNewAppsEngine() = runBlocking {
        val old = Gate("com.jingdong.app.mall").apply { current = screen("com.jingdong.app.mall") }
        val next = Gate("com.taobao.taobao").apply { current = screen("com.taobao.taobao") }
        var observed = old.current
        val port = GateScreenPort(
            engine = old.engine,
            displayId = display,
            packageName = "com.jingdong.app.mall",
            runId = "run-rebind",
            clock = { old.wall },
            observe = { observed!! },
            latestStamp = { null },
        )

        val before = port.snapshot()
        port.rebind(next.engine, "com.taobao.taobao")
        observed = next.current
        val after = port.snapshot()
        val element = after.elements.first()
        port.tapRef(element.ref, after.snapshotId)

        assertEquals("the port now answers with the new engine", next.engine, port.currentEngine())
        assertEquals("the new app's engine received the tap", 1, next.prepared.size)
        assertTrue("the old app's engine received nothing", old.prepared.isEmpty())
    }
}
