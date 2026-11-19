package dev.pocketagent.m0c

import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.TargetDigests
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * VD-MB-S3: what the owner approves is frozen, and re-checked twice — when authentication returns and again just
 * before the commit.
 *
 * The v1 review found that [dev.pocketagent.contracts.TargetDigest] did not cover the element's **label**: the same
 * `ref` re-labelled between "send" and "transfer" produced the same digest, so an approval captured before the
 * change would still pass. These tests hold both halves of the fix: the digest covers the label, and a change of
 * recipient, body or label after the tap keeps the action from being dispatched.
 */
class ApprovalFreezeTest {

    @Test
    fun theTargetDigestCoversTheLabelSoARelabelledRefIsADifferentTarget() {
        val element = ScenarioWorld("freeze-digest").current.elements.first {
            it.ref.endsWith(":id/send") || it.role == dev.pocketagent.contracts.ElementRole.BUTTON
        }
        val a = TargetDigests.compute(element.copy(label = "发送"))
        val b = TargetDigests.compute(element.copy(label = "转账"))
        assertNotEquals(a.sha256, b.sha256, "the same ref with a different label must not share a digest")
    }

    @Test
    fun aRecipientChangedAfterTheTapIsNotDispatched() {
        val world = ScenarioWorld("freeze-recipient")
        world.onAuth = {
            world.current = world.inboxObservation(recipient = "另一个收件人")
            AuthResult.SUCCESS
        }
        val result = world.engine.submit(world.sendTap())
        assertTrue(result.action.reason != null, "a changed recipient must not dispatch; got ${result.action.reason}")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun aBodyChangedAfterTheTapIsNotDispatched() {
        val world = ScenarioWorld("freeze-body")
        world.onAuth = {
            world.current = world.inboxObservation(body = "改过的正文")
            AuthResult.SUCCESS
        }
        val result = world.engine.submit(world.sendTap())
        assertTrue(result.action.reason != null, "a changed body must not dispatch; got ${result.action.reason}")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun aRefRelabelledAfterTheTapIsNotDispatched() {
        val world = ScenarioWorld("freeze-label")
        world.onAuth = {
            // Same ref, same package, same window: only the label moved from "send" to "transfer".
            world.current = world.current.copy(
                elements = world.current.elements.map {
                    if (it.ref == "send") it.copy(label = "转账") else it
                },
            )
            AuthResult.SUCCESS
        }
        val result = world.engine.submit(world.sendTap())
        assertTrue(result.action.reason != null, "the same ref re-labelled must not dispatch; got ${result.action.reason}")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun aChangeThatLandsOnlyAtTheCommitStepIsStillCaught() {
        // The second re-check runs immediately before the commit. This drives a change through the *first* one by
        // mutating on the commit-side observation only: the action must not reach the target.
        val world = ScenarioWorld("freeze-at-commit")
        var seen = 0
        world.onObserve = {
            seen++
            // Observations 1..n are the pre-approval ones; from the third read on (revalidate + final check), the
            // label has moved under the owner's eyes.
            if (seen >= 3) world.current.copy(elements = world.current.elements.map { el ->
                if (el.ref == "send") el.copy(label = "转账") else el
            }) else world.current
        }
        val result = world.engine.submit(world.sendTap())
        assertTrue(result.action.reason != null, "a change seen at the commit step must refuse; got ${result.action.reason}")
        assertEquals(0, world.inputBackend.physicalInjections, "nothing reaches the device")
    }

    @Test
    fun anUnchangedTargetStillDispatchesExactlyOnce() {
        val world = ScenarioWorld("freeze-clean")
        val result = world.engine.submit(world.sendTap())
        // The fake target does not change what the verifier can read, so the outcome is `effect_unverified` — the
        // point is that it *dispatched*: one injection, and not a refusal for a changed target.
        assertTrue(result.action.reason != "target_changed", "an untouched approval is not refused as changed")
        assertEquals(1, world.inputBackend.physicalInjections, "and exactly once")
    }
}
