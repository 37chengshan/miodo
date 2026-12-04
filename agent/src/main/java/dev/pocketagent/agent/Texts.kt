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
    /**
     * "I don't work inside %1$s: banking, payment and password apps are off limits."
     *
     * Shown when the planner aims at an app on [dev.pocketagent.engine.AppBlocklist]; the engine refuses those
     * actions as `blocked_app`, and this is the sentence the owner sees instead of a silent failure.
     */
    BlockedApp,
    /** "I am still working on the previous task." */
    Busy,

    /**
     * "I cannot send that message again while this task is running" — C5's refusal.
     *
     * Its own sentence rather than [Busy]: the owner tapped a specific message, and "wait or tap stop" describes a
     * conversation they are trying to start, not one they are in.
     */
    RetryWhileBusy,
    /** "That is not one of your messages, so there is nothing to send again." */
    RetryNotYours,
    /** "That message has no words to send again." */
    RetryBlank,
    PlannerUnconfigured,
    PlannerNetwork,
    PlannerAuth,
    PlannerParse,
    PlannerRateLimited,
    /** "The model account is out of credit…" — HTTP 402. */
    PlannerNoCredit,
    /** "The current model cannot read image attachments." */
    AttachmentVision,
    EngineUnreachable,
    /** "The engine rejected this task: %1$s" */
    Rejected,
    CommandNotDelivered,
    TargetLaunchBlocked,

    /** The loop finished: "Done: %1$s" — %1$s is the answer it read off the screen. */
    LoopDone,

    /**
     * "The answer's claims were found on screen (%1$s)" — the apps named where they were found, or empty.
     *
     * The wording says what the check can prove. It cannot prove an answer is *correct*, and a sentence that implied
     * it could would be trusted more than the check deserves.
     */
    VerdictVerified,

    /**
     * "%1$d part(s) of the answer could not be found on screen" — the count, then the advice to look.
     *
     * Deliberately not "the answer is wrong": the phone not showing something and the answer being false are
     * different, and only the first is what was checked.
     */
    VerdictUnverified,

    /**
     * "The calendar is open on your screen — confirm the save there."
     *
     * The loop's answer when a calendar intent was handed over: the editor is open on the owner's own screen — the
     * task's display is collected when the task ends, and an editor on it would vanish before anyone could save — and
     * saving it is the owner's act, not this app's. It is a sentence rather than the intent's own words because what
     * the owner needs to know is that one more tap is expected, on a screen they can see.
     */
    CalendarHandedOver,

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

    /**
     * Auto has no hidden screen and the owner is *not* in our chat: "I couldn't open a hidden screen. Shall I
     * run this on yours?" — the question, before anything is opened.
     *
     * AUTO-STALL: the run that produced this report opened Settings over the chat with no sentence and no card.
     * Starting an app in front of someone who is reading their messages is an interruption they did not agree
     * to, so when they are elsewhere the run asks, and the card's own buttons are the answer.
     */
    VirtualFallbackAsk,

    /** Virtual-only has nowhere to run: "I can only run this on a hidden screen, and I couldn't open one." */
    VirtualUnavailable,

    /** The owner was asked about running on their screen and said no: "All right, I didn't open it." */
    VirtualFallbackDeclined,

    /** The owner was asked and did not answer in time: "You didn't answer, so I didn't open it." */
    VirtualFallbackUnanswered,

    // ---- why a run stopped, in the owner's terms (one key each, so both languages exist) ----
    /**
     * F5C item 7: the model call failed. Its own sentence, because "the phone refused" is a different fact and a
     * different next step (check the network / the key, not the phone).
     */
    ReasonModelFailed,

    /**
     * F5C item 7: the loop spent a budget — its steps ([dev.pocketagent.agent.display.LoopHandback.STEP_BUDGET]),
     * its tokens or its wall time. One sentence for the three, because to the owner they are one fact ("it was
     * allowed this much and used it") and the loop's own word for which one is in the handback's detail.
     */
    ReasonStepBudget,

    /** F5C item 7: the loop gave up on its own (a guard fired, or the model stopped acting). */
    ReasonLoopGaveUp,

    ReasonTurns,
    ReasonTime,
    ReasonStranded,

    /**
     * "the same step kept landing on the same screen, and trying something else did not help".
     *
     * Distinct from [ReasonStranded]: that one says nothing on screen changed, this one says the run kept doing
     * the same thing anyway — which is the model's behaviour, not the phone's.
     */
    ReasonStalled,

    /**
     * The step the loop inserts when it dismisses an ad or a permission sheet.
     *
     * The label is the button's own text, which is already in the app's language; only the sentence around it
     * needs translating.
     */
    PopupClosed,
    ReasonEngine,
    ReasonInternal,
    ReasonUncertain,
    /** "I could not read the screen of %1$s." */
    ReasonNoView,

    /** b16: the display the task was on no longer exists (the helper/pairing went away under it). */
    ReasonDisplayLost,

    /** V-04/H17: the system refused to open the target on the task's display. Names the app. */
    LaunchBlockedBySystem,

    /** H8/H18: the app's process is gone (no application window on the task's display). Names the app. */
    ReasonAppClosed,

    /** Repeated launch failures or startup crashes prevented the target app from opening. Names the app. */
    ReasonAppLaunchFailed,

    /** H8/H18, V-17: a window with zero nodes, or taps on an unchanged empty screen. Names the app. */
    ReasonEmptyTree,

    /**
     * WeChat's tree is empty because its own accessibility mode is off; names the app and the setting.
     *
     * Its own key rather than a variant of [ReasonEmptyTree]: the next step is inside WeChat's settings, and the
     * sentence says where, instead of telling the owner the app cannot be read at all.
     */
    ReasonWeChatTree,
    ReasonVirtualFrameStale,
    LaunchLandingUnverified,

    /** The owner skipped the model's question; nothing was answered, so the run ended cleanly. */
    ReasonOwnerSkipped,

    /** The owner never answered the model's question within the wait; the run ended instead of staying frozen. */
    ReasonOwnerTimeout,

    /** A confirmation's question, from the model's declared purchase: target, content, amount. */
    ConfirmAsk,

    /** The affirmative choice on [ConfirmAsk]. */
    ConfirmAskYes,

    /** The negative choice on [ConfirmAsk]. */
    ConfirmAskNo,

    /**
     * TOOLS-1124 A1–A3: the screen is readable, but the app in front is not one this task may act on.
     *
     * A different sentence from [ReasonNoView] on purpose. The 5560 run told the owner "I could not read the screen of
     * 设置" about a screen that was perfectly readable; saying which app is actually in front is both true and the
     * thing they need to decide what to do.
     */
    ReasonOtherApp,

    /**
     * TOOLS-1124 c11: the phone kept refusing steps mechanically and the retry bound ran out.
     *
     * Not the engine's sentence: nothing was refused that the owner could fix, and every attempt provably did nothing.
     * What they need to know is that the screen would not move, not which rule counted.
     */
    ReasonStuckMechanical,

    /**
     * TOOLS-1124 c10, requirement 4: what a `Blocked` card says when the gate gave a reason but no human kind.
     *
     * The rules that are not a captcha, a payment, a login or a code used to arrive as a null detail, so the card was
     * a question mark. These name the *class* of stop, never the owner's data: "something in the way of this step"
     * with the rule underneath is honest, where an empty card is not.
     */
    OwnerBlockedForeground,
    OwnerBlockedUnobservable,
    OwnerBlockedChanged,
    OwnerBlockedOther,
    /** "you didn’t allow it, so I didn’t do it" */
    ReasonDeclined,
    /** "this phone has no screen lock, so I can’t check it’s you…" */
    ReasonNoLock,

    /** "you did not unlock the phone, so I stopped; unlock it and ask me again" — the W1d locked-phone stop. */
    ReasonLocked,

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

    /**
     * The model gave no action, even after reminders (c15).
     */
    ReasonModelNoAction,

    /**
     * "this page blocks screenshots, so I cannot see it — you take it from here".
     *
     * A FLAG_SECURE window captures as a flat colour and may withhold its accessibility tree too, so neither of
     * the two ways to read a screen works. Mika hands these to the owner for the same reason; saying "I cannot
     * read the screen" without saying why would have them retry a task that cannot succeed.
     */
    ReasonProtectedScreen,
    /** VD-1124 §3: the app left the agent's display for the owner's and could not be pulled back. */
    ReasonEscapedToMain,

    /** The action on a task card that opens the model page: "Open Model & key". */
    OpenModelAndKey,

    /** The task card's short label for each model failure; the chat line keeps the full sentence. */
    CardModelKeyShort,
    CardModelCreditShort,
    CardModelRateShort,
    CardModelServerShort,
    CardModelUnreachableShort,
    CardModelReplyShort,
    /** "the model did not act" */
    CardModelNoActionShort,

    /** "Stopped." — the owner stopped a run that was not asking anything. */
    LoopStopped,

    /**
     * M11: the seven ways a system intent (an alarm, a countdown, a calendar event, a settings page) can fail.
     *
     * One key per refusal code, because each is a different next step: no clock app means "do it on the screen",
     * a third-party handler means "this phone's clock is not the system one", a 25th hour means "the model asked
     * for something that is not a time". The codes themselves live in `dev.pocketagent.sysintent.Refusal`.
     */
    IntentNoHandler,
    IntentThirdPartyHandler,
    IntentWorkProfile,
    IntentNotApproved,
    IntentInvalidExtras,
    IntentAlarmDate,
    IntentAlarmDateWithDays,
    IntentAlarmTimeInPast,
    IntentAlarmDateRequiresUi,
    AlarmDetailsRequired,
    AlarmDateManual,
    AlarmTomorrowTryLater,
    AlarmLocalVerified,
    AlarmLocalVerifiedWithLabel,
    AlarmLocalUnconfirmed,
    AlarmLocalSubmittedUnconfirmed,
    PhoneAutoRotateOn,
    PhoneAutoRotateOff,
    IntentLaunchFailed,
    IntentNotSupported,

    /**
     * "Couldn't mute %1$s — it may make sound."
     *
     * Said once when a mute was wanted and did not take (no shell channel, the platform refused the write, or the
     * read-back does not show the mode). A task that beeps in a meeting reads as a task that does not work, and
     * silence about it would hide why. The two outcomes that need no sentence — a mute that took, and one skipped
     * because the owner has the app in their hands — are chosen by [MuteCopy], not by the callers.
     */
    MuteFailed,

    /**
     * The phone-control helper (the accessibility service) is switched off, so nothing can be driven.
     *
     * Four keys, because the four situations need four different next steps: ask the owner to allow the repair,
     * say it worked, say it failed, and say this phone has no paired channel to write the setting through.
     */
    AccessibilityOff,
    AccessibilityRepaired,
    AccessibilityRepairFailed,
    AccessibilityNoChannel,

    // ---- a verified step, as the task card says it ----
    /** "Tapped “%1$s”" */
    StepTapped,
    /** "Typed into “%1$s”" */
    StepTyped,
    StepScrolled,
    StepWentBack,
    StepTappedSpot,
    StepTypedText,
    StepHeld,
    StepHeldSpot,
    StepPressedKey,
    StepSetAlarm,
    StepSetTimer,
    StepAddEvent,
    StepOpenSettings,
    StepTappedText,
    StepOpenedApp,
    StepScrolledTo,
    StepWaitedFor,
    StepWaitedGone,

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

    /**
     * "Notifications are off, so a reminder may not appear at the due time."
     *
     * The plan is still saved and still runs: what the owner loses is *seeing* it. Saying so where the save happens
     * is the difference between "nothing happened" and "it will run, but you may not be told".
     */
    TriggerNotificationsOff,

    /** M08a: the three receipts of a send. */
    /** "Sent to %1$s" — the message is on the conversation and nothing is left in the box. */
    SendDelivered,

    /** "I tapped send but could not confirm it arrived — please check" (the Unknown case, said as it is). */
    SendUnknown,

    /** "Not sent — the draft is still there, and I did not retry." */
    SendNotSent,
    SendUnconfirmed,

    /**
     * B4: a durable send the last process reserved and could not confirm.
     *
     * The card on session start; it points at the conversation and deliberately offers no retry, because the tap
     * may already have reached the screen.
     */
    SendRecoveryPending,

    /** B4: the returning screen proved the message did go out. */
    SendRecoveryConfirmed,

    /** B4: the returning screen proved the message did not go out. */
    SendRecoveryNotSent,

    /** B4: the returning screen proves neither; the reservation keeps blocking and the owner must look. */
    SendRecoveryUnknown,

    SendReviewOwnerOnly,
    SendReviewUnavailable,
    SendReviewPrompt,
    SendReviewSaved,
    SendReviewKept,


    /** C4: one attachment the run could not read, with the adapter's stable code: `%1$s` name, `%2$s` code. */
    AttachmentProblem,

    /** M08b: why a send was refused before the tap, one sentence per code. */
    SendRefusedWrongApp,
    SendRefusedWrongConversation,
    SendRefusedBodyChanged,
    SendRefusedStale,
    SendRefusedUnreadable,
    SendRefusedNotApproved,

    /** M08c: the screen shows two distinct same-named conversations; the run hands back instead of guessing. */
    SendRefusedAmbiguousConversation,

    /** M08c: these words to this conversation may already have gone; the ledger will not repeat them unconfirmed. */
    SendRefusedAlreadyPending,

    /** M08c: the send record could not be made durable, so the send was refused rather than left unrecorded. */
    SendRefusedLedgerUnavailable,
    SendRefusedUnrecognisedControl,

    /** WeChat's page has no readable tree; the sentence names WeChat's own accessibility switch. */
    SendRefusedWeChatUnreadable,

    /**
     * M07a: "Temporarily switching to %1$s" — the card line for an app the model added mid-run that the owner's
     * confirmation already covers. The state machine hands over the app's name; the sentence is copy.
     */
    CrossAppInserted,
    CrossAppUnavailable,
    CrossAppRequiresVirtual,
    CrossAppStageUnverified,
    ApprovalTimedOut,

    /** "Reminder" — the title of a reminder's notification. */
    TriggerReminderTitle,

    /** "This scheduled task did not start: %1$s" — one line in the conversation a failed scheduled run belongs to. */
    TriggerNotStarted,

    /** "Scheduled task finished." — the line a completed scheduled run ends with, when nobody asked in person. */
    TriggerFinished,

    // ---- W1f: what the chat says when the owner makes a plan by talking ----
    /**
     * "Every day at 08:00, starting tomorrow: %2$s. Next: %3$s."
     *
     * One key per repeat shape, because "every day at 8" and "in twenty minutes" are different sentences and a
     * single template with a filled-in phrase reads like a form letter. [ScheduleConfirmation] picks the key;
     * the arguments are the plan's own words for the time, the goal and the next runs.
     */
    ScheduleOnce,
    ScheduleInterval,
    ScheduleDaily,
    ScheduleWeekly,
    /** The same four, for a fixed reminder (delivered as text, no model, no app). */
    ScheduleReminderOnce,
    ScheduleReminderInterval,
    ScheduleReminderDaily,
    ScheduleReminderWeekly,
    /** "…and tell me each time it does / …only when it changes" — the condition clause, appended. */
    ScheduleConditionEachTime,
    ScheduleConditionOnChange,
    /** "I saved it, but this phone does not allow exact alarms, so it may start late." */
    ScheduleAlarmLate,
    /**
     * The relative parts of a "next run" phrase: "tomorrow %1$s", "in %1$s minutes", "in %1$s hours".
     *
     * Relative words rather than a clock time for anything under an hour, and "tomorrow" rather than a date for
     * the next day: a person planning 明天八点 reads their own words back. A model paraphrase is not used for
     * this, because the sentence must agree with the alarm exactly.
     */
    ScheduleTomorrow,
    ScheduleInMinutes,
    ScheduleInHours,
    /** "I could not save that plan: %1$s" */
    ScheduleNotSaved,

    /** b18: the fragment used when a plan could not be saved and no specific reason was given. */
    ScheduleUnknownReason,
    /** "When should I do that? Give me a time, like “tomorrow at 8” or “every day at 8”." */
    ScheduleNeedsTime,
    /** The reason fragments [ScheduleNotSaved] and the chat use for a refusal (one per [PlanValidation]). */
    ScheduleBadTime,
    ScheduleTimePast,
    ScheduleBadClock,
    ScheduleBadWeekdays,
    ScheduleBadInterval,
    ScheduleBadZone,
    ScheduleBadCooldown,
    ScheduleEmptyGoal,
    /** "A reminder cannot also have a condition — tell me which one you want." */
    ScheduleReminderWithCondition,
    /** "That plan is too long for me to keep." */
    ScheduleTooLong,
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

    // ---- W4a: memory the owner asked for by talking ----
    /** "Saved: %1$s" — the confirmation after storing one memory. */
    MemorySaved,
    /** "Saved: %1$s (replacing what I had)" — said when the same content was already there. */
    MemoryUpdated,
    /** "I forgot: %1$s" / the line a successful forget ends with. */
    MemoryForgotten,
    /** "I could not tell which one you meant; say a few more words." */
    MemoryNothingToForget,
    /** "I did not save that: %1$s" — with the reason fragment appended. */
    MemoryRefused,
    /** "I cannot remember passwords or codes — please keep them somewhere else." */
    MemoryRefusedPassword,
    /** "I cannot remember card or ID numbers — please keep them somewhere else." */
    MemoryRefusedPayment,
    /** "I cannot remember API keys or tokens." */
    MemoryRefusedApiKey,
    /** "That is too long for one memory." */
    MemoryRefusedTooLong,
    /** "There is nothing there to store." */
    MemoryRefusedEmpty,
    /** "My memory is full — delete something on the memory page first." */
    MemoryRefusedFull,
    /** "Time to undo has passed." */
    MemoryUndoExpired,
    MemoryRestored,
    /** "Those memories are gone." — after clear-all, with the count as %1$d. */
    MemoryCleared,

    // ---- M04: the sentences a settings request is answered with ----

    /** "Done — I'm %1$s now." — persona.agentName was set. */
    SettingsAgentNameSet,
    /** "Done — back to the default name." — persona.agentName was cleared. */
    SettingsAgentNameCleared,
    /** "Got it, I'll call you %1$s." — persona.ownerName was set. */
    SettingsOwnerNameSet,
    /** "Got it — no special name for you." — persona.ownerName was cleared. */
    SettingsOwnerNameCleared,
    /** "%1$s mode is on." — appearance.theme was set, with the localized mode word as %1$s. */
    SettingsThemeSet,
    /** "Target set to %1$s fps for the next preview." — live.fps was set. */
    SettingsFpsSet,

    /** M13a: "Easter eggs are on" — the cat may pop up now and then. */
    SettingsDelightOn,

    /** M13a: "Easter eggs are off" — quiet from now on, and the settings page can still turn them back on. */
    SettingsDelightOff,
    /** "That didn't save; nothing changed." — the write or its read-back did not hold. */
    SettingsFailed,
    /** "Opening settings." — a settings page was requested; navigation is the host's job. */
    SettingsOpen,
    /** "I didn't catch which setting that was — say it again?" — an invalid or unknown proposal. */
    SettingsUnclear,
    /** "Settings only change from what you say now — say it again?" — a queued/scheduled line tried to write. */
    SettingsNotOwnTurn,
    /** "I'm %1$s." — the value read for persona.agentName. */
    SettingsGetAgentName,
    /** "I call you %1$s." — the value read for persona.ownerName. */
    SettingsGetOwnerName,
    /** "I don't call you anything special yet." — persona.ownerName is unset. */
    SettingsGetOwnerNameUnset,
    /** "The theme is %1$s." — the value read for appearance.theme, as the localized mode word. */
    SettingsGetTheme,
    /** "The preview target is %1$s fps." — the value read for live.fps. */
    SettingsGetFps,
    /** The localized words for the three appearance modes; also used inside the set/get sentences. */
    SettingsThemeSystem,
    SettingsThemeLight,
    SettingsThemeDark,

    // ---- M04b: the second batch's replies ----

    /** "Now %1$s: %2$s." — one generic sentence for a second-batch setting's current value. */
    SettingsGetLine,
    /** "%1$s is now %2$s." — one generic receipt for a second-batch setting that was written. */
    SettingsSetLine,
    /** "That one needs your own confirmation — opening the settings page." — between NeedsOwner and navigation. */
    SettingsNeedsOwner,
    /** "Overlay permission is not granted; allow it in system settings, then open the preview." */
    SettingsOverlayPermission,
    /** "Screen-derived sends always ask you to review them; that cannot be turned off." */
    SettingsPolicyLocked,

    /**
     * M9: "12 345 tokens today (12 calls) · 98 765 in the last 7 days%4$s."
     *
     * Args: today's tokens, today's calls, the window's tokens, and either [SettingsUsageTop]'s sentence or "".
     */
    SettingsUsageLine,

    /** M9: ", most by %1$s" — appended to [SettingsUsageLine], or "" when nothing was spent yet. */
    SettingsUsageTop,

    /** M5: the owner-facing name of the reasoning level setting, used by the generic get/set sentences. */
    SettingsLabelReasoning,

    /** M5: "the provider's default" — no level was chosen, so no field is sent. */
    SettingsReasoningAuto,

    /** The owner-facing names of the second-batch settings, used by the generic get/set sentences. */
    SettingsLabelAsr,
    SettingsLabelTtsVoice,
    SettingsLabelTtsFallback,
    SettingsLabelApproval,
    SettingsLabelSendPreview,
    SettingsLabelRunMode,
    SettingsLabelOverlay,
    SettingsLabelKeepAwake,
    SettingsLabelMute,
    SettingsLabelRepair,
    /** M-model: the model page's own rows, so a sentence reaches the same choices the page shows. */
    SettingsLabelModelMain,
    SettingsLabelModelVision,
    SettingsLabelModelFallback1,
    SettingsLabelModelFallback2,
    SettingsLabelModelAutoRefresh,
    /** The two vision choices that are not a model name. */
    SettingsModelVisionOff,
    SettingsModelVisionMain,

    /** The words a second-batch value is shown with. */
    SettingsValueOn,
    SettingsValueOff,
    SettingsAsrAuto,
    SettingsAsrOffline,
    SettingsAsrCloud,
    SettingsApprovalEvery,
    SettingsApprovalHandsOff,
    SettingsRunAuto,
    SettingsRunVirtual,
    SettingsRunForeground,
    SettingsRepairAskFirst,
    SettingsRepairAllowed,

    // M04b: the receipts whose wording carries an impact or a destination, not just a value.
    /** "Audio is sent to the voice provider for cloud recognition." — cloud ASR turns the network on. */
    SettingsAsrCloudLine,
    /** "Switched to %1$s. You can preview it now." — a voice change, with the name. */
    SettingsTtsVoiceLine,
    /** "The next task will run on the virtual display." */
    SettingsRunModeVirtualLine,
    /** "Okay — the screen will stay on while a task runs." */
    SettingsKeepAwakeOn,
    /** "I'll try to mute the target app during background tasks." */
    SettingsMuteOn,
    /** "I'll ask you before repairing the connection." */
    SettingsRepairAskFirstLine,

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

    // ---- M02: what the task card says while the run is waiting --------------------------------------------
    //
    // One key per WaitReason, so neither language can be missing a line and no card shows a log word. The app
    // placeholder is %1$s for the four reasons that name the owner's app; the rest say what the run itself is
    // doing. See RunProgress.WaitReason.textKey for the mapping.
    WaitWirelessDebuggingOff,
    WaitNoWindow,
    WaitElementsMissing,
    WaitScreenshotUnavailable,
    WaitProtectedWindow,
    WaitModelSlow,
    WaitConfirmDraft,
    WaitUnlock,
    WaitNoEffect,
    WaitResultUnknown,
    WaitMainDisplayFallback,
    WaitVisionUnavailable,

    /**
     * F8-FILE: the question before a file is written.
     *
     * `%1$s` the path, `%2$s` the mode (create/replace/append), `%3$s` the beginning of the text, `%4$s` the
     * [FileWriteMore] line — or empty when the preview is the whole file. Strings rather than numbers in every slot
     * because a card is copy: the count is already formatted by the time it arrives.
     */
    FileWriteAsk,

    /** "… (%1$s more characters)" — the tail of [FileWriteAsk]'s preview, or absent when there is no more. */
    FileWriteMore,

    /** The three things a write can be, as the card's verb: create / replace / append. */
    FileWriteCreate,
    FileWriteReplace,
    FileWriteAppend,
}

/**
 * The resource name a [TextKey] is stored under: `agent_` plus the key in snake case.
 *
 * One rule, in one place, because two tests depend on it: the copy gate that checks every key has both languages,
 * and `MuteTextsTest`, which checks the outcomes that need a sentence against the very same files. A key without a
 * translation must be named the same way by both.
 */
internal fun TextKey.resourceName(): String =
    "agent_" + name.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
