package dev.pocketagent.agent

/** Pure state/event decisions shared by EngineSession and unit tests. */
enum class PlannerFailureKind { UNCONFIGURED, NETWORK, AUTH, NO_CREDIT, RATE_LIMITED, PARSE }

/**
 * The end of a run, as something the caller can render.
 *
 * [LaunchBlocked] is kept apart from [Key] because the engine could not even open the target app: that is not a
 * message about the run's outcome, and conflating the two would tell the owner the wrong thing.
 */
sealed interface TerminalMessage {
    /** The OS blocked the background launch of the target app. */
    data object LaunchBlocked : TerminalMessage
    data class Key(val key: TextKey) : TerminalMessage
}

object AgentLogic {
    /**
     * Whether a plan names an app the loop can act on.
     *
     * S4: this used to be `pkg == "dev.pocketagent.m0target"`, because a plan could only ever be the one
     * scripted inbox task. The general loop reads any app's screen, so that rule would now refuse the very
     * tasks it exists to run (the owner asking to check which Wi-Fi the phone is on). What still refuses an app is the blocklist
     * ([dev.pocketagent.engine.AppBlocklist]) and the dispatch gate's own-UI rules — not this.
     */
    fun supportsPackage(pkg: String): Boolean = pkg.isNotBlank()

    /**
     * Whether a plan for [pkg] may run the **scripted** `M1-send` scenario.
     *
     * That scenario is the M0 Inbox script: it opens the inbox, finds the recipient, fills the field and presses
     * send. It is the only actor the engine has today, so running it for any other app means driving that app
     * with the inbox's script. Another app becomes safe to act on when the general loop drives it — until then
     * the answer is this one package, and a plan for anything else is refused before it launches anything.
     */
    fun mayRunScriptedScenario(pkg: String): Boolean = pkg == "dev.pocketagent.m0target"

    /**
     * The same question, asked of a package that may already have been through [resolvePackage].
     *
     * In the single-APK build the inbox lives in **our own package**, so an inbox plan's `pkg` becomes
     * `ownPackage` before the belt check in `launchTargetFromForeground` runs. A rule that only knew the
     * planned name therefore refused the inbox itself, and the main path never launched the app it exists for.
     *
     * Rather than picking one call site to be right, the predicate answers the same before and after:
     * the standalone test app, and — only when this build bundles the inbox — our own package. A foreign
     * app is refused at either stage.
     */
    fun mayRunScriptedScenario(pkg: String, ownPackage: String, bundledInbox: Boolean): Boolean =
        pkg == "dev.pocketagent.m0target" || (bundledInbox && pkg == ownPackage)

    /**
     * What the scripted path should launch, or null when nothing may be launched.
     *
     * Pure, and separate from launching on purpose: the question "would this plan open an app, and which one"
     * is the one that regressed (the belt check ran on a *resolved* package), and it must be answerable
     * without an engine, a device or an Activity.
     */
    fun scriptedLaunchComponent(pkg: String, ownPackage: String, bundledInbox: Boolean): LaunchComponent? = when {
        // The standalone test app, in a build that does not bundle it.
        pkg == "dev.pocketagent.m0target" -> LaunchComponent(pkg, "$pkg.MainActivity")
        // The bundled inbox: in our own APK, and it is the inbox activity (resolved by the caller's list).
        bundledInbox && pkg == ownPackage -> LaunchComponent(pkg, null)
        else -> null
    }

    /** [activity] is null when the caller must resolve the inbox activity itself. */
    data class LaunchComponent(val pkg: String, val activity: String?)

    /** What the owner is told when a plan names an app the loop cannot drive yet. */
    fun scriptedRefusal(pkg: String): TextKey = TextKey.LoopNotReady

    /**
     * The bundled M0 Inbox lives in our own APK, so a plan that names the standalone
     * test app must target our package when the inbox activity is present in-process.
     */
    fun resolvePackage(planned: String, ownPackage: String, bundledInbox: Boolean): String =
        if (bundledInbox && planned == "dev.pocketagent.m0target") ownPackage else planned

    /**
     * What a failed plan should say.
     *
     * The provider's own failures come from [ModelFailure], the one table the display loop also uses: a
     * 401 means "the key was rejected" whether it arrived during planning or in the middle of a task, and
     * two tables would eventually disagree about that. Only the values that make no sense while planning
     * are mapped here (an unconfigured model, an unreadable reply).
     */
    fun plannerFailureKind(t: Throwable): PlannerFailureKind = when (val cause = ModelFailure.of(t)) {
        ModelFailure.KEY -> PlannerFailureKind.AUTH
        ModelFailure.CREDIT -> PlannerFailureKind.NO_CREDIT
        ModelFailure.RATE, ModelFailure.SERVER -> PlannerFailureKind.RATE_LIMITED
        ModelFailure.UNREACHABLE -> PlannerFailureKind.NETWORK
        ModelFailure.REPLY -> PlannerFailureKind.PARSE
        null -> when (t) {
            is PlannerUnavailable ->
                if (t.message?.contains("configured") == true) PlannerFailureKind.UNCONFIGURED else PlannerFailureKind.PARSE
            else -> PlannerFailureKind.PARSE
        }
    }

    fun acceptsRun(activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId.isNotBlank() && incomingRunId == activeRunId

    /**
     * M02: whether a progress event belongs to the run whose card is live.
     *
     * Separate from [acceptsRun] on purpose: a stopped run keeps `activeRunId` for fifteen seconds so the engine's
     * terminal message can still pass the strict filter, but its progress must stop the moment the owner presses
     * Stop. The session clears its live-progress id at that point, and this check is what makes a late event from
     * the cancelled loop (a slow-model timer, a step that was in flight) harmless.
     */
    fun acceptsProgress(liveRunId: String?, progress: dev.pocketagent.agent.display.RunProgress): Boolean =
        liveRunId != null && progress.runId.isNotBlank() && progress.runId == liveRunId

    fun rejectsSend(state: AgentUiState): Boolean = state.busy

    /** Engine-absent failure: end the live task row so `busy` clears and the next send is allowed. */
    fun engineAbsentState(state: AgentUiState, now: Long): AgentUiState = state.copy(
        rows = state.rows.map { row ->
            if (row is Row.Task && row.state !in setOf(TaskState.Done, TaskState.Stopped, TaskState.Failed)) {
                row.copy(state = TaskState.Failed, endedAt = row.endedAt ?: now)
            } else {
                row
            }
        },
        thinking = false,
        waiting = null,
        mood = Mood.Tripped,
    )

    fun startTimedOut(accepted: Boolean, elapsedMs: Long): Boolean = !accepted && elapsedMs >= 6_000

    /** A delayed receipt is only relevant while its own run is still active. */
    fun receiptMayApply(activeRunId: String?, runId: String, accepted: Boolean): Boolean =
        !accepted && activeRunId != null && activeRunId == runId

    fun terminalState(engineState: String, status: String = "", reason: String = ""): TaskState {
        if (reason == "body_equals_hint" && status == "NOT_DISPATCHED") return TaskState.Failed
        if (status == "NOT_DISPATCHED" && (reason == "auth_cancel" || reason == "denied" || reason == "approval_expired")) {
            return TaskState.Stopped
        }
        return when (engineState) {
        "COMPLETED" -> TaskState.Done
        "STOPPED" -> TaskState.Stopped
        "NEEDS_OWNER", "HANDOFF" -> TaskState.NeedsYou
        else -> TaskState.Failed
        }
    }

    /**
     * What the owner is told when a run ends: a [TextKey], not a sentence.
     *
     * This object is pure logic — unit tests build it with no Android runtime — so the wording cannot come from
     * here. The caller resolves the key through [Texts]; [TerminalMessage.Key] carries the distinction that must
     * not be lost on the way (a blocked launch is its own resource, not a generic failure).
     */
    fun terminalMessage(engineState: String, status: String, reason: String): TerminalMessage = when {
        backgroundLaunchBlocked(reason) && status == "NOT_DISPATCHED" -> TerminalMessage.LaunchBlocked
        reason == "body_equals_hint" && status == "NOT_DISPATCHED" -> TerminalMessage.Key(TextKey.TerminalBodyEqualsHint)
        engineState == "COMPLETED" -> TerminalMessage.Key(TextKey.TerminalSent)
        engineState == "STOPPED" && status == "NOT_DISPATCHED" -> TerminalMessage.Key(TextKey.TerminalStoppedNotDispatched)
        engineState == "STOPPED" -> TerminalMessage.Key(TextKey.TerminalStoppedUnknown)
        (engineState == "NEEDS_OWNER" || engineState == "HANDOFF") && status == "NOT_DISPATCHED" ->
            TerminalMessage.Key(TextKey.TerminalNeedsYouNotDispatched)
        engineState == "NEEDS_OWNER" || engineState == "HANDOFF" -> TerminalMessage.Key(TextKey.TerminalNeedsYouUnknown)
        status == "NOT_DISPATCHED" -> TerminalMessage.Key(TextKey.TerminalFailed)
        else -> TerminalMessage.Key(TextKey.TerminalUnknown)
    }

    /**
     * Opening history must not disturb a live task (B9): the session refuses while anything is
     * running or waiting, and the UI then asks the owner instead of resetting it.
     */
    fun mayRestoreHistory(state: AgentUiState, activeRunId: String?): Boolean = !state.busy && activeRunId == null

    /**
     * What a refusal to dispatch ends the run as (ENGINE-1124 review 9, b8-2).
     *
     * These are two different facts and used to be one: "the owner said no" is a run that stopped on purpose
     * ([TaskState.Stopped]), while "this dispatch could not happen" is a failure. Both used to arrive as
     * `EngineUnreachable` on a failed card — the device's own test path (Auto, not paired, the owner declining the
     * degraded screen) showed a model bubble claiming the engine was down, and a green "in progress" step under it.
     */
    fun refusalOutcome(declined: Boolean): TaskState = if (declined) TaskState.Stopped else TaskState.Failed

    /**
     * Whether a refusal belongs in the chat at all.
     *
     * Never: a refusal is a notice and the card's reason (§1 of the audit). This is a named constant rather than a
     * comment so the "no assistant row" half of b8-2 has something to assert.
     */
    const val REFUSAL_IS_NOT_AMODEL_LINE = true

    /** A task saved as Running ended when the app did; history never shows it as still going. */
    fun historyTaskState(state: TaskState): TaskState = if (state == TaskState.Running) TaskState.Stopped else state

    /** Any terminal agent-flow ends the run; the engine plan is already over. */
    /** Every agent-flow is the engine's last word on a run (its plan has ended, whatever the state — IDLE after a cancelled approval too). */
    fun shouldStopRunService(activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId == activeRunId

    /**
     * True when the card would show every step once: the positioned [steps] and the [upcoming] tail are disjoint
     * and neither repeats a label, and at most one step is Current.
     *
     * M1-REAL: the old body was `a + b <= a + b` — a tautology that could never catch the 6+5 duplicate the
     * device showed. The card draws `steps` plus `upcoming`, so a label appearing in both is the duplicate.
     */
    fun stepListIsSane(steps: List<Step>, upcoming: List<String>): Boolean {
        if (steps.isEmpty()) return false
        val labels = steps.map { it.text }
        return labels.size == labels.toSet().size &&
            upcoming.size == upcoming.toSet().size &&
            (labels.toSet() intersect upcoming.toSet()).isEmpty() &&
            steps.count { it.state == StepState.Current } <= 1
    }

    /** The engine could not open the target because the OS blocked a background launch. */
    fun backgroundLaunchBlocked(reason: String?): Boolean =
        reason == "target_unobservable" || reason == "foreground_launch_blocked"

    fun steps(planSteps: List<String>, state: TaskState, current: Int, waiting: Boolean, doneCount: Int): List<Step> {
        val done = when {
            state == TaskState.Done -> planSteps.size
            state == TaskState.Failed || state == TaskState.Stopped -> doneCount.coerceAtMost(planSteps.size)
            else -> current.coerceIn(0, planSteps.size - 1)
        }
        val visible = if (state == TaskState.Done) planSteps.size else (done + 1).coerceAtMost(planSteps.size)
        return planSteps.take(visible).mapIndexed { i, text ->
            Step(text, when {
                i < done -> StepState.Done
                waiting && i == done -> StepState.Waiting
                state == TaskState.Failed && i == done -> StepState.Failed
                // Review 10: a task that is over leaves nothing "under way". The step it stopped on is shown as
                // not reached (an owner Stop) or as the failure above, and because the list is cut at `visible`
                // there is no step left to render as a breathing green dot on an ended card — which is what a
                // Stopped task with `i == done` as Current did.
                state == TaskState.Stopped -> StepState.Failed
                else -> StepState.Current
            })
        }
    }
}

/** Rows with the newest [Row.User] carrying [quote]; the page calls this right after a send. */
fun quoteLastUser(rows: List<Row>, quote: Quote): List<Row> {
    val i = rows.indexOfLast { it is Row.User }
    if (i < 0) return rows
    val r = rows[i] as Row.User
    return rows.toMutableList().also { it[i] = r.copy(quote = quote) }
}
