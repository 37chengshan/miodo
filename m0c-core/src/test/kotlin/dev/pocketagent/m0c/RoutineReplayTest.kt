package dev.pocketagent.m0c

import dev.pocketagent.routines.ReplayHost
import dev.pocketagent.routines.ReplayNode
import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineOutcome
import dev.pocketagent.routines.RoutineReplay
import dev.pocketagent.routines.RoutineStep
import dev.pocketagent.routines.RoutineStopReason
import dev.pocketagent.routines.RoutineTarget
import dev.pocketagent.routines.Submitted
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4b: replaying a route, and every way it must refuse to.
 *
 * The fakes here model the two things a real replay depends on: a screen that can be wrong, and a gate that can say
 * "no" or "ask the owner".
 */
class RoutineReplayTest {

    private fun node(label: String, x: Double = 0.5, y: Double = 0.5) =
        ReplayNode(null, "button", label, "ref-$label", x, y)

    /** A host whose screen is whatever the test says, and which records every action the replay asked the gate for. */
    private class FakeHost(
        private val screens: MutableList<List<ReplayNode>?>,
    ) : ReplayHost {
        val submitted = mutableListOf<Triple<String, String?, String?>>()
        val gateAnswers = ArrayDeque<Submitted>()
        var afterAction: List<ReplayNode>? = null

        override fun observe(): List<ReplayNode>? =
            if (screens.size > 1) screens.removeAt(0) else screens.first()

        override fun submit(node: ReplayNode?, action: String, text: String?, generation: Long): Submitted {
            submitted += Triple(action, text, node?.label)
            afterAction?.let { screens[0] = it }
            return gateAnswers.removeFirstOrNull() ?: Submitted.Done
        }
    }

    private fun route(vararg steps: RoutineStep, params: List<String> = emptyList()) = Routine(
        id = "r1",
        name = "发消息",
        appPackage = "com.tencent.mm",
        targetTitle = "发消息",
        steps = steps.toList(),
        params = params,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun run(replay: RoutineReplay, maxTurns: Int = 60): RoutineOutcome {
        var turns = 0
        while (!replay.isDone && turns < maxTurns) {
            replay.turn()
            turns++
        }
        return replay.outcome ?: error("the replay never finished in $maxTurns turns")
    }

    @Test
    fun `a route whose screen is as recorded runs every step`() {
        val host = FakeHost(mutableListOf(listOf(node("发送"), node("取消"))))
        val replay = RoutineReplay(
            route(RoutineStep("tap", RoutineTarget("", "发送", null))),
            emptyMap(),
            host,
        )
        assertEquals(RoutineOutcome.Completed(1), run(replay))
        assertEquals(listOf(Triple("tap", null, "发送")), host.submitted)
    }

    /** The whole point of the design: a screen that is not the recorded one stops the run instead of tapping anyway. */
    @Test
    fun `a screen without the recorded element stops the replay and names the step`() {
        val host = FakeHost(mutableListOf(listOf(node("搜索"), node("聊天"))))
        val replay = RoutineReplay(
            route(
                RoutineStep("tap", RoutineTarget("", "搜索", null)),
                RoutineStep("tap", RoutineTarget("", "发送", null)),
            ),
            emptyMap(),
            host,
        )
        val outcome = run(replay)
        assertTrue(outcome is RoutineOutcome.Stopped)
        assertEquals(RoutineStopReason.TARGET_MISSING, (outcome as RoutineOutcome.Stopped).reason)
        assertEquals(1, outcome.step, "the second step is the one that could not find its target")
        assertEquals(1, host.submitted.size, "the first step ran; the second must not have tapped anything")
    }

    @Test
    fun `a step that dispatched but left the wrong screen stops at the expectation check`() {
        val host = FakeHost(mutableListOf(listOf(node("发送"))))
        // The send screen should be followed by a chat page reading "已发送"; instead the app is still on the field.
        host.afterAction = listOf(node("输入框"))
        val replay = RoutineReplay(
            route(
                RoutineStep(
                    action = "tap",
                    target = RoutineTarget("", "发送", null),
                    expect = listOf("已发送"),
                ),
            ),
            emptyMap(),
            host,
        )
        val outcome = run(replay)
        assertTrue(outcome is RoutineOutcome.Stopped)
        assertEquals(RoutineStopReason.EXPECTATION_MISSING, (outcome as RoutineOutcome.Stopped).reason)
    }

    @Test
    fun `an expectation that holds lets the next step run`() {
        val host = FakeHost(
            mutableListOf(listOf(node("发送"))),
        )
        host.afterAction = listOf(node("已发送"), node("返回"))
        val replay = RoutineReplay(
            route(
                RoutineStep("tap", RoutineTarget("", "发送", null), expect = listOf("已发送")),
                RoutineStep("tap", RoutineTarget("", "返回", null)),
            ),
            emptyMap(),
            host,
        )
        assertEquals(RoutineOutcome.Completed(2), run(replay))
    }

    /**
     * A replay must not be a way around the gate. The fake gate says "the owner must approve"; the replay must stop
     * there, whatever the following steps are, because approving on the owner's behalf is the one thing a saved route
     * may never do.
     */
    @Test
    fun `a sensitive step that needs the owner stops the replay`() {
        val host = FakeHost(mutableListOf(listOf(node("立即购买"))))
        host.gateAnswers.addLast(Submitted.AwaitingOwner)
        val replay = RoutineReplay(
            route(
                RoutineStep("tap", RoutineTarget("", "立即购买", null)),
                RoutineStep("tap", RoutineTarget("", "确认支付", null)),
            ),
            emptyMap(),
            host,
        )
        val outcome = run(replay)
        assertTrue(outcome is RoutineOutcome.Stopped)
        assertEquals(RoutineStopReason.NEEDS_APPROVAL, (outcome as RoutineOutcome.Stopped).reason)
        assertEquals(0, outcome.step)
    }

    @Test
    fun `a refusal from the gate stops the replay`() {
        val host = FakeHost(mutableListOf(listOf(node("发送"))))
        host.gateAnswers.addLast(Submitted.Refused("target is sensitive"))
        val replay = RoutineReplay(route(RoutineStep("tap", RoutineTarget("", "发送", null))), emptyMap(), host)
        val outcome = run(replay)
        assertEquals(RoutineStopReason.GATE_REFUSED, (outcome as RoutineOutcome.Stopped).reason)
    }

    @Test
    fun `a missing parameter stops before typing a blank`() {
        val host = FakeHost(mutableListOf(listOf(node("收件人"))))
        val replay = RoutineReplay(
            route(RoutineStep("type", RoutineTarget("", "收件人", null), text = "{{recipient}}")).copy(params = listOf("recipient")),
            emptyMap(),
            host,
        )
        val outcome = run(replay)
        assertEquals(RoutineStopReason.PARAMETER_MISSING, (outcome as RoutineOutcome.Stopped).reason)
        assertTrue(host.submitted.isEmpty(), "nothing was typed")
    }

    @Test
    fun `a supplied parameter is typed into the recorded field`() {
        val host = FakeHost(mutableListOf(listOf(node("收件人"))))
        val replay = RoutineReplay(
            route(RoutineStep("type", RoutineTarget("", "收件人", null), text = "{{recipient}}")),
            mapOf("recipient" to "妈妈"),
            host,
        )
        assertEquals(RoutineOutcome.Completed(1), run(replay))
        assertEquals(Triple("type", "妈妈", "收件人"), host.submitted.single())
    }

    @Test
    fun `one stale observation is retried once and then succeeds`() {
        val host = FakeHost(mutableListOf(listOf(node("发送"))))
        host.gateAnswers.addLast(Submitted.Stale)
        host.gateAnswers.addLast(Submitted.Done)
        val replay = RoutineReplay(route(RoutineStep("tap", RoutineTarget("", "发送", null))), emptyMap(), host)
        assertEquals(RoutineOutcome.Completed(1), run(replay))
        assertEquals(2, host.submitted.size)
    }

    @Test
    fun `a screen that keeps moving is a stop, not a loop`() {
        val host = FakeHost(mutableListOf(listOf(node("发送"))))
        repeat(4) { host.gateAnswers.addLast(Submitted.Stale) }
        val replay = RoutineReplay(route(RoutineStep("tap", RoutineTarget("", "发送", null))), emptyMap(), host)
        val outcome = run(replay)
        assertTrue(outcome is RoutineOutcome.Stopped)
        assertEquals(2, host.submitted.size, "one retry only")
    }

    @Test
    fun `a screen that is not ready is waited through, and then given up on`() {
        val host = FakeHost(mutableListOf<List<ReplayNode>?>(null, null, null, listOf(node("发送"))))
        val replay = RoutineReplay(
            route(RoutineStep("tap", RoutineTarget("", "发送", null))),
            emptyMap(),
            host,
            waitTurns = 10,
        )
        assertEquals(RoutineOutcome.Completed(1), run(replay), "a loading page is not a wrong page")
    }

    @Test
    fun `a screen that never arrives is a stop`() {
        val host = FakeHost(mutableListOf<List<ReplayNode>?>(null))
        val replay = RoutineReplay(
            route(RoutineStep("tap", RoutineTarget("", "发送", null))),
            emptyMap(),
            host,
            waitTurns = 5,
        )
        assertEquals(RoutineStopReason.TARGET_MISSING, (run(replay) as RoutineOutcome.Stopped).reason)
        assertTrue(host.submitted.isEmpty())
    }

    @Test
    fun `back and scroll act on the screen and need no target`() {
        val host = FakeHost(mutableListOf(listOf(node("随便什么"))))
        val replay = RoutineReplay(
            route(RoutineStep("back"), RoutineStep("scroll")),
            emptyMap(),
            host,
        )
        assertEquals(RoutineOutcome.Completed(2), run(replay))
        assertEquals(listOf("back", "scroll"), host.submitted.map { it.first })
    }

    @Test
    fun `an ambiguous screen stops rather than choosing`() {
        val host = FakeHost(mutableListOf(listOf(node("发送", x = 0.2), node("发送", x = 0.8))))
        val replay = RoutineReplay(route(RoutineStep("tap", RoutineTarget("", "发送", null))), emptyMap(), host)
        assertEquals(RoutineStopReason.TARGET_AMBIGUOUS, (run(replay) as RoutineOutcome.Stopped).reason)
        assertTrue(host.submitted.isEmpty(), "two identical buttons and no evidence is a stop")
    }

    @Test
    fun `a stop is charged to the ledger and a success clears the streak`() {
        val failed = route(RoutineStep("tap", RoutineTarget("", "发送", null)))
            .recordRun(succeeded = false, stepIndex = 0, reason = RoutineStopReason.TARGET_MISSING, nowMs = 5L)
        assertEquals(1, failed.failuresInARow)
        assertFalse(failed.stale)

        val twice = failed.recordRun(succeeded = false, stepIndex = 2, reason = RoutineStopReason.TARGET_MISSING, nowMs = 6L)
        assertTrue(twice.stale, "two stops in a row is a route that no longer fits the app")
        assertEquals(2, twice.lastStopStep)

        val recovered = twice.recordRun(succeeded = true, stepIndex = null, reason = null, nowMs = 7L)
        assertFalse(recovered.stale, "one success means the app moved back, so the route is offered again")
        assertEquals(0, recovered.failuresInARow)
    }
}
