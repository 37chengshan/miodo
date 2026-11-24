package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c11: mechanical refusals are retried by the loop, and that retry cannot run forever.
 *
 * The measured case (5560, `wait-owner rule=scroll_failed`): a scroll on a container that cannot scroll became a
 * card asking the owner to fix it. This file pins both halves — which refusals are the machine's, and how many times
 * the loop may try before it stops for good.
 */
class MechanicalRulesTest {

    @Test
    fun aScrollThatCannotScrollIsRetryable() {
        val verdict = MechanicalRules.classify("scroll_failed", ActionStatus.NOT_DISPATCHED, dispatched = false)

        assertTrue("scroll_failed is the measured one: $verdict", verdict is MechanicalRefusal.Retryable)
        assertEquals("scroll_failed", (verdict as MechanicalRefusal.Retryable).reason)
        assertTrue("the model is told what to do differently", verdict.hint.isNotBlank())
    }

    /** A search page that opened while the model was thinking: the model looks again, the owner is not asked. */
    @Test
    fun aTargetThatLeftTheScreenIsRetryableButNotAfterADispatch() {
        assertTrue(
            MechanicalRules.classify("target_unobservable", ActionStatus.NOT_DISPATCHED, dispatched = false)
                is MechanicalRefusal.Retryable,
        )
        // The commit-time form is UNKNOWN: something may have happened, so a person decides.
        assertNull(MechanicalRules.classify("target_unobservable_at_commit", ActionStatus.UNKNOWN, dispatched = false))
        assertNull(MechanicalRules.classify("target_unobservable", ActionStatus.UNKNOWN, dispatched = false))
    }

    @Test
    fun everyRetryableReasonCarriesAnInstruction() {
        // A nudge without an instruction is a wasted turn: the model would retry the same thing.
        MechanicalRules.mechanicalReasons().forEach { reason ->
            val verdict = MechanicalRules.classify(reason, ActionStatus.NOT_DISPATCHED, dispatched = false)
            assertTrue("$reason must classify", verdict != null)
            when (verdict) {
                is MechanicalRefusal.Retryable -> assertTrue("$reason needs a hint", verdict.hint.isNotBlank())
                is MechanicalRefusal.Fatal -> Unit
                null -> throw AssertionError("$reason must classify")
            }
        }
    }

    @Test
    fun nothingThatMayHaveHappenedIsEverMechanical() {
        // The floor (requirement 1): a dispatched or unconfirmed action is never retried automatically, whatever the
        // reason string claims. This is the failure that would duplicate a send.
        listOf("scroll_failed", "text_not_landed", "stale_plan").forEach { reason ->
            assertNull(
                "$reason dispatched must not be mechanical",
                MechanicalRules.classify(reason, ActionStatus.COMPLETED, dispatched = true),
            )
            assertNull(
                "$reason UNKNOWN must not be mechanical",
                MechanicalRules.classify(reason, ActionStatus.UNKNOWN, dispatched = false),
            )
            assertNull(
                "$reason DISPATCHED must not be mechanical",
                MechanicalRules.classify(reason, ActionStatus.DISPATCHED, dispatched = false),
            )
        }
    }

    @Test
    fun anUnknownReasonStillWaitsForAPerson() {
        // Fail-closed, and the requirement is explicit: the list is a whitelist, so a reason added to the engine
        // tomorrow gets a person until somebody classifies it.
        assertNull(MechanicalRules.classify("some_future_refusal", ActionStatus.NOT_DISPATCHED, false))
        assertNull(MechanicalRules.classify(null, ActionStatus.NOT_DISPATCHED, false))
        assertNull(MechanicalRules.classify("", ActionStatus.NOT_DISPATCHED, false))
    }

    @Test
    fun noSafetyDecisionIsEverMechanical() {
        // c12 S3, the rule stated positively: a reason produced by a sensitivity, ownership or consent judgement is a
        // person's answer. Retrying it would ask the model to find a way around a check that just refused it.
        //
        // `became_sensitive_at_commit` is the one that shipped wrong: the gate noticed at the commit boundary that the
        // control had become sensitive, and the table treated that as a dead gesture.
        listOf(
            "became_sensitive_at_commit",
            "stale_epoch",
            "sensitive_field",
            "sensitive_term",
            "outward_intent",
            "not_approved",
            "auth_cancel",
            "auth_fail",
            "no_secure_lock",
        ).forEach { reason ->
            assertNull("$reason is a safety verdict, never a retry", MechanicalRules.classify(reason, ActionStatus.NOT_DISPATCHED, false))
        }
    }

    @Test
    fun theReasonsThatMeanAPersonStillWait() {
        // The other direction, which must never regress: these are hands-over, not retries.
        listOf("payment_required", "captcha", "login", "verification_code", "sensitive_term", "no_secure_lock")
            .forEach { reason ->
                assertNull("$reason is a person's", MechanicalRules.classify(reason, ActionStatus.NOT_DISPATCHED, false))
            }
    }

    @Test
    fun aTornDownDisplayEndsTheRunRatherThanWaiting() {
        val verdict = MechanicalRules.classify("display_binding_changed", ActionStatus.NOT_DISPATCHED, false)

        assertTrue("$verdict", verdict is MechanicalRefusal.Fatal)
    }

    @Test
    fun everyKeyInTheTableIsAReasonThatActuallyExists() {
        // c13b R4, the rule that keeps the table honest: a key nobody emits is dead weight, and a *misspelled* key is
        // worse — it looks like coverage while the real refusal falls through to "ask a person".
        val sources = java.io.File("..").let { parent ->
            listOf(
                java.io.File(parent, "m0c-core/src/main/kotlin"),
                java.io.File(parent, "m0c-core/src/main/java"),
                java.io.File(parent, "m0c-lib/src/main/java"),
                java.io.File("src/main/java/dev/pocketagent/agent/display"),
            ).filter { it.exists() }
        }
        assertTrue("the sources must be readable from the agent module's test working directory", sources.isNotEmpty())
        val text = sources.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .joinToString("\n") { it.readText() }

        MechanicalRules.mechanicalReasons().forEach { reason ->
            // `scroll_failed` and friends are produced in the device layer; `observation_*` in the engine. All are
            // string literals somewhere under those roots.
            assertTrue(
                "\"$reason\" is in the table but no source emits it",
                text.contains("\"$reason\""),
            )
        }
    }

    @Test
    fun theReasonIsMatchedLoosely() {
        // `ActionResult.reason` is a plain string from several layers; case or padding must not turn a mechanical
        // refusal into a person's.
        assertTrue(MechanicalRules.classify(" SCROLL_FAILED ", ActionStatus.NOT_DISPATCHED, false) is MechanicalRefusal.Retryable)
    }
}

/**
 * The retry bound: per screen and for the run.
 *
 * Requirement 2: the same reason on the same screen three times, or six of them in one run, ends the run — not an
 * infinite loop, and not a card for the owner. The signature is the screen, not the refs (those are minted per read).
 */
class MechanicalBudgetTest {

    @Test
    fun theThirdTimeOnTheSameScreenStops() {
        val budget = MechanicalBudget()

        assertEquals(
            MechanicalBudget.Verdict.Continue,
            budget.record("scroll_failed", screen = "settings/home", runName = "run-1", turn = 0),
        )
        assertEquals(
            MechanicalBudget.Verdict.Continue,
            budget.record("scroll_failed", screen = "settings/home", runName = "run-1", turn = 1),
        )
        val stop = budget.record("scroll_failed", screen = "settings/home", runName = "run-1", turn = 2)

        assertEquals("after three on one screen the loop must stop", MechanicalBudget.Verdict.Stuck("scroll_failed"), stop)
    }

    @Test
    fun aDifferentScreenStartsWithAFreshCount() {
        // The point of counting per screen: a dead scroll on the settings list says nothing about the next page.
        val budget = MechanicalBudget()
        val name = "run-1"
        budget.record("scroll_failed", "settings/home", name, 0)
        budget.record("scroll_failed", "settings/home", name, 1)

        assertEquals(
            MechanicalBudget.Verdict.Continue,
            budget.record("scroll_failed", "settings/network", name, 2),
        )
    }

    @Test
    fun sixInOneRunStopsEvenOnDifferentScreens() {
        // The run-wide ceiling: a screen that keeps producing a new signature must not let the loop spend the whole
        // budget on refusals. Six is the requirement's number.
        val budget = MechanicalBudget()
        val name = "run-1"
        repeat(5) { i ->
            assertEquals(
                "$i is still allowed",
                MechanicalBudget.Verdict.Continue,
                budget.record("scroll_failed", "screen-$i", name, i),
            )
        }
        val last = budget.record("scroll_failed", "screen-5", name, 5)

        assertEquals("the sixth in a run stops it", MechanicalBudget.Verdict.Stuck("scroll_failed"), last)
    }

    @Test
    fun aNewRunStartsWithACleanBudget() {
        // One budget per run, created by the loop — the same way ScreenWatch and AllowedPackages are. A finished run's
        // refusals must not spend the next task's allowance, so the property worth pinning is that a *fresh* budget
        // starts empty; a reused one must not quietly keep counting under a different run name.
        val finished = MechanicalBudget()
        repeat(6) { i -> finished.record("scroll_failed", "s$i", "run-1", i) }
        assertEquals(6, finished.runTotal())

        val next = MechanicalBudget()
        assertEquals(0, next.runTotal())
        assertEquals(
            MechanicalBudget.Verdict.Continue,
            next.record("scroll_failed", "s0", "run-2", 0),
        )
    }

    @Test
    fun theReasonTravelsIntoTheVerdict() {
        // The owner's/agent's record must say which mechanical refusal gave up, not just "stuck".
        val budget = MechanicalBudget()
        budget.record("nothing_to_scroll", "s", "r", 0)
        budget.record("nothing_to_scroll", "s", "r", 1)

        assertEquals(
            MechanicalBudget.Verdict.Stuck("nothing_to_scroll"),
            budget.record("nothing_to_scroll", "s", "r", 2),
        )
    }

    @Test
    fun aSuccessOnTheSameScreenResetsTheStreak() {
        // "Three in a row" is the requirement's wording, not "three ever": a screen where the loop recovered twice
        // and hit a dead scroll on the third try is not a stuck screen.
        val budget = MechanicalBudget()
        budget.record("scroll_failed", "s", "r", 0)
        budget.record("scroll_failed", "s", "r", 1)
        budget.recordSuccess("s")

        assertEquals(
            "the streak was broken",
            MechanicalBudget.Verdict.Continue,
            budget.record("scroll_failed", "s", "r", 2),
        )
    }
}
