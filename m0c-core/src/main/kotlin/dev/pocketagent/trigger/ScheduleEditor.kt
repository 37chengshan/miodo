package dev.pocketagent.trigger

/*
 * TOOLS-1124 §3 — the schedules page's one door, with no Compose in it.
 *
 * Mika's page renders its preview and saves through the same `editedTrigger` call in the same dialog
 * (app/src/main/java/com/wangzan101/mika/ui/PlanEditorDialog.kt, Apache-2.0, commit 6408516c), which is what stops
 * "will run at 09:00" from becoming "runs at 10:00" on save. That call is already ported here
 * ([editedTrigger] in PlanEditor.kt); what this object adds is the three things a *page* needs around it:
 *
 *  - one checked answer instead of an exception to catch on every keystroke;
 *  - the preview computed from the same checked plan, so the two cannot drift;
 *  - the app picker's list and its search, so the page needs no matching rule of its own.
 *
 * Nothing here touches storage: [ScheduleAdmin] and the host own that, and a page that has a [ScheduleEditor.Check.Ready]
 * saves [ScheduleEditor.Check.Ready.plan] through them.
 */
object ScheduleEditor {

    /** Everything the page can be told to fix, one value per field it can point at. */
    sealed interface Problem {
        /** One of the editor's own rules — a time, a zone, a clock, the content. Unchanged from Mika's set. */
        data class Field(val reason: PlanValidation) : Problem

        /**
         * The chosen app is not installed (or the id is not a package id at all).
         *
         * Deliberately *not* a [PlanValidation] value: that enum is shared with the model's scheduling path, whose
         * messages are one `when` in the session (EngineSession.kt `problemText`), and a new case there would be
         * another session's file to change for a field the model never fills. This is the page's own problem, said
         * with the page's own sentence: install it, or pick another app.
         */
        data object TargetApp : Problem

        /**
         * The plan was checked and then the store did not take it.
         *
         * Its own value rather than a borrowed field reason: "the time is wrong" sends the owner to fix a time that
         * was fine, and the save fails again. Storage failing is its own sentence — "could not save, try again" —
         * which is the only true thing to say at that point.
         */
        data object NotSaved : Problem
    }

    /** What the page shows for one draft: a checked plan with its preview, or the one thing to fix. */
    sealed interface Check {
        /**
         * The draft is savable.
         *
         * [preview] is rendered from [plan], not from the draft: the times shown are the times that will be armed.
         * For a one-shot that is one entry; empty only for a plan with no future run at all.
         */
        data class Ready(val plan: TriggerDefinition, val preview: List<Long>) : Check

        /** The draft cannot be saved; [problem] is the field to point at. */
        data class Refused(val problem: Problem) : Check {
            /** Convenience for the common case: a refusal that is one of the editor's own rules. */
            constructor(reason: PlanValidation) : this(Problem.Field(reason))

            /** The editor's rule, or null when the refusal is about the app. */
            val reason: PlanValidation? get() = (problem as? Problem.Field)?.reason
        }
    }

    /**
     * Validates [draft] and, when it holds, produces the plan and its next three runs.
     *
     * [original] is the plan being edited, or null for a new one or a copy: an edit keeps its id, thread and ledger
     * (see [editedTrigger]), and a new plan takes [newId]/[threadId]. A copy is a new plan whose draft was made by
     * [copyOf], so it passes null here.
     *
     * [installed] is the device's list, or null when the caller has not read one. Null means "do not check the app":
     * a host with no package manager (a preview, a replay) must not be unable to save every plan with an app on it.
     * A non-null list that does not contain the plan's app refuses the save — that is the uninstalled case, and it
     * must be said now rather than at the due time.
     */
    fun check(
        draft: PlanDraft,
        original: TriggerDefinition?,
        newId: String,
        threadId: String,
        nowMs: Long,
        installed: List<PlanApps.App>? = null,
    ): Check {
        val target = draft.targetPkg?.trim()?.takeIf { it.isNotEmpty() }
        if (target != null) {
            if (!PACKAGE_ID.matches(target)) return Check.Refused(Problem.TargetApp)
            if (installed != null && installed.none { it.pkg == target }) {
                return Check.Refused(Problem.TargetApp)
            }
        }
        val plan = try {
            // The page's source is the owner: a plan typed by hand is not the model's, and the field is shown as
            // "created by you" on the plans page.
            editedTrigger(draft, original, newId.ifBlank { original?.id ?: newId }, threadId, nowMs, TriggerSource.User)
        } catch (e: PlanValidationException) {
            return Check.Refused(e.reason)
        } catch (e: IllegalArgumentException) {
            // A field [TriggerDefinition] refuses but the editor cannot name (a clock with seconds, a package id the
            // draft conversion did not catch). Refused rather than thrown: this runs behind every keystroke.
            return Check.Refused(PlanValidation.InvalidFirstTime)
        }
        return Check.Ready(plan, upcoming(plan, nowMs, PREVIEW_COUNT))
    }

    /**
     * The draft a copy starts from.
     *
     * Mika's copy rule, unchanged: a fresh id, the same content and rules, paused, and no ledger — a duplicated plan
     * has never run. [nowMs] is needed because an expired one-shot must suggest a future time instead of copying the
     * past one and being refused on save.
     */
    fun copyOf(original: TriggerDefinition, newId: String, nowMs: Long): PlanDraft =
        original.toCopyPlanDraft(nowMs).copy(enabled = false)

    /**
     * The apps the picker offers, de-duplicated and sorted; [query] narrows it as the owner types.
     *
     * Two launcher activities of one app are one row, because a person thinks of one app — the same fold
     * `installedAppLines` does for the planner's prompt.
     */
    fun picker(apps: List<PlanApps.App>, query: String = ""): List<PlanApps.App> =
        PlanApps.search(query, apps.distinctBy { it.pkg })

    /** How many runs the editor previews. Mika shows three; the plans page shows the same number under a row. */
    const val PREVIEW_COUNT = 3
}
