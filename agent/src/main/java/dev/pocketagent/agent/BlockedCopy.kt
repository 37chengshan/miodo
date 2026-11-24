package dev.pocketagent.agent

/**
 * TOOLS-1124 c10, requirement 4: a `Blocked` wait always names what stopped it.
 *
 * The bug this closes is narrow and was measured: on 5560 the Settings home page was up with 58 readable elements,
 * the model replied once, and four seconds later the task card said "this step needs you" with five buttons and **no
 * detail at all**. `WaitingForOwner.kindFor` produces [WaitingForOwner.Kind.Blocked] exactly when neither a
 * `HumanReason` nor a question is present, and `detail` was built from those same two things — so `Blocked` *was*
 * "no explanation", by construction, for every gate reason outside the four human kinds
 * (`foreground_mismatch`, `target_unobservable`, `effect_unobservable`, `display_binding_changed`, …).
 *
 * The rule name is not a sentence and is never shown: this maps the gate's wire name onto copy that says what class
 * of stop it is. A rule nobody has classified yet still gets [TextKey.OwnerBlockedOther] rather than nothing, because
 * "something needs you, and here is the class" is always better than a card a person cannot act on.
 */
object BlockedCopy {

    /**
     * The sentence for a gate reason.
     *
     * [reason] is the engine's own wire name (`foreground_mismatch`, `target_unobservable`, `needs_owner`, …), never
     * text from the screen or from the owner.
     */
    fun key(reason: String?): TextKey = when (reason?.trim()?.lowercase()) {
        // Something other than the app we were acting in came to the front: the screen moved somewhere we may not go.
        "foreground_mismatch" -> TextKey.OwnerBlockedForeground
        // The element the step named is no longer on the screen — an occlusion, a list that re-laid itself out, a
        // window that was replaced between the read and the commit.
        "target_unobservable", "target_missing", "node_missing", "bounds_unavailable",
        "effect_unobservable", "occluded", "off_screen", "point_offscreen",
        -> TextKey.OwnerBlockedUnobservable
        // The screen moved between the read and the action: a stale plan, a rebuilt backend, a display binding that
        // no longer matches the lease.
        "stale_epoch", "display_binding_changed", "approval_snapshot_stamp_mismatch",
        "effect_digest_mismatch", "target_identity_changed", "became_sensitive_at_commit",
        // The observation the step was planned against is no longer the one the phone hands out: a re-read landed in
        // between, the epoch moved, or the display was rebuilt. All of them mean "the screen moved under me".
        "observation_wrong_display", "observation_wrong_task", "observation_wrong_epoch",
        "observation_incarnation_changed", "observation_stale_generation", "observation_stale",
        "observation_from_future", "observation_not_wholly_on_display", "observation_own_ui",
        -> TextKey.OwnerBlockedChanged
        else -> TextKey.OwnerBlockedOther
    }
}
