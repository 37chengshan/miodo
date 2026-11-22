package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07a: the run state's own rules — a switch keeps the screen and drops the refs, a failure keeps what was
 * verified, and a stalled app starts counting again after a switch.
 */
class CrossAppRunStateTest {

    private val weatherPkg = "com.eg.weather"
    private val wechatPkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L

    private val weather = Subtask(title = "查天气", app = "天气", pkg = weatherPkg, produces = SlotName("weather"))
    private val wechat = Subtask(
        title = "发给妈妈",
        app = "微信",
        pkg = wechatPkg,
        needs = listOf(SlotNeed(SlotName("weather"), SlotShape.NUMBER)),
    )

    private fun state(vararg steps: Subtask) = CrossAppRunState(
        runId = "run-1",
        subtasks = steps.toList(),
        allowed = AllowedApps(listOf(weatherPkg, wechatPkg).toSet()),
        displayId = 33,
        now = { now },
    )

    private fun fact(pkg: String, text: String, stamp: String = "g1", run: String = "run-1") = ObservedFact(
        runId = run, sourcePkg = pkg, text = text, stamp = stamp, observedAt = now,
    )

    @Test
    fun plannedSwitchKeepsLeaseButDoesNotCarryOldRef() = runBlocking {
        val state = state(weather, wechat)
        state.observeScreen(weatherPkg, setOf("temp", "city"))
        assertEquals("a ref from the observed screen is usable", "temp", state.resolveRef("temp"))

        val result = state.advance(
            StepReport(weather, claimed = mapOf(SlotName("weather") to "18")),
            listOf(fact(weatherPkg, "18°C")),
        )
        val next = result as HandoffResult.Next

        // The display is the one the run already holds — a switch is not a new screen lease.
        assertEquals("the switch keeps the display", 33, next.displayId)
        assertTrue("and the caller must observe again before acting", next.freshObservation)
        // The refs from the old app's screen are gone: the app in front changed, so they name nothing.
        assertNull("an old ref is not usable after a switch", state.resolveRef("temp"))
        assertNull(state.resolveRef("city"))

        // Once the new screen is observed, its own refs work — and only its own.
        state.observeScreen(wechatPkg, setOf("send"))
        assertEquals("send", state.resolveRef("send"))
        assertNull("a ref from the old app cannot come back", state.resolveRef("temp"))
    }

    @Test
    fun failureKeepsVerifiedFirstStep() = runBlocking {
        val state = state(weather, wechat)
        // Step one produced a verified value.
        val first = state.advance(
            StepReport(weather, claimed = mapOf(SlotName("weather") to "18°C 多云")),
            listOf(fact(weatherPkg, "18°C 多云")),
        )
        assertTrue(first is HandoffResult.Next)
        assertEquals(mapOf("weather" to "18°C 多云"), state.verified())

        // Step two's effect is unknown (a send whose outcome could not be confirmed). The run must not lose the
        // value it already verified, and must not retry the send blindly.
        val failed = state.advance(
            StepReport(wechat, effectConfirmed = false),
            emptyList(),
        ) as HandoffResult.Failed

        assertEquals("the verified value is kept", mapOf("weather" to "18°C 多云"), failed.verified)
        assertTrue("an unconfirmed effect is for reconciliation, not a retry", failed.reconcile)
    }

    @Test
    fun perAppNoProgressResetsOnSwitch() = runBlocking {
        val state = state(weather, wechat)
        repeat(3) { state.noteNoProgress() }
        assertEquals("three reads with nothing new", 3, state.noProgressOnApp)

        val result = state.advance(
            StepReport(weather, claimed = mapOf(SlotName("weather") to "18")),
            listOf(fact(weatherPkg, "18°C")),
        ) as HandoffResult.Next
        assertTrue("this advance switched apps", result.freshObservation)
        assertEquals("a new app starts counting from zero", 0, state.noProgressOnApp)
    }

    @Test
    fun aStepForAnotherAppDoesNotStayTheCurrentApp() = runBlocking {
        // The bookkeeping the reset depends on: after a switch the state knows it is looking at the new app.
        val state = state(weather, wechat)
        state.advance(StepReport(weather), emptyList())
        assertEquals(wechatPkg, state.currentPkg)
        assertNotEquals(weatherPkg, state.currentPkg)

        // A single-app plan that finishes says so, and does not pretend there is a step left.
        val single = state(weather)
        assertTrue(single.advance(StepReport(weather), emptyList()) is HandoffResult.Done)
    }
}
