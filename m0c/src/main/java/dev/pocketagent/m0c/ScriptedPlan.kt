package dev.pocketagent.m0c

import android.content.Intent
import android.util.Log
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.StopMetrics
import java.util.UUID

/**
 * Scripted M0-C plan (no LLM): open M0 Inbox, write the nonce body, then send via
 * the button or the IME action. Each step is a normal ActionRequest through the
 * core engine and its single dispatch gate.
 */
class ScriptedPlan(
    private val service: M0cService,
    private val engine: ApprovalEngine,
    private val scenario: String,
    private val nonce: String,
    private val taskId: String,
    private val plannedBody: String? = null,
) {
    private val body = plannedBody ?: "T5B-$nonce"
    private val targetPkg = M0cService.TARGET_PKG

    fun run() {
        try {
            service.recorder.record(
                "plan-start",
                mapOf("scenario" to scenario, "nonce" to nonce, "taskId" to taskId, "body" to body),
            )
            openTarget()
            val focus = request(
                actionId = "$scenario-focus-$nonce",
                ref = "$targetPkg:id/input",
                role = ElementRole.EDIT_TEXT,
                params = ActionParams.Tap,
                label = null,
                expectedEffect = null,
            )
            val focusResult = engine.submit(focus)
            service.agentEvent("agent-step", mapOf("step" to "focus", "state" to focusResult.state.name))
            service.recorder.record(
                "step",
                mapOf(
                    "name" to "focus",
                    "state" to focusResult.state.name,
                    "status" to focusResult.action.status.name,
                    "reason" to focusResult.action.reason,
                ),
            )
            Thread.sleep(250)
            val plannedHint = runCatching { service.resolveNode(
                dev.pocketagent.contracts.ActionTarget(
                    ref = "$targetPkg:id/input", pkg = targetPkg,
                    windowId = 0, windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                ),
            )?.hintText?.toString() }.getOrNull()
            if (plannedBody != null && plannedHint != null && plannedBody == plannedHint) {
                service.agentEvent(
                    "agent-flow",
                    mapOf("state" to "NEEDS_OWNER", "status" to "NOT_DISPATCHED", "reason" to "body_equals_hint"),
                )
                service.recorder.record("plan-rejected", mapOf("reason" to "body_equals_hint"))
                recordEnd(FlowResult(dev.pocketagent.engine.TaskState.NEEDS_OWNER,
                    dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED, "body_equals_hint")))
                return
            }
            val setText = request(
                actionId = "$scenario-set-text-$nonce",
                ref = "$targetPkg:id/input",
                role = ElementRole.EDIT_TEXT,
                params = ActionParams.SetText(body),
                label = null,
                expectedEffect = null,
            )
            val setResult = engine.submit(setText)
            service.agentEvent("agent-step", mapOf("step" to "setText", "state" to setResult.state.name))
            service.recorder.record(
                "step",
                mapOf(
                    "name" to "setText",
                    "state" to setResult.state.name,
                    "status" to setResult.action.status.name,
                    "reason" to setResult.action.reason,
                ),
            )
            if (setResult.action.status != dev.pocketagent.contracts.ActionStatus.COMPLETED) {
                service.recorder.record(
                    "plan-error",
                    mapOf("message" to "setText did not complete; not sending"),
                )
                recordEnd(setResult)
                return
            }
            // Let the editor commit its text before the approval observation.
            Thread.sleep(250)
            val send = if (scenario.contains("ime")) {
                request(
                    actionId = "$scenario-ime-$nonce",
                    ref = "$targetPkg:id/input",
                    role = ElementRole.EDIT_TEXT,
                    params = ActionParams.EditorAction("send"),
                    label = null,
                    expectedEffect = EffectDigests.compute("测试收件人", body),
                )
            } else {
                if (scenario == "E12-unlabeled-parent-send") {
                    request(
                        actionId = "$scenario-send-$nonce",
                        ref = "$targetPkg:id/send_area",
                        role = ElementRole.OTHER,
                        params = ActionParams.Tap,
                        label = null,
                        expectedEffect = EffectDigests.compute("测试收件人", body),
                    )
                } else if (scenario == "E17-safe-becomes-send" || scenario == "A04-pause-after-admission" || scenario == "A08-c3") {
                    request(
                        actionId = "$scenario-send-$nonce",
                        ref = "$targetPkg:id/safe_send",
                        role = ElementRole.BUTTON,
                        params = ActionParams.Tap,
                        label = "继续",
                        expectedEffect = EffectDigests.compute("测试收件人", body),
                    )
                } else if (scenario == "E15-icon-only-send") {
                    request(
                        actionId = "$scenario-send-$nonce",
                        ref = "$targetPkg:id/send_icon",
                        role = ElementRole.IMAGE,
                        params = ActionParams.Tap,
                        label = null,
                        expectedEffect = EffectDigests.compute("测试收件人", body),
                    )
                } else {
                    request(
                        actionId = "$scenario-send-$nonce",
                        ref = "$targetPkg:id/send",
                        role = ElementRole.BUTTON,
                        params = ActionParams.Tap,
                        label = "发送",
                        expectedEffect = EffectDigests.compute("测试收件人", body),
                    )
                }
            }
            service.agentEvent("agent-step", mapOf("step" to "send", "state" to "CURRENT"))
            val sendResult = engine.submit(send)
            recordEnd(sendResult)
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "plan-failed scenario=$scenario", t)
            service.agentEvent(
                "agent-flow",
                mapOf("state" to "NEEDS_OWNER", "status" to "UNKNOWN", "reason" to "plan_exception"),
            )
            service.recorder.record(
                "plan-error",
                mapOf("scenario" to scenario, "message" to t.toString()),
            )
        } finally {
            service.afterPlan(taskId, engine.state)
        }
    }

    private fun recordEnd(result: FlowResult) {
        service.agentEvent(
            "agent-flow",
            mapOf(
                "state" to result.state.name,
                "status" to result.action.status.name,
                "reason" to result.action.reason,
            ),
        )
        service.recorder.record(
            "flow-end",
            mapOf(
                "scenario" to scenario,
                "state" to result.state.name,
                "status" to result.action.status.name,
                "reason" to result.action.reason,
                "taskId" to taskId,
            ),
        )
        recordMetrics("flow-end")
    }

    fun recordMetrics(reason: String) {
        service.recordStopMetrics(reason)
    }

    private fun request(
        actionId: String,
        ref: String,
        role: ElementRole,
        params: ActionParams,
        label: String?,
        expectedEffect: dev.pocketagent.contracts.EffectDigest?,
    ): ActionRequest = ActionRequest(
        actionId = actionId,
        toolCallId = "tool-${UUID.randomUUID()}",
        observationGeneration = 1,
        target = ActionTarget(
            ref = ref,
            pkg = targetPkg,
            windowId = 0,
            windowType = WindowType.APPLICATION,
            role = role,
            label = label,
        ),
        params = params,
        expectedEffect = expectedEffect,
        deadline = System.currentTimeMillis() + 120_000,
    )

    private fun openTarget() {
        val intent = Intent().apply {
            setClassName(targetPkg, "$targetPkg.MainActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        service.onMain { service.startActivity(intent) }
        Log.i(M0cService.TAG, "plan-open-target scenario=$scenario")
    }
}
