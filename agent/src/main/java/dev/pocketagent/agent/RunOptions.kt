package dev.pocketagent.agent

/** The task override takes precedence for this run without changing the stored preference. */
data class RunOptions(val modeOverride: RunMode? = null) {
    fun resolveMode(preference: RunMode): RunMode = modeOverride ?: preference
}

internal enum class VirtualFailure {
    ConfirmedSafeToLeave,
    Uncertain,
}

internal enum class VirtualFailureDecision {
    NotifyThenStartForeground,
    HandOff,
    Reconcile,
}

/** Foreground runs start on the existing main-screen path and never enter VD fallback. */
internal fun RunMode.afterVirtualFailure(failure: VirtualFailure): VirtualFailureDecision = when {
    failure == VirtualFailure.Uncertain -> VirtualFailureDecision.Reconcile
    this == RunMode.Auto -> VirtualFailureDecision.NotifyThenStartForeground
    else -> VirtualFailureDecision.HandOff
}

/**
 * What Auto does when it has no hidden screen, and it is about to open the app on the owner's own display.
 *
 * The rule the design states is "tell them before switching screens", and the shipped code
 * said the line asynchronously and launched the target immediately after, so on the reported run neither the
 * sentence nor any card ever appeared and Settings was pulled over the chat (AUTO-STALL). Worse, the launch
 * happened whether or not the owner was in our app: something started in front of a person reading their
 * messages is not "a task running", it is an interruption they did not agree to.
 *
 * Three answers, and each has a different next step:
 */
internal enum class ForegroundFallback {
    /**
     * The owner is in our chat, so opening the target takes them to a screen they can see and come back from.
     * Say one line first, then open: the sentence is in the conversation when the app arrives.
     */
    SayThenOpen,

    /**
     * The owner is elsewhere. Opening the target would put a window in front of whatever they are doing, so
     * the run asks first — the approval-style card, which already has "go ahead / skip / cancel" — and only
     * acts on a yes.
     */
    AskFirst,

    /**
     * A task in Foreground mode was asked for explicitly, so the owner already chose the visible screen; it
     * proceeds without a sentence. (Auto reaches this only when it *is* in the foreground path, i.e. it was
     * told so by [openTargetDirectly].)
     */
    JustOpen,
}

/**
 * The single place that decides [ForegroundFallback].
 *
 * Separate from the session so the rule is testable without Android, and single so the two callers (the
 * fallback path and the explicit Foreground mode) cannot answer it differently.
 *
 * @param mode the frozen mode this task runs in
 * @param chatVisible whether our own chat is the thing in front of the owner right now
 */
internal fun fallbackDecision(mode: RunMode, chatVisible: Boolean): ForegroundFallback = when {
    mode == RunMode.Foreground -> ForegroundFallback.JustOpen
    // Auto that kept its hidden screen never reaches this function at all.
    mode == RunMode.Auto && chatVisible -> ForegroundFallback.SayThenOpen
    mode == RunMode.Auto -> ForegroundFallback.AskFirst
    // VirtualOnly cannot be here: TaskDisplay hands the run back instead of offering the owner's screen.
    else -> ForegroundFallback.AskFirst
}
