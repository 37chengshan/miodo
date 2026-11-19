package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * HANDS-OFF: approving without the owner must not skip a single check.
 *
 * The brief is precise about this — "只省掉人，不省掉查" — so the interesting case is not that an auto-approved
 * action succeeds, but that an auto-approved action **still fails** when the screen moved. An auto-approval
 * that skipped revalidation would be strictly worse than asking a human, because nobody is watching either side
 * of it.
 *
 * `AuthResult.SUCCESS` is the same value the owner's unlock produces, so this is exactly the path hands-off
 * takes: nothing about the engine's checks may depend on who said yes.
 */
class HandsOffRevalidationTest {

    @Test
    fun anAutoApprovedActionStillRefusesWhenTheButtonChanged() {
        val world = ScenarioWorld("hands-off-digest")
        // The engine will approve by itself, as hands-off does.
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = {
            world.markSent()
            ActionResult(ActionStatus.COMPLETED, "fake_input")
        }

        val request = world.sendTap()
        // The screen changes *after* the approval was bound: the send button now reads "已发送". The first
        // observation (which the approval is computed against) is unchanged, so this is a real drift.
        var observations = 0
        world.onObserve = {
            observations++
            if (observations <= 1) {
                world.current
            } else {
                // Same generation, same window: only the button's text moved. That is the drift the *digest*
                // exists for — a generation check would not see it, and an auto-approval must not either.
                world.current.copy(
                    elements = world.current.elements.map {
                        if (it.ref == "send") it.copy(label = "已发送") else it
                    },
                )
            }
        }

        val result = world.engine.submit(request)
        assertEquals(
            TaskState.HANDOFF,
            result.state,
            "an auto-approved action must stop at the changed target instead of being dispatched",
        )
        assertEquals(0, world.inputBackend.physicalInjections, "nothing may reach the input backend")
    }

    @Test
    fun theSameApprovalSucceedsWhenNothingMoved() {
        // The control: the identical request with an unchanged screen is dispatched exactly once, which proves the
        // test above failed for the *reason* it names rather than for an unrelated setup problem.
        val world = ScenarioWorld("hands-off-control")
        world.onAuth = { AuthResult.SUCCESS }
        // A tap only "completes" when its effect lands: the world marks the bubble as sent.
        world.onDispatch = {
            world.markSent()
            ActionResult(ActionStatus.COMPLETED, "fake_input")
        }

        val result = world.engine.submit(world.sendTap())

        assertEquals(TaskState.COMPLETED, result.state)
        assertEquals(1, world.inputBackend.physicalInjections, "sent exactly once")
    }

    /**
     * The one-shot token still governs: an auto-approval is one ticket, and a second action needs a second one.
     *
     * The refused commit above must not have left a spendable ticket — that is what "只发一次" means when the
     * approver is software. (A fresh request legitimately gets a fresh approval against the screen as it is then,
     * which is why this drives the same *approval* twice rather than the same request twice.)
     */
    @Test
    fun aTicketSpentOnceCannotBeSpentAgain() {
        val world = ScenarioWorld("hands-off-token")
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = {
            world.markSent()
            ActionResult(ActionStatus.COMPLETED, "fake_input")
        }

        val result = world.engine.submit(world.sendTap())
        assertEquals(TaskState.COMPLETED, result.state)
        val approval = result.approval ?: error("a dispatched action carries its approval")

        // Replaying the very same ticket — the replay an attacker would attempt — is refused.
        val store = world.engine.tokens
        val targetDigest = dev.pocketagent.contracts.TargetDigests.compute(
            dev.pocketagent.contracts.ActionTarget(
                approval.action.target.ref, approval.action.target.pkg, approval.action.target.windowId,
                approval.action.target.windowType, approval.action.target.role, approval.action.target.label,
            ),
        )
        val second = store.consume(
            approval, world.clock.elapsed, world.clock.elapsed, approval.epoch, targetDigest, approval.effectDigest,
        )
        assertEquals("consumed", (second as dev.pocketagent.engine.TokenDecision.Rejected).reason)
        assertEquals(1, world.inputBackend.physicalInjections, "and only one physical send happened")
    }
}
