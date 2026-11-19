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
