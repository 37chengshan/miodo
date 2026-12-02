package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.agent.mikaEndingOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * F5C item 7: a Mika run that ended because the model failed, or because it spent its step budget, or because the
 * loop gave up, says so — and none of them says "the phone refused this step".
 *
 * The measured defect (F7 attempt 4): two model calls failed (`Network` after 34.5 s, `BadResponse` after 12.9 s),
 * the loop ended, and `DisplayRun.runMika` mapped every `TaskState.Failed` to `LoopHandback.ENGINE`. The card read
 * 「手机不肯执行这一步」 — the phone had refused nothing; the provider had.
 *
 * The assertion is on [mikaEndingOf], which is the exact function `runMika` returns through.
 */
class MikaEndingReasonTest {

    private fun ending(state: MikaTaskState, reason: String? = null) =
        MikaRun.Finished(
            runId = "run-end", status = state,
            answer = (state as? MikaTaskState.Succeeded)?.answer,
            reason = reason, stoppedAtMs = null, actions = emptyList(),
        )

    private fun handback(state: MikaTaskState, reason: String? = null): LoopResult.HandedBack =
        mikaEndingOf(ending(state, reason)) as LoopResult.HandedBack

    @Test
    fun aModelFailureIsNotAGateRefusal() {
        val result = handback(MikaTaskState.Failed("连接模型服务失败", FailKind.Model))
        assertEquals("a model call that failed has its own code", LoopHandback.MODEL_FAILED, result.reason)
        assertNotEquals("and it is not the gate's refusal", LoopHandback.ENGINE, result.reason)
        assertEquals("the loop's own word travels as the detail", "连接模型服务失败", result.detail)
    }

    @Test
    fun aStepBudgetEndingIsNotAGateRefusal() {
        val result = handback(MikaTaskState.Failed("已达到 40 步上限,任务没有完成。", FailKind.StepLimit))
        assertEquals("a spent step budget has its own code", LoopHandback.STEP_BUDGET, result.reason)
        assertNotEquals("and it is not the gate's refusal", LoopHandback.ENGINE, result.reason)
    }

    @Test
    fun aLoopThatGaveUpIsNotAGateRefusal() {
        val result = handback(MikaTaskState.Failed("做不成", FailKind.GaveUp))
        assertEquals("the loop stopping itself has its own code", LoopHandback.LOOP_GAVE_UP, result.reason)
        assertNotEquals("and it is not the gate's refusal", LoopHandback.ENGINE, result.reason)
    }

    @Test
    fun aGuardStopIsALoopEndingNotAModelFailure() {
        // A guard firing is the loop's own decision about the screen, so it is not the model's fault either.
        val result = handback(MikaTaskState.Failed("已安全停止(no_progress)", FailKind.Guard))
        assertEquals(LoopHandback.LOOP_GAVE_UP, result.reason)
    }

    @Test
    fun allThreeCodesAndTheGateRefusalAreDistinct() {
        val codes = setOf(LoopHandback.MODEL_FAILED, LoopHandback.STEP_BUDGET, LoopHandback.LOOP_GAVE_UP, LoopHandback.ENGINE)
        assertEquals("four facts, four codes", 4, codes.size)
    }

    @Test
    fun everyNewCodeHasItsOwnSentence() {
        // A code with no sentence ships English to a Chinese phone (or the reverse); NoHardCodedCopyTest only knows
        // about string literals, so the table itself is checked here.
        val keys = listOf(
            LoopHandback.MODEL_FAILED to TextKey.ReasonModelFailed,
            LoopHandback.STEP_BUDGET to TextKey.ReasonStepBudget,
            LoopHandback.LOOP_GAVE_UP to TextKey.ReasonLoopGaveUp,
        )
        keys.forEach { (code, key) -> assertEquals("$code maps to its own key", key, LoopOutcome.reasonKey(code)) }
        assertEquals("three different sentences", 3, keys.map { it.second }.toSet().size)
        assertNotEquals(
            "and none of them is the gate's own sentence",
            TextKey.ReasonEngine,
            keys.map { LoopOutcome.reasonKey(it.first) }.toSet().singleOrNull(),
        )
    }

    @Test
    fun aSucceededRunStillAnswers() {
        val done = mikaEndingOf(ending(MikaTaskState.Succeeded("价格是 ¥4499")))
        assertEquals(LoopResult.Done("价格是 ¥4499"), done)
    }

    /** H8/H18 + b16: a host ending keeps its own reason instead of becoming "the loop gave up". */
    @Test
    fun aHostEndingKeepsItsOwnHandback() {
        val cases = listOf(
            MikaHostEnding.DisplayLost to LoopHandback.DISPLAY_LOST,
            MikaHostEnding.EscapedToMain to LoopHandback.ESCAPED_TO_MAIN,
            MikaHostEnding.AppClosed to LoopHandback.APP_CLOSED,
            MikaHostEnding.AppLaunchFailed to LoopHandback.APP_LAUNCH_FAILED,
            MikaHostEnding.EmptyTree to LoopHandback.EMPTY_TREE,
            MikaHostEnding.WeChatTree to LoopHandback.WECHAT_TREE,
            MikaHostEnding.OwnerHandledUnchanged to LoopHandback.STUCK_MECHANICAL,
            MikaHostEnding.OwnerSkipped to LoopHandback.OWNER_SKIPPED,
            MikaHostEnding.OwnerTimeout to LoopHandback.OWNER_TIMEOUT,
        )
        cases.forEach { (host, expected) ->
            val result = mikaEndingOf(
                MikaRun.Finished(
                    runId = "run-host",
                    status = MikaTaskState.Failed("host stop", FailKind.Guard),
                    answer = null,
                    reason = "host stop",
                    stoppedAtMs = null,
                    actions = emptyList(),
                    hostEnding = host,
                    hostDetail = "detail",
                ),
            ) as LoopResult.HandedBack
            assertEquals("$host maps to its own reason", expected, result.reason)
            assertEquals("and its wire rule travels", "detail", result.detail)
            assertNotEquals("never the generic gave-up code", LoopHandback.LOOP_GAVE_UP, result.reason)
        }
    }

    @Test
    fun appLaunchFailedMapsToItsOwnLocalizedKeyAndAppArg() {
        assertEquals(TextKey.ReasonAppLaunchFailed, LoopOutcome.reasonKey(LoopHandback.APP_LAUNCH_FAILED))
        assertEquals(listOf("铁路12306"), LoopOutcome.reasonArgs(LoopHandback.APP_LAUNCH_FAILED, "铁路12306"))
    }

    @Test
    fun endNotDoneModelReasonIsPreservedWhileInternalCodesFallBack() {
        val chineseReason = "这台手机上没有安装微信（com.tencent.mm），无法找到联系人并发送消息。"
        assertEquals(
            chineseReason,
            LoopOutcome.modelGaveUpReason(LoopResult.HandedBack(LoopHandback.LOOP_GAVE_UP, chineseReason)),
        )
        for (code in listOf("cancelled", "stalled", "sms_draft_not_saved", "no_progress", "gaveup", "")) {
            assertEquals(
                "internal code '$code' must fall back to generic template",
                null,
                LoopOutcome.modelGaveUpReason(LoopResult.HandedBack(LoopHandback.LOOP_GAVE_UP, code)),
            )
        }
        assertEquals(
            "non-LOOP_GAVE_UP handback keeps its own localized sentence",
            null,
            LoopOutcome.modelGaveUpReason(LoopResult.HandedBack(LoopHandback.APP_LAUNCH_FAILED, chineseReason)),
        )
    }
}
