package dev.pocketagent.agent

/**
 * The agent module's user-facing copy, as keys rather than literals.
 *
 * The module is mostly pure logic: unit tests construct [AgentLogic], [FakeAgentSession] and [FixedPlanner]
 * with no Android runtime at all, so they cannot call `Context.getString`. Everything that shows a sentence to
 * the owner goes through this one door — the production implementation reads `res/values/strings.xml` (and its
 * `values-en` twin), a test passes its own fixed strings.
 *
 * A key that is missing from either string resource set is a build-time-visible gap, not a silent fallback:
 * the gate test in `:appui` walks every key against both files.
 */
interface Texts {
    /** The sentence for [key]; [args] fill its `%1$s` style placeholders, in order. */
    fun text(key: TextKey, vararg args: Any?): String
}

/**
 * Every sentence the agent says. The name is the resource's name minus its `agent_` prefix, so a missing
 * translation is easy to spot on both sides.
 */
enum class TextKey {
    /** "I can only do this in the test app for now; %1$s is not supported yet." */
    UnsupportedPkg,
    /** "I cannot drive this app yet: the general loop is not wired, so I will not open it." */
    LoopNotReady,

    /**
     * "Opening %1$s and working through what is on screen."
     *
     * The other announcement ([PlanReady]) names a recipient, which only a send task has. A task that asks the
     * agent to look something up in an app has nobody to send to, and telling the owner otherwise would be a
     * promise about a message that does not exist.
     */
    PlanReadyApp,
    /** "Approved automatically: to %1$s" — hands-off approved a step nobody was asked about. */
    AutoApproved,
    /**
     * "I don't work inside %1$s: banking, payment and password apps are off limits."
     *
     * Shown when the planner aims at an app on [dev.pocketagent.engine.AppBlocklist]; the engine refuses those
     * actions as `blocked_app`, and this is the sentence the owner sees instead of a silent failure.
     */
    BlockedApp,
    /** "I am still working on the previous task." */
    Busy,
    PlannerUnconfigured,
    PlannerNetwork,
    PlannerAuth,
    PlannerParse,
    PlannerRateLimited,
    /** "The model account is out of credit…" — HTTP 402. */
    PlannerNoCredit,
    EngineUnreachable,
    /** "The engine rejected this task: %1$s" */
    Rejected,
    CommandNotDelivered,
    TargetLaunchBlocked,

    /** The loop finished: "Done: %1$s" — %1$s is the answer it read off the screen. */
    LoopDone,

    /** The loop needs the owner: "I need you: %1$s" — %1$s is the question the model asked. */
    LoopAsk,

    /** The loop gave up and handed the task back: "I stopped: %1$s" — %1$s is the reason. */
    LoopHandedBack,

    /** The loop could not open the app: "I did not open %1$s: %2$s" — reason is one of the LaunchTarget refusals. */
    LoopLaunchRefused,

    /**
     * Auto could not get a hidden screen, so the task runs on the owner's screen: "I couldn't open a hidden
     * screen, so this one runs on yours."
     *
     * Said before the first step, because a task that quietly appears in front of the owner looks like the
     * setting did nothing — and it is the one thing Auto is allowed to fall back to, so it must be visible.
     */
    VirtualFellBack,

    /** Virtual-only has nowhere to run: "I can only run this on a hidden screen, and I couldn't open one." */
    VirtualUnavailable,

    // ---- why a run stopped, in the owner's terms (one key each, so both languages exist) ----
    ReasonTurns,
    ReasonTime,
    ReasonStranded,
    ReasonEngine,
    ReasonUncertain,
    /** "I could not read the screen of %1$s." */
    ReasonNoView,
    /** "you didn’t allow it, so I didn’t do it" */
    ReasonDeclined,
    /** "this phone has no screen lock, so I can’t check it’s you…" */
    ReasonNoLock,

    /**
     * The model service failed, one key per cause.
     *
     * These exist because every one of them used to be reported as "the phone would not carry out the
     * step": five different next steps (fix the key, top up, wait, wait longer, check the connection)
     * flattened into one sentence that pointed at the phone. Each names what the owner can do.
     */
    /** "the model service rejected the key — check it under Model & key" */
    ReasonModelKey,
    /** "the model account is out of credit" */
    ReasonModelCredit,
    /** "the model service is rate-limiting requests — try again in a moment" */
    ReasonModelRate,
    /** "the model service returned an error on its side" */
    ReasonModelServer,
    /** "I could not reach the model service" */
    ReasonModelUnreachable,
    /** "the model sent a reply I could not use" */
    ReasonModelReply,

    /** The action on a task card that opens the model page: "Open Model & key". */
    OpenModelAndKey,

    /** The task card's short label for each model failure; the chat line keeps the full sentence. */
    CardModelKeyShort,
    CardModelCreditShort,
    CardModelRateShort,
    CardModelServerShort,
    CardModelUnreachableShort,
    CardModelReplyShort,

    /** "Stopped." — the owner stopped a run that was not asking anything. */
    LoopStopped,

    // ---- a verified step, as the task card says it ----
    /** "Tapped “%1$s”" */
    StepTapped,
    /** "Typed into “%1$s”" */
    StepTyped,
    StepScrolled,
    StepWentBack,

    // ---- why an app was not opened ----
    RefusalNotInstalled,
    RefusalNoLauncher,
    RefusalBlocked,

    /** "Opening %1$s, sending this message to %2$s." */
    PlanReady,
    /** "This message was not sent." */
    NotSent,

    TerminalSent,
    TerminalStoppedNotDispatched,
    TerminalStoppedUnknown,
    TerminalNeedsYouNotDispatched,
    TerminalNeedsYouUnknown,
    TerminalFailed,
    TerminalUnknown,
    TerminalBodyEqualsHint,

    // ---- the queue and scheduled tasks ----

    /**
     * "Queued. I will start this when the current task finishes." — a send during a running task.
     *
     * Not a refusal: the owner's line is kept and will run, so this sentence has to say that rather than repeat
     * [Busy]'s "wait for it or tap stop", which was the old answer and is now wrong.
     */
    TriggerQueued,

    /** "Scheduled tasks may be late" — the exact-alarm notice's title. */
    TriggerAlarmTitle,

    /** "Allow exact alarms in system settings, or a scheduled task may start late." */
    TriggerAlarmBody,

    /** "Reminder" — the title of a reminder's notification. */
    TriggerReminderTitle,

    /** "This scheduled task did not start: %1$s" — one line in the conversation a failed scheduled run belongs to. */
    TriggerNotStarted,

    /** "Scheduled task finished." — the line a completed scheduled run ends with, when nobody asked in person. */
    TriggerFinished,

    // ---- waiting for the owner (W2a) ----

    /** "A verification step needs you." — the wait card when a captcha is in the way. */
    OwnerReasonCaptcha,

    /** "This needs your payment." */
    OwnerReasonPayment,

    /** "Sign in on the phone and I'll carry on." */
    OwnerReasonLogin,

    /** "I need the verification code." */
    OwnerReasonCode,

    /** "I couldn't move the app to your screen. Use the live view to do it here, then tap Handled." */
    OwnerMoveFailed,

    /** "The owner finished it." — the answer a run records when they say they did it themselves. */
    OwnerFinishedAnswer,

    /**
     * "Still waiting on you: %1$s" — a hand-over nobody answered, said again every fifteen minutes.
     *
     * Mika's rule is that an unanswered hand-over is re-announced and never becomes a failure; the sentence is what
     * that re-announcement says in the conversation.
     */
    OwnerStillWaiting,

    /**
     * "Picking up where I stopped: %1$d steps were already done.\n%2$s" — what a resumed run is told.
     *
     * Part of the *task text*, not decoration: the model reads it, so it says plainly what already happened and
     * therefore must not be done again.
     */
    ResumeAlreadyDone,

    /** The preview/demo plan [FixedPlanner] and [FakeAgentSession] hand out. */
    DemoTitle,
    DemoApp,
    DemoTo,
    DemoBody,
    DemoStepOpen,
    DemoStepFill,
    DemoStepApprove,
    DemoStepSend,
    DemoWorking,
    DemoApproved,
    DemoDenied,
}
