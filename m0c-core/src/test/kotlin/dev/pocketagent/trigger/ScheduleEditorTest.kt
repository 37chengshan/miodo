package dev.pocketagent.trigger

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * TOOLS-1124 §3: one Compose-free door for the schedules page.
 *
 * Mika's page talks to `editedTrigger` directly from its dialog (app/.../ui/PlanEditorDialog.kt, Apache-2.0, commit
 * 6408516c) and renders the preview from the same call it later saves. This app's page is Compose UI, which the
 * harness forbids me to touch, so the same shape is exposed as a plain object: a draft in, a checked plan plus its
 * preview out, and one save that cannot disagree with the preview.
 */
class ScheduleEditorTest {

    private val now = Instant.parse("2026-11-06T00:00:00Z").toEpochMilli()
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun draft() = newPlanDraft(now, zone).copy(content = "check the order")

    @Test
    fun aValidDraftPreviewsThreeRunsAndSavesTheSamePlan() {
        val daily = draft().copy(repeat = PlanRepeat.Daily, clock = "09:00")
        val check = ScheduleEditor.check(daily, original = null, newId = "p1", threadId = "th", nowMs = now)

        assertTrue(check is ScheduleEditor.Check.Ready)
        val ready = check as ScheduleEditor.Check.Ready
        // The preview is the plan's own times, so the three lines the page shows cannot be a different answer from
        // what the save will arm.
        assertEquals(upcoming(ready.plan, now, 3), ready.preview)
        assertEquals(3, ready.preview.size)
    }

    @Test
    fun aOneShotPreviewsItsSingleRunInsteadOfInventingMore() {
        // The default draft is a one-shot. Showing three times for it would promise two runs that will never happen.
        val ready = ScheduleEditor.check(draft(), null, "p1", "th", now) as ScheduleEditor.Check.Ready

        assertEquals(1, ready.preview.size)
        assertEquals(ready.plan.nextAtMs, ready.preview.single())
    }

    @Test
    fun aDraftTheEditorRefusesReportsTheReasonRatherThanThrowing() {
        val check = ScheduleEditor.check(
            draft().copy(content = "   "), original = null, newId = "p1", threadId = "th", nowMs = now,
        )

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.MissingContent), check)
    }

    @Test
    fun aPastTimeIsRefusedWithTheEditorsOwnReason() {
        val past = draft().copy(firstAt = formatPlanEditorTime(Instant.ofEpochMilli(now - 3_600_000).atZone(zone).toLocalDateTime()))

        val check = ScheduleEditor.check(past, original = null, newId = "p1", threadId = "th", nowMs = now)

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.TimeNotFuture), check)
    }

    @Test
    fun creatingByHandBelongsToTheOwnerNotTheModel() {
        val ready = ScheduleEditor.check(draft(), null, "p1", "th", now) as ScheduleEditor.Check.Ready

        assertEquals(TriggerSource.User, ready.plan.source)
    }

    @Test
    fun aNewPlanIsEnabledButACopyIsNot() {
        val created = ScheduleEditor.check(draft(), null, "p1", "th", now) as ScheduleEditor.Check.Ready
        val copy = ScheduleEditor.check(
            ScheduleEditor.copyOf(
                (ScheduleEditor.check(draft(), null, "p1", "th", now) as ScheduleEditor.Check.Ready).plan, "p2", now,
            ),
            original = null, newId = "p2", threadId = "th", nowMs = now,
        ) as ScheduleEditor.Check.Ready

        assertTrue(created.plan.enabled)
        assertFalse(copy.plan.enabled)
    }

    @Test
    fun copyingAPlanKeepsEverythingButItsIdentityAndPausesIt() {
        val original = (ScheduleEditor.check(
            draft().copy(targetPkg = "com.tencent.mm", condition = "price below 500", whenIdle = true),
            null, "p1", "th", now,
        ) as ScheduleEditor.Check.Ready).plan

        val copy = ScheduleEditor.copyOf(original, newId = "p2", nowMs = now)
        val saved = ScheduleEditor.check(copy, original = null, newId = "p2", threadId = "th", nowMs = now)
            as ScheduleEditor.Check.Ready

        assertEquals("com.tencent.mm", saved.plan.targetPkg)
        assertEquals("price below 500", saved.plan.conditionGoal)
        assertTrue(saved.plan.idleOnly)
        assertFalse(saved.plan.enabled)
        assertEquals(TriggerSource.User, saved.plan.source)
        assertNull(saved.plan.lastValue)
        assertEquals("p2", saved.plan.id)
    }

    @Test
    fun editingKeepsThePlansIdentityAndLedger() {
        val original = TriggerDefinition(
            id = "p1", threadId = "th", goal = "check the order", nextAtMs = now,
            calendarTime = "09:00", calendarZone = zone.id, source = TriggerSource.User,
            lastValue = "520", baselineValue = "520", baselineAtMs = now, lastFiredAtMs = now,
        )

        val saved = (ScheduleEditor.check(
            original.toPlanDraft().copy(content = "check the price"),
            original, "ignored", "ignored", now,
        ) as ScheduleEditor.Check.Ready).plan

        assertEquals("p1", saved.id)
        assertEquals("th", saved.threadId)
        assertEquals("check the price", saved.goal)
        // The ledger is what the conditions page reads; an edit is not a new plan.
        assertEquals("520", saved.lastValue)
        assertEquals(now, saved.lastFiredAtMs)
    }

    @Test
    fun thePickersListIsTheDeviceListMinusDuplicates() {
        val installed = listOf(
            PlanApps.App("com.tencent.mm", "微信"),
            PlanApps.App("com.tencent.mm", "微信"), // two launcher activities, one app
            PlanApps.App("notion.id", "Notion"),
        )

        assertEquals(2, ScheduleEditor.picker(installed).size)
        // And the picker searches like PlanApps does, so the page needs no second matching rule.
        assertEquals(listOf("com.tencent.mm"), ScheduleEditor.picker(installed, "tencent").map { it.pkg })
    }

    @Test
    fun aBrokenZoneIsReportedNotThrown() {
        val check = ScheduleEditor.check(
            draft().copy(zone = "Mars/Olympus"), null, "p1", "th", now,
        )

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.InvalidZone), check)
    }

    @Test
    fun anIntervalBelowOneMinuteIsRefused() {
        val check = ScheduleEditor.check(
            draft().copy(repeat = PlanRepeat.Interval, intervalMinutes = "0"), null, "p1", "th", now,
        )

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.InvalidInterval), check)
    }

    @Test
    fun theCheckNeverThrowsForAnInputThePageCanProduce() {
        // The page holds this method behind every keystroke; a throw here would be a crash in a text field. Each case
        // is named, so a regression says which field it broke.
        val hostile = mapOf(
            "empty content" to draft().copy(content = ""),
            "empty zone" to draft().copy(zone = ""),
            "unreadable time" to draft().copy(firstAt = "not a time"),
            "impossible clock" to draft().copy(repeat = PlanRepeat.Daily, clock = "99:99"),
            "weekly with no day" to draft().copy(repeat = PlanRepeat.Weekly, weekdays = emptySet()),
            "interval out of range" to draft().copy(repeat = PlanRepeat.Interval, intervalMinutes = "999999999"),
            "reminder with a condition" to draft().copy(condition = "x", reminder = true),
            "negative cooldown" to draft().copy(cooldownMinutes = "-5", condition = "whenever"),
            "malformed package" to draft().copy(targetPkg = "not a package!"),
        )
        hostile.forEach { (name, d) ->
            val result = runCatching { ScheduleEditor.check(d, null, "p1", "th", now) }
            assertTrue(result.exceptionOrNull() == null, "$name threw: ${result.exceptionOrNull()}")
            assertTrue(result.getOrNull() is ScheduleEditor.Check.Refused, "$name should be refused, got ${result.getOrNull()}")
        }
    }

    @Test
    fun anUnknownPackageFromATypedIdIsRefusedAtTheEditor() {
        // A host with no package list cannot answer this, so it does not pretend to (null skips the app check). With
        // the device's list in hand, a package that is not on it is refused here rather than at the due time.
        val check = ScheduleEditor.check(
            draft().copy(targetPkg = "com.nope"), null, "p1", "th", now,
            installed = listOf(PlanApps.App("com.tencent.mm", "微信")),
        )

        assertEquals(ScheduleEditor.Check.Refused(ScheduleEditor.Problem.TargetApp), check)
    }

    @Test
    fun aKnownPackageIsAccepted() {
        val apps = listOf(PlanApps.App("com.tencent.mm", "微信"))

        val check = ScheduleEditor.check(
            draft().copy(targetPkg = "com.tencent.mm"), null, "p1", "th", now, installed = apps,
        )

        assertTrue(check is ScheduleEditor.Check.Ready)
        assertEquals("com.tencent.mm", (check as ScheduleEditor.Check.Ready).plan.targetPkg)
    }

    @Test
    fun anInstalledPlanWhoseAppIsGoneStillPreviewsButIsRefusedOnSave() {
        // The app was uninstalled after the plan was saved. The page must say why instead of arming a run that will
        // fail at the due time, hours later, with nobody watching.
        val original = TriggerDefinition(
            id = "p1", threadId = "th", goal = "check the order", nextAtMs = now, calendarTime = "09:00",
            calendarZone = zone.id, targetPkg = "com.tencent.mm", source = TriggerSource.User,
        )

        val check = ScheduleEditor.check(
            original.toPlanDraft(), original, "p1", "th", now, installed = emptyList(),
        )

        assertEquals(ScheduleEditor.Check.Refused(ScheduleEditor.Problem.TargetApp), check)
    }

    @Test
    fun theLocalTimeFormatIsThePagesAndNotIso() {
        // The page shows "2026-11-06 09:00"; the preview is rendered from the same text the field holds, so a save
        // that echoed an ISO instant would need a second format and the two could drift.
        val ready = ScheduleEditor.check(draft(), null, "p1", "th", now) as ScheduleEditor.Check.Ready

        assertEquals("2026-11-06 09:00", formatPlanEditorTime(ready.plan.nextAtMs, zone.id))
    }

    @Test
    fun aWeeklyDraftWithoutAWeekdayIsRefusedRatherThanSilentlyDaily() {
        val check = ScheduleEditor.check(
            draft().copy(repeat = PlanRepeat.Weekly, weekdays = emptySet()), null, "p1", "th", now,
        )

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.InvalidWeekdays), check)
    }

    @Test
    fun aReminderDraftCannotAlsoCarryACondition() {
        val check = ScheduleEditor.check(
            draft().copy(reminder = true, condition = "price below 500"), null, "p1", "th", now,
        )

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.ReminderWithCondition), check)
    }
}
