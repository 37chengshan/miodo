package dev.pocketagent.agent.scheduling

import dev.pocketagent.trigger.PlanApps
import dev.pocketagent.trigger.PlanDraft
import dev.pocketagent.trigger.PlanValidation
import dev.pocketagent.trigger.ScheduleEditor
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.newPlanDraft
import dev.pocketagent.trigger.toCopyPlanDraft
import dev.pocketagent.trigger.toPlanDraft
import dev.pocketagent.trigger.upcoming

/*
 * TOOLS-1124 §3 — the schedules page's save path, as a class the page can hold.
 *
 * Mika splits the same two jobs the same way: the page edits a draft and calls `editedTrigger` (port already in
 * m0c-core, [ScheduleEditor]), and `LocalScheduleAdmin` is the thin door onto storage
 * (app/src/main/java/com/wangzan101/mika/task/LocalScheduleAdmin.kt, Apache-2.0, commit 6408516c — its constructor
 * takes the five operations as lambdas so the door is testable without Android). This is that door for this app,
 * with one difference stated where it happens: Mika's `ScheduleAdmin` is the *model's* tool and takes a threadId per
 * call, while here the model still plans through `SchedulePlanner` and this class serves the page, which has no
 * conversation to pass.
 *
 * The rule that matters is the one this class exists to make true: **what the page previews is what gets stored.**
 * [preview] and [save] both go through [ScheduleEditor.check], so the three times shown cannot come from a draft
 * other than the one that was saved.
 */
class PlanBook(
    /** Every plan on this device, in store order. */
    private val all: () -> List<TriggerDefinition>,
    /** Stores [plan]; [replace] keeps the existing plan's id and ledger. Returns whether the write happened. */
    private val write: (plan: TriggerDefinition, replace: Boolean) -> Boolean,
    private val remove: (id: String) -> Boolean,
    private val setEnabled: (id: String, enabled: Boolean) -> Boolean,
    private val runNow: (id: String) -> Boolean,
    /**
     * The installed apps, or null when this host cannot read a package list (a test, a preview).
     *
     * Null skips the "is it installed" check on save — see [ScheduleEditor.check] — which keeps every plan savable
     * on a host that has no package manager.
     */
    private val apps: () -> List<PlanApps.App>?,
    /** Ids for new plans. Injected so a test can pin them and a replay is byte-stable. */
    private val newId: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** The page's list of apps to choose from, narrowed by [query] as the owner types. */
    fun appChoices(query: String = ""): List<PlanApps.App> = apps()?.let { ScheduleEditor.picker(it, query) }.orEmpty()

    /** The app's name for [pkg], or the package itself when it is not installed any more. */
    fun appLabel(pkg: String?): String? = PlanApps.labelFor(pkg, apps().orEmpty())

    /** The draft a brand-new plan starts from: the editor's defaults, with nothing chosen yet. */
    fun newDraft(): PlanDraft = newPlanDraft(now())

    /** The draft an edit starts from: the plan as its own fields. */
    fun draftOf(plan: TriggerDefinition): PlanDraft = plan.toPlanDraft()

    /** The draft a copy starts from: same rules, fresh id, paused, no ledger. */
    fun copyDraftOf(plan: TriggerDefinition): PlanDraft = ScheduleEditor.copyOf(plan, newId(), now())

    /**
     * One open editor, with the plan id it will be saved under.
     *
     * The id is minted **here**, once per session, and not per save: a page that saves twice (a first save, then an
     * edit) must update one plan, not append a second. [copyOf] carries the id its copy draft was made with, which is
     * why a copy does not mint another either.
     */
    data class Session(
        val id: String,
        val draft: PlanDraft,
        /** The plan being edited; null for a new plan or a copy. */
        val original: TriggerDefinition? = null,
    ) {
        /** The same session with a new draft (a keystroke, a picker). The id does not move. */
        fun withDraft(next: PlanDraft): Session = copy(draft = next)
    }

    /** A session for a plan being edited: the plan's own id, thread and ledger. */
    fun open(plan: TriggerDefinition): Session =
        Session(id = plan.id, draft = plan.toPlanDraft(), original = plan)

    /** A session for a new plan or a copy, holding the id its draft already carries. */
    fun open(draft: PlanDraft): Session = Session(id = newId(), draft = draft)

    /** A session for a copy of [plan]: fresh id, its rules, paused, no ledger. */
    fun openCopyOf(plan: TriggerDefinition): Session =
        Session(id = newId(), draft = ScheduleEditor.copyOf(plan, newId(), now()))

    /** Validate [draft] and preview it without saving. The page calls this on every keystroke. */
    fun preview(draft: PlanDraft, original: TriggerDefinition? = null): ScheduleEditor.Check =
        ScheduleEditor.check(draft, original, original?.id ?: newId(), original?.threadId ?: DEVICE_THREAD, now(), apps())

    /**
     * Validate and store [draft]. Returns the checked result, so a refusal and a save are one call for the page.
     *
     * [original] non-null means the draft is an edit of it, and the plan keeps that plan's id, thread and ledger.
     * A copy passes null: it is a new plan, and its draft already carries a fresh id from [copyDraftOf].
     */
    fun save(draft: PlanDraft, original: TriggerDefinition? = null): ScheduleEditor.Check =
        save(Session(id = original?.id ?: newId(), draft = draft, original = original))

    /**
     * Save [session]: the id it was opened with, so two saves of one editor are one plan.
     *
     * This is the form the page should call. [save] with a bare draft stays as the older shape, and mints an id per
     * call — correct for a one-shot save, wrong for a page that can save twice, which is why [open] exists.
     */
    fun save(session: Session): ScheduleEditor.Check {
        val draft = session.draft
        val original = session.original
        val id = session.id
        val thread = original?.threadId ?: DEVICE_THREAD
        val checked = ScheduleEditor.check(draft, original?.copy(), id, thread, now(), apps())
        if (checked !is ScheduleEditor.Check.Ready) return checked
        // A store that refuses the write is reported as a refusal rather than thrown: the page has a field to point
        // at either way, and an exception here would crash a Compose save button.
        // Replace, not insert, when the plan already exists: a session saved twice is an edit the second time, and
        // inserting would either fail or (on a store that allows it) leave two plans with one id. Answering from the
        // store rather than from `original` is what makes "save, save" one plan with the last content.
        val exists = original != null || all().any { it.id == checked.plan.id }
        // A store that did not take the plan says so as itself. Borrowing "the time is wrong" sent the owner to fix a
        // time that was fine. Throwing is not an option either: this runs behind a Compose save button.
        if (!write(checked.plan, exists)) return ScheduleEditor.Check.Refused(ScheduleEditor.Problem.NotSaved)
        return checked.copy(preview = upcoming(checked.plan, now(), ScheduleEditor.PREVIEW_COUNT))
    }

    /** Pause or resume, by plan id. */
    fun pause(id: String, paused: Boolean): Boolean = setEnabled(id, !paused)

    /** Delete, by plan id; the page confirms first. */
    fun delete(id: String): Boolean = remove(id)

    /** Run one plan once now, without moving its own next time. */
    fun runOnce(id: String): Boolean = runNow(id)

    /** Every plan, as the page lists them. */
    fun plans(): List<TriggerDefinition> = all()

    companion object {
        /**
         * Plans made by hand are device-wide, not attached to a conversation.
         *
         * Mika made this exact move, and its LocalScheduleAdmin states why: plans are visible device-wide rather than
         * filtered by conversation, because a plan created on the plans page has no conversation that asked for it,
         * and filtering by one left the model unable to list what the owner could see. The page lists every plan;
         * this id exists only because the store requires one.
         */
        const val DEVICE_THREAD = "device"

        /** A book over the real device: the runtime's store and the phone's launcher list. */
        fun from(context: android.content.Context): PlanBook {
            val app = context.applicationContext
            return PlanBook(
                all = { dev.pocketagent.agent.trigger.TriggerRuntime.list(app) },
                write = { plan, replace ->
                    runCatching { dev.pocketagent.agent.trigger.TriggerRuntime.schedule(app, plan, replace) }.isSuccess
                },
                remove = { id -> dev.pocketagent.agent.trigger.TriggerRuntime.remove(app, id) },
                setEnabled = { id, enabled -> dev.pocketagent.agent.trigger.TriggerRuntime.setEnabled(app, id, enabled) },
                runNow = { id -> dev.pocketagent.agent.trigger.TriggerRuntime.runNow(app, id) },
                apps = {
                    runCatching {
                        dev.pocketagent.agent.InstalledApps(app).installed()
                            .distinctBy { it.pkg }
                            .map { PlanApps.App(it.pkg, it.label) }
                    }.getOrNull()
                },
                newId = { java.util.UUID.randomUUID().toString() },
            )
        }
    }
}
