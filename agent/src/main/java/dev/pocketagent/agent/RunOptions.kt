package dev.pocketagent.agent

/** The task override takes precedence for this run without changing the stored preference. */
data class RunOptions(
    val modeOverride: RunMode? = null,
    val attachments: List<OutgoingAttachment> = emptyList(),
) {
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
 * What Auto does when it has no hidden screen (ENGINE-1124 §1).
 *
 * Two answers, not three. The shipped code had `SayThenOpen`: when the chat was in front it wrote a sentence and
 * opened the target immediately — the sentence came from another coroutine, so on the reported run it never
 * appeared and Settings landed on top of the conversation (AUTO-STALL). "Would you move to your own screen" is a
 * decision the owner makes, and a decision that changes what they are looking at is a question, never a notice.
 */
internal enum class ForegroundFallback {
    /**
     * The mode already chose the owner's screen: a Foreground task was asked for explicitly, so it proceeds
     * without a question. (Auto reaches this only when it was told so by [openTargetDirectly].)
     */
    JustOpen,

    /**
     * Ask first, with a [dev.pocketagent.agent.DegradeNotice] (`asksMain = true`). It goes through the same
     * owner-wait the approval card uses, so the card and the notification are already the UI; nothing is opened
     * until the answer is yes, and a no ends the task with the reason.
     */
    AskFirst,
}

/**
 * The single place that decides [ForegroundFallback].
 *
 * Separate from the session so the rule is testable without Android, and single so its two callers cannot answer
 * it differently. There is no `chatVisible` parameter any more: whether the owner happens to be looking at the chat
 * does not make opening another app on their screen their idea.
 *
 * @param mode the frozen mode this task runs in
 */
internal fun fallbackDecision(mode: RunMode): ForegroundFallback = when (mode) {
    RunMode.Foreground -> ForegroundFallback.JustOpen
    // Auto and anything else that reached here needs the owner's yes.
    else -> ForegroundFallback.AskFirst
}
