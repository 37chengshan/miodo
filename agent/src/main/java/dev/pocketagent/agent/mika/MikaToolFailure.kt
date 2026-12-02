package dev.pocketagent.agent.mika

import dev.pocketagent.agent.runui.ToolOutcome

/** Maps host and tool errors without copying any model, screen or provider text into logcat. */
internal object MikaToolFailure {
    private val screenChanged = setOf(
        "vd_frame_stale", "located_stale", "snapshot_stale", "snapshot_unknown", "screenshot_id",
        "element_moved", "target_identity_changed", "stale_epoch", "foreground_mismatch",
        "foreground_changed_at_commit", "display_binding_changed", "observation_stale_generation",
        "approval_snapshot_stamp_mismatch", "effect_digest_mismatch", "effect_changed_at_commit", "display_not_bound",
    )
    private val targetMissing = setOf(
        "target_not_found", "target_unobservable", "target_unobservable_at_commit", "element_lost",
        "ref_not_in_snapshot", "ref_not_in_observation", "ref_retired", "point_not_addressable",
        "node_missing", "element_not_actionable", "bounds_unavailable", "no_target_ref",
    )
    private val protectedAction = setOf(
        "sensitive_field", "blocked_app", "own_ui", "screenshot_secure", "key_not_allowed",
        "key_submit_needs_field", "not_approved", "auth_cancel", "app_access_blocked", "app_access_protected",
    )
    private val uncertain = setOf("unknown_outcome", "uncertain", "effect_unverified", "gesture_ack_missing")
    private val otherStaticCodes = setOf(
        "ref_expired", "invalid_arguments", "unknown_tool", "app_not_allowed", "permission_denied",
        "tool_error", "execution_failed", "stopped", "ocr_empty", "not_found", "deadline_exceeded",
        "app_access_unavailable", "app_access_unknown", "vision_timeout",
    )

    fun outcome(code: String, cause: String = ""): ToolOutcome = when {
        code in uncertain -> ToolOutcome.Uncertain
        code in protectedAction -> ToolOutcome.Refused
        code in screenChanged || (code == "ref_expired" && cause in screenChanged) -> ToolOutcome.RefreshScreen
        code in targetMissing || (code == "ref_expired" && cause in targetMissing) -> ToolOutcome.TargetMissing
        code == "ref_expired" -> ToolOutcome.RefreshScreen
        else -> ToolOutcome.Failed
    }

    fun logCode(code: String): String = when {
        code.isEmpty() -> "none"
        code in screenChanged || code in targetMissing || code in protectedAction || code in uncertain ||
            code in otherStaticCodes || code in GateFailureMessages.allStaticHints() -> code
        else -> "other"
    }
}
