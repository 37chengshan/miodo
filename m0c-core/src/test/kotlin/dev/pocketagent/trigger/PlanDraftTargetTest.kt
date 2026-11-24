package dev.pocketagent.trigger

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * TOOLS-1124 §3: the manual editor's draft carries the app the plan is about.
 *
 * Mika's PlanDraft has no target field — its `schedule_task` names the app in the goal and the plan opens whatever
 * the model chose when it runs (core/.../trigger/PlanEditor.kt, Apache-2.0, commit 6408516c). A page that creates a
 * plan by hand has no model sentence to read the app from, so the owner has to pick one, and the pick must survive
 * the same conversion the preview and the save both go through.
 */
class PlanDraftTargetTest {

    private val now = Instant.parse("2026-11-06T00:00:00Z").toEpochMilli()
    private val zone = "Asia/Shanghai"

    private fun draft(target: String? = null) = newPlanDraft(now, ZoneId.of(zone))
        .copy(content = "check the order", targetPkg = target)

    @Test
    fun theChosenAppIsSavedOnThePlan() {
        val plan = editedTrigger(draft("com.tencent.mm"), null, "p1", "th1", now)

        assertEquals("com.tencent.mm", plan.targetPkg)
    }

    @Test
    fun noAppIsSavedAsNullRatherThanEmptyString() {
        val plan = editedTrigger(draft(""), null, "p1", "th1", now)

        assertNull(plan.targetPkg)
    }

    @Test
    fun anEditKeepsTheAppItWasNotAskedToChange() {
        val original = editedTrigger(draft("com.tencent.mm"), null, "p1", "th1", now)
        // The page rewrites the whole draft on save; the field it did not touch still comes back from toPlanDraft.
        val again = editedTrigger(original.toPlanDraft(), original, "p1", "th1", now + 60_000)

        assertEquals("com.tencent.mm", again.targetPkg)
    }

    @Test
    fun clearingTheAppClearsIt() {
        val original = editedTrigger(draft("com.tencent.mm"), null, "p1", "th1", now)
        val cleared = editedTrigger(original.toPlanDraft().copy(targetPkg = null), original, "p1", "th1", now + 60_000)

        assertNull(cleared.targetPkg)
    }

    @Test
    fun aCopyKeepsTheAppButIsPaused() {
        val original = editedTrigger(draft("com.tencent.mm"), null, "p1", "th1", now)
        val copy = editedTrigger(original.toCopyPlanDraft(now), null, "p2", "th1", now)

        assertEquals("com.tencent.mm", copy.targetPkg)
        assertEquals(TriggerSource.User, copy.source)
        assertTrue(!copy.enabled)
    }

    @Test
    fun aCopyNeverCarriesTheOldLedger() {
        val original = editedTrigger(draft("com.tencent.mm"), null, "p1", "th1", now).copy(
            conditionGoal = "price below 500",
            lastConditionMet = true,
            lastValue = "520",
            baselineValue = "520",
            baselineAtMs = now,
            lastFiredAtMs = now,
        )

        val copy = editedTrigger(original.toCopyPlanDraft(now), null, "p2", "th1", now)

        assertNull(copy.lastValue)
        assertNull(copy.baselineValue)
        assertNull(copy.lastConditionMet)
    }
}
