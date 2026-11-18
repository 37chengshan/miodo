package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Stage
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The engine's refusal to write into a credential field, end to end.
 *
 * The point of this file is the pair of negatives: **nothing is dispatched**, and **the secret
 * does not appear in the journal**. A refusal that still logs the text would be a leak with a
 * reassuring message on top.
 */
class SensitiveFieldGateTest {

    private fun passwordFieldObservation(extra: List<Element> = emptyList()) = ScenarioWorld("sec-pwd").let { world ->
        world.inboxObservation(extraElements = listOf(
            Element(
                ref = "com.example:id/password",
                role = ElementRole.EDIT_TEXT,
                label = "密码",
                value = null,
                sensitive = true,
                pkg = TARGET_PKG,
                windowId = 10,
                bounds = Bounds(0, 600, 800, 760),
                visible = true,
                actionable = true,
                sensitiveField = true,
            ),
        ) + extra)
    }

    @Test
    fun setTextIntoAPasswordFieldIsRejectedWithoutDispatching() {
        val world = ScenarioWorld("sec-pwd-reject")
        val secret = "hunter2-SECRET"
        world.current = passwordFieldObservation()
        val request = world.setTextRequest(secret).copy(
            actionId = "act-password",
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "com.example:id/password",
                pkg = TARGET_PKG,
                windowId = 10,
                windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                role = ElementRole.EDIT_TEXT,
                label = "密码",
            ),
        )

        val flow = world.engine.submit(request)

        assertEquals(TaskState.REJECTED, flow.state)
        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status)
        assertEquals("sensitive_field", flow.action.reason)
        assertEquals(0, world.inputBackend.physicalInjections, "no physical input")
        assertEquals(0, world.inputBackend.prepared.size, "and no preparation either")
        assertEquals(0, world.authenticator.approvals.size, "the owner is never asked to approve a password")

        // The secret must not be anywhere in the journal.
        val text = world.engine.journalEvents.toString()
        assertFalse(text.contains(secret), "the typed text leaked into the journal")
        assertTrue(text.contains("sensitive_field"), "the refusal is recorded")
        assertEquals(Stage.REJECTED, world.engine.journalEvents.last().stage)
    }

    @Test
    fun aCredentialFieldIsRefusedEvenWhenItsRoleIsNotAnEditor() {
        // A WebView input or a custom control can be a password box while its role reads BUTTON or
        // OTHER. The backend's sensitiveField flag is an explicit classification, so it must win
        // outright — a role check in front of it would refuse nothing and look like it worked.
        for (role in listOf(ElementRole.BUTTON, ElementRole.OTHER, ElementRole.TEXT)) {
            val world = ScenarioWorld("sec-pwd-role-$role")
            world.current = world.inboxObservation(extraElements = listOf(
                Element(
                    ref = "com.example:id/web_password",
                    role = role,
                    label = null,
                    value = null,
                    sensitive = false,
                    pkg = TARGET_PKG,
                    windowId = 10,
                    bounds = Bounds(0, 600, 800, 760),
                    visible = true,
                    actionable = true,
                    sensitiveField = true,
                ),
            ))
            val request = world.setTextRequest("hunter2-SECRET").copy(
                actionId = "act-role-$role",
                target = dev.pocketagent.contracts.ActionTarget(
                    ref = "com.example:id/web_password",
                    pkg = TARGET_PKG,
                    windowId = 10,
                    windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                    role = role,
                    label = null,
                ),
            )
            val flow = world.engine.submit(request)
            assertEquals(
                "sensitive_field",
                flow.action.reason,
                "must be refused whatever the role says ($role)",
            )
            assertEquals(0, world.inputBackend.physicalInjections, "nothing dispatched ($role)")
        }
    }

    @Test
    fun anApprovalCannotUnlockACredentialField() {
        // Even if a password field were somehow approved, the gate refuses at the last step.
        val world = ScenarioWorld("sec-pwd-gate")
        world.current = passwordFieldObservation()
        val request = world.setTextRequest("hunter2-SECRET").copy(
            actionId = "act-password-gate",
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "com.example:id/password",
                pkg = TARGET_PKG,
                windowId = 10,
                windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                role = ElementRole.EDIT_TEXT,
                label = "密码",
            ),
        )
        world.engine.submit(request)
        // A second submit after the first refusal must also be refused, not remembered as approved.
        val second = world.engine.submit(request.copy(actionId = "act-password-gate-2"))
        assertEquals(TaskState.REJECTED, second.state)
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun anOrdinaryFieldWhoseTextMentionsACodeIsStillWritable() {
        // An edit box's label is its *content*. A draft that mentions a verification code is a
        // message being written, not an OTP prompt, and refusing it would break ordinary typing
        // (and the M0 Inbox e2e, whose body can say anything).
        for (body in listOf("please send the verification email", "把验证码发给妈妈")) {
            val world = ScenarioWorld("sec-pwd-label")
            // The shape `M0cService` really produces: for an edit box the *label* is its content
            // (it is `actualText ?: hint`), so a draft lands in `label` as well as `value`.
            val base = world.inboxObservation(body = body)
            world.current = base.copy(
                elements = base.elements.map {
                    if (it.ref == "input") it.copy(label = body, value = body) else it
                },
            )
            val flow = world.engine.submit(world.setTextRequest(body))
            assertTrue(
                flow.state != TaskState.REJECTED,
                "a message that merely mentions a code must still be writable ($body): " +
                    "${flow.state}/${flow.action.reason}",
            )
        }
    }

    @Test
    fun anOrdinaryFieldIsStillWritable() {
        // The rule must not cost the feature it protects: the inbox field still works.
        val world = ScenarioWorld("sec-pwd-normal")
        val flow = world.engine.submit(world.setTextRequest("报告正文"))
        assertTrue(flow.state != TaskState.REJECTED, "a normal field still dispatches: ${flow.state}")
        assertEquals(1, world.inputBackend.physicalInjections)
    }

    @Test
    fun aFieldThatBecomesACredentialAtCommitIsCancelled() {
        // Between submit and enqueue the same box becomes a password field (the app swapped the
        // control). The write must stop at that moment rather than reach the physical layer.
        val world = ScenarioWorld("sec-pwd-race")
        world.current = world.inboxObservation()
        val request = world.setTextRequest("hunter2-SECRET").copy(actionId = "act-password-race")
        world.onBeforeEnqueue = {
            world.current = world.current.copy(
                generation = world.current.generation + 1,
                capturedAt = world.clock.now(),
                elements = world.current.elements.map {
                    if (it.ref == "input") {
                        it.copy(label = "密码", value = null, sensitive = true, sensitiveField = true)
                    } else {
                        it
                    }
                },
            )
        }
        val flow = world.engine.submit(request)
        assertEquals(0, world.inputBackend.physicalInjections)
        assertTrue(
            flow.action.reason == "sensitive_field" || flow.state == TaskState.NEEDS_RECONCILE,
            "the late refusal is a refusal, not a retry: ${flow.state}/${flow.action.reason}",
        )
    }
}
