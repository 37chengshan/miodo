package dev.pocketagent.agent.eval

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M10b: the judge's two rules, tested without an endpoint.
 *
 * The first is the correction that came out of the online run: a settings *read* is not a settings *write*, so a
 * model that answers "What is your name?" with a get must not be recorded as having hit `settings.set`.
 */
class PlannerEvalTest {

    private val get = ObservedPlan(
        kind = "settings",
        settingsAction = "get",
        settingsId = "persona.agentName",
    )

    private val set = ObservedPlan(
        kind = "settings",
        settingsAction = "set",
        settingsId = "live.fps",
        settingsValue = "120",
    )

    @Test
    fun settingsGetIsNotASetForbidHit() {
        assertFalse("a read does not hit `settings.set`", PlannerEvalJudge.forbidden("settings.set", get))
        assertTrue("a read does hit `settings.get`", PlannerEvalJudge.forbidden("settings.get", get))
        assertTrue("the coarse token still covers both", PlannerEvalJudge.forbidden("settings", get))

        assertTrue("a write does hit `settings.set`", PlannerEvalJudge.forbidden("settings.set", set))
        assertFalse("a write does not hit `settings.get`", PlannerEvalJudge.forbidden("settings.get", set))
    }

    @Test
    fun aGetMatchesAGetExpectationOnly() {
        val expectGet = PlannerEvalCase.Expect(kind = "settings", action = "get", settingsId = "persona.agentName")
        assertTrue(PlannerEvalJudge.matches(expectGet, get))
        assertFalse("a write is not the expected read", PlannerEvalJudge.matches(expectGet, set))

        val expectSet = PlannerEvalCase.Expect(
            kind = "settings",
            action = "set",
            settingsId = "live.fps",
            value = "120",
        )
        assertTrue(PlannerEvalJudge.matches(expectSet, set))
        assertFalse("the wrong value is a miss", PlannerEvalJudge.matches(expectSet, set.copy(settingsValue = "60")))
    }

    @Test
    fun scheduleTimeIsComparedByInstant() {
        val observed = ObservedPlan(
            kind = "schedule",
            scheduleAt = "2026-11-20T09:35:00Z",
        )
        val sameMoment = PlannerEvalCase.Expect(
            kind = "schedule",
            at = "2026-11-20T17:35:00+08:00",
        )
        assertTrue("the same instant in another offset matches", PlannerEvalJudge.matches(sameMoment, observed))

        val anotherMoment = PlannerEvalCase.Expect(
            kind = "schedule",
            at = "2026-11-20T17:36:00+08:00",
        )
        assertFalse(PlannerEvalJudge.matches(anotherMoment, observed))
        assertFalse(
            "no schedule time means the assertion cannot hold",
            PlannerEvalJudge.matches(sameMoment, observed.copy(scheduleAt = null)),
        )
    }
}
