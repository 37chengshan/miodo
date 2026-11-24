package dev.pocketagent.agent.scheduling

import dev.pocketagent.trigger.PlanApps
import dev.pocketagent.trigger.PlanRepeat
import dev.pocketagent.trigger.PlanValidation
import dev.pocketagent.trigger.ScheduleEditor
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * TOOLS-1124 §3: the schedules page can create, edit, copy, pause, run and delete, with no Compose involved.
 *
 * The store is a lambda pair and a list, so every rule here is a replay. The one rule the class exists for: the
 * times the page previewed are the times that were stored.
 */
class PlanBookTest {

    private val now = Instant.parse("2026-11-06T00:00:00Z").toEpochMilli()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val apps = listOf(PlanApps.App("com.tencent.mm", "微信"), PlanApps.App("notion.id", "Notion"))

    private class Store {
        val plans = linkedMapOf<String, TriggerDefinition>()
        var writes = 0
        var removes = 0
        var enables = 0
        var runs = 0
        var failWrites = false
    }

    private fun book(store: Store = Store(), ids: Iterator<String> = generateSequence(1) { it + 1 }.map { "id-$it" }.iterator()) =
        store to PlanBook(
            all = { store.plans.values.toList() },
            write = { plan, replace ->
                if (store.failWrites) {
                    false
                } else {
                    store.writes++
                    // Mirrors TriggerRuntime.schedule: replace keeps the stored plan's identity, an insert adds one.
                    if (!replace && store.plans.containsKey(plan.id)) false else {
                        store.plans[plan.id] = plan; true
                    }
                }
            },
            remove = { id -> store.removes++; store.plans.remove(id) != null },
            setEnabled = { id, enabled -> store.enables++; store.plans[id]?.let { store.plans[id] = it.copy(enabled = enabled); true } ?: false },
            runNow = { id -> store.runs++; store.plans.containsKey(id) },
            apps = { apps },
            newId = { ids.next() },
            now = { now },
        )

    private fun dailyDraft(content: String = "check the order") =
        dev.pocketagent.trigger.newPlanDraft(now, zone)
            .copy(content = content, repeat = PlanRepeat.Daily, clock = "09:00")

    @Test
    fun aPlanCreatedByHandIsStoredUnderAUserSourceAndStaysEnabled() {
        val (store, book) = book()

        val saved = book.save(dailyDraft()) as ScheduleEditor.Check.Ready

        assertEquals(TriggerSource.User, saved.plan.source)
        assertTrue(saved.plan.enabled)
        assertEquals(1, store.plans.size)
        assertEquals("check the order", store.plans.values.single().goal)
    }

    @Test
    fun theStoredNextTimeIsTheOneThePreviewShowed() {
        val (store, book) = book()
        val draft = dailyDraft()

        val previewed = book.preview(draft) as ScheduleEditor.Check.Ready
        val saved = book.save(draft) as ScheduleEditor.Check.Ready

        assertEquals(previewed.preview, saved.preview)
        assertEquals(3, saved.preview.size)
        assertEquals(saved.plan.nextAtMs, store.plans.values.single().nextAtMs)
    }

    @Test
    fun anEditKeepsThePlansIdAndLedger() {
        val (store, book) = book()
        val original = (book.save(dailyDraft()) as ScheduleEditor.Check.Ready).plan
            .copy(lastValue = "520", baselineValue = "520", baselineAtMs = now, lastFiredAtMs = now)
        store.plans[original.id] = original

        val saved = book.save(book.draftOf(original).copy(content = "check the price"), original)
            as ScheduleEditor.Check.Ready

        assertEquals(original.id, saved.plan.id)
        assertEquals("check the price", saved.plan.goal)
        assertEquals("520", store.plans.values.single().lastValue)
    }

    @Test
    fun aCopyGetsItsOwnIdIsPausedAndDoesNotCarryTheLedger() {
        val (store, book) = book()
        val original = (book.save(dailyDraft()) as ScheduleEditor.Check.Ready).plan
            .copy(conditionGoal = "price below 500", lastValue = "520", baselineValue = "520", baselineAtMs = now)
        store.plans[original.id] = original

        val copyDraft = book.copyDraftOf(original)
        val copy = book.save(copyDraft) as ScheduleEditor.Check.Ready

        assertTrue(copy.plan.id != original.id)
        assertFalse(copy.plan.enabled)
        assertNull(copy.plan.lastValue)
        assertNull(copy.plan.baselineValue)
        assertEquals("price below 500", copy.plan.conditionGoal)
        assertEquals(2, store.plans.size)
    }

    @Test
    fun theChosenAppSurvivesTheSaveAndIsNamedInTheList() {
        val (store, book) = book()

        val saved = book.save(dailyDraft().copy(targetPkg = "com.tencent.mm")) as ScheduleEditor.Check.Ready

        assertEquals("com.tencent.mm", store.plans.values.single().targetPkg)
        assertEquals("微信", book.appLabel(saved.plan.targetPkg))
    }

    @Test
    fun anAppThatIsGoneIsRefusedBeforeTheWrite() {
        val (store, book) = book()

        val refused = book.save(dailyDraft().copy(targetPkg = "com.removed.app"))

        assertEquals(ScheduleEditor.Check.Refused(ScheduleEditor.Problem.TargetApp), refused)
        assertEquals(0, store.writes)
    }

    @Test
    fun thePickerIsSearchableAndDeduplicated() {
        val apps = listOf(
            PlanApps.App("com.tencent.mm", "微信"),
            PlanApps.App("com.tencent.mm", "微信"),
            PlanApps.App("notion.id", "Notion"),
        )
        val book = PlanBook(
            all = { emptyList() }, write = { _, _ -> true }, remove = { true },
            setEnabled = { _, _ -> true }, runNow = { true },
            apps = { apps }, newId = { "id" }, now = { now },
        )

        assertEquals(listOf("Notion", "微信"), book.appChoices().map { it.label })
        // Both fields are searched: the label the owner reads and the id someone pasted. "wechat" is neither here
        // (the phone's label is 微信 and the id is com.tencent.mm), so it must answer nothing rather than everything.
        assertEquals(listOf("com.tencent.mm"), book.appChoices("tencent").map { it.pkg })
        assertTrue(book.appChoices("wechat").isEmpty())
    }

    @Test
    fun aHostWithNoPackageListStillSavesPlansWithAnApp() {
        // A preview host and the unit tests have no package manager. Refusing every plan with an app there would make
        // the feature look broken in exactly the environment it is reviewed in.
        val store = Store()
        val book = PlanBook(
            all = { store.plans.values.toList() }, write = { p, _ -> store.plans[p.id] = p; true },
            remove = { true }, setEnabled = { _, _ -> true }, runNow = { true },
            apps = { null }, newId = { "id" }, now = { now },
        )

        val saved = book.save(dailyDraft().copy(targetPkg = "com.tencent.mm"))

        assertTrue(saved is ScheduleEditor.Check.Ready)
        // With no list there is no label to read, so the package is shown as itself — not null, and never an
        // invented name.
        assertEquals("com.tencent.mm", book.appLabel("com.tencent.mm"))
    }

    @Test
    fun pausingAndResumingGoThroughTheSameDoor() {
        val (store, book) = book()
        val plan = (book.save(dailyDraft()) as ScheduleEditor.Check.Ready).plan

        assertTrue(book.pause(plan.id, true))
        assertFalse(store.plans.getValue(plan.id).enabled)
        assertTrue(book.pause(plan.id, false))
        assertTrue(store.plans.getValue(plan.id).enabled)
    }

    @Test
    fun runningOnceAndDeletingAreReportedHonestly() {
        val (store, book) = book()
        val plan = (book.save(dailyDraft()) as ScheduleEditor.Check.Ready).plan

        assertTrue(book.runOnce(plan.id))
        assertEquals(1, store.runs)
        assertTrue(book.delete(plan.id))
        assertEquals(1, store.removes)
        assertFalse("a plan that is gone cannot be deleted twice", book.delete(plan.id))
    }

    @Test
    fun twoSavesOfOneOpenEditorStoreOnePlan() {
        // The page saves on a button press and can save again (an edit after the first). Minting an id per save made
        // the second one a *second plan* — the owner's list quietly growing duplicates of the same schedule.
        val (store, book) = book()
        val session = book.open(book.newDraft().let { it.copy(content = "check the order") })

        val first = book.save(session) as ScheduleEditor.Check.Ready
        val second = book.save(session.copy(draft = session.draft.copy(content = "check the price")))
            as ScheduleEditor.Check.Ready

        assertEquals("one editor session is one plan: ${store.plans.keys}", 1, store.plans.size)
        assertEquals(first.plan.id, second.plan.id)
        assertEquals("check the price", store.plans.getValue(first.plan.id).goal)
    }

    @Test
    fun savingAfterACopyDraftAddsExactlyOnePausedPlan() {
        // A copy's session already carries its own id, so saving it twice must not mint a third plan — and it must
        // stay paused, because a duplicate that starts running is a duplicate the owner never agreed to.
        val (store, book) = book()
        val original = (book.save(book.open(book.newDraft().copy(content = "check the order")))
            as ScheduleEditor.Check.Ready).plan
        val copySession = book.openCopyOf(original)

        val copy = book.save(copySession) as ScheduleEditor.Check.Ready
        book.save(copySession)

        assertEquals("the original plus exactly one copy: ${store.plans.keys}", 2, store.plans.size)
        assertFalse(copy.plan.enabled)
        assertTrue(copy.plan.id != original.id)
    }

    @Test
    fun aStoreThatRefusesTheWriteIsReportedAsNotSaved() {
        // "The time is wrong" is a false reason for a storage failure: the owner would fix a time that was fine and
        // watch the save fail again.
        val (store, book) = book()
        store.failWrites = true

        val result = book.save(book.open(book.newDraft().copy(content = "check the order")))

        assertEquals(ScheduleEditor.Check.Refused(ScheduleEditor.Problem.NotSaved), result)
    }

    @Test
    fun aStoreThatRefusesTheWriteDoesNotReportSuccess() {
        val (store, book) = book()
        store.failWrites = true

        val result = book.save(dailyDraft())

        assertTrue("a failed write must not read as saved: $result", result is ScheduleEditor.Check.Refused)
        assertTrue(store.plans.isEmpty())
    }

    @Test
    fun everyPlanThePageListsIsTheStoresList() {
        val (store, book) = book()
        book.save(dailyDraft("first"))
        book.save(dailyDraft("second"))

        assertEquals(2, book.plans().size)
        assertEquals(setOf("first", "second"), book.plans().map { it.goal }.toSet())
        assertEquals(2, store.plans.size)
    }

    @Test
    fun aNewPlanGoesOnTheDeviceThreadNotAConversation() {
        // Mika made plans device-wide for the reason its LocalScheduleAdmin states: a plan the page made has no
        // conversation, and filtering by one hid it from the model that was asked to list the owner's plans.
        val (store, book) = book()

        book.save(dailyDraft())

        assertEquals(PlanBook.DEVICE_THREAD, store.plans.values.single().threadId)
    }

    @Test
    fun theEditorRefusesAndTheStoreIsNeverTouched() {
        val (store, book) = book()

        val refused = book.save(dailyDraft().copy(content = "   "))

        assertEquals(ScheduleEditor.Check.Refused(PlanValidation.MissingContent), refused)
        assertEquals(0, store.writes)
    }

    @Test
    fun aReminderWithNoAppIsJustAReminder() {
        val (store, book) = book()

        val saved = book.save(dailyDraft().copy(reminder = true)) as ScheduleEditor.Check.Ready

        assertNotNull(saved.plan.reminderText)
        assertNull(saved.plan.targetPkg)
        assertEquals(1, store.plans.size)
    }
}
