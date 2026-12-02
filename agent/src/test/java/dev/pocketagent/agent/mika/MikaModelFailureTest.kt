package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.FailureCode
import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.agent.mikaEndingOf
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V-28: a model failure on the Mika path says which provider cause it was, and a lone transient timeout retries once.
 *
 * Before this, `mikaEndingOf` mapped every `FailKind.Model` to the generic `MODEL_FAILED`, so a rejected key, a 429,
 * a 5xx and an unreachable service all showed "the model service could not answer" — the same card with four
 * different next steps behind it.
 */
class MikaModelFailureTest {

    private val display = 7
    private val pkg = "com.android.settings"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "设置", pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /** Throws [failure] on every call until [succeedOn] is reached, then answers [answer]. */
    private class Failing(
        private val failure: Throwable,
        private val succeedOn: Int? = null,
        private val answer: String = "完成",
    ) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        var calls = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            calls++
            if (succeedOn == calls) {
                return ModelReply(listOf(Part.Text(answer)), StopReason.EndTurn, null)
            }
            throw failure
        }
    }

    private fun options(world: MikaCardLedgerTest.World, model: ChatModel) = MikaRun.Options(
        runId = "run-model", goal = "打开设置", app = "设置", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 13,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
    )

    private fun run(
        error: Throwable,
        succeedOn: Int? = null,
    ): Pair<MikaRun.Finished, Failing> = runBlocking {
        val model = Failing(error, succeedOn)
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val ending = MikaRun(options(world, model), TaskRunLedger()).runInline()
        ending to model
    }

    private fun handback(ending: MikaRun.Finished): LoopResult.HandedBack {
        assertTrue("the run must not pretend it finished", ending.status is MikaTaskState.Failed)
        return mikaEndingOf(ending) as LoopResult.HandedBack
    }

    @Test
    fun aRejectedKeyIsModelAuthNotAGenericFailure() {
        val (ending, model) = run(ModelError.Auth())
        assertEquals("a 401 is not retried", 1, model.calls)
        assertEquals(FailureCode.ModelAuth, (ending.status as MikaTaskState.Failed).code)
        val back = handback(ending)
        assertEquals(LoopHandback.MODEL_KEY, back.reason)
        assertEquals(TextKey.ReasonModelKey, LoopOutcome.reasonKey(back.reason))
    }

    @Test
    fun aRateLimitIsModelRateLimited() {
        val (ending, model) = run(ModelError.RateLimited(1_000))
        assertTrue("429 gets one retry before giving up", model.calls >= 2)
        assertEquals(FailureCode.ModelRateLimited, (ending.status as MikaTaskState.Failed).code)
        val back = handback(ending)
        assertEquals(LoopHandback.MODEL_RATE, back.reason)
        assertEquals(TextKey.ReasonModelRate, LoopOutcome.reasonKey(back.reason))
    }

    @Test
    fun aFiveHundredIsModelServer() {
        val (ending, model) = run(ModelError.Server(503))
        assertEquals("a 5xx follows Mika RetryPolicy(maxRetries = 3) -> 4 total attempts", 4, model.calls)
        assertEquals(FailureCode.ModelServer, (ending.status as MikaTaskState.Failed).code)
        val back = handback(ending)
        assertEquals(LoopHandback.MODEL_SERVER, back.reason)
        assertEquals(TextKey.ReasonModelServer, LoopOutcome.reasonKey(back.reason))
    }

    @Test
    fun aTimeoutIsModelUnreachableAndStopsAfterOneRetry() {
        val (ending, model) = run(ModelError.Network())
        assertEquals("transient network failures follow Mika RetryPolicy(maxRetries = 3) -> 4 total attempts", 4, model.calls)
        assertEquals(FailureCode.ModelUnreachable, (ending.status as MikaTaskState.Failed).code)
        val back = handback(ending)
        assertEquals(LoopHandback.MODEL_UNREACHABLE, back.reason)
        assertEquals(TextKey.ReasonModelUnreachable, LoopOutcome.reasonKey(back.reason))
        assertNotEquals("not the old generic sentence", LoopHandback.MODEL_FAILED, back.reason)
    }

    @Test
    fun aSingleTimeoutThatThenSuccessesContinuesTheTask() = runBlocking {
        val model = Failing(ModelError.Network(), succeedOn = 2)
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val ending = MikaRun(options(world, model), TaskRunLedger()).runInline()
        assertEquals(2, model.calls)
        assertEquals("完成", (ending.status as MikaTaskState.Succeeded).answer)
    }
}
