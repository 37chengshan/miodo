package dev.pocketagent.agent.vision

import dev.pocketagent.contracts.ActionParams

/**
 * M06a: what a located point may become.
 *
 * A vision candidate is a *location*, never a confirmation. It may turn into a coordinate tap on the screen it was
 * found on, and nothing else: a send, a payment, a credential entry or a text submit needs the owner's existing
 * approval path, because "the model saw a button" is not the owner saying yes. This object is the single rule the
 * step uses before it builds an action from a candidate, so the restriction cannot be skipped by a new tool.
 */
object VisionConfirm {

    /** True only for a plain coordinate tap on the located screen. */
    fun mayAuthorise(params: ActionParams): Boolean = params is ActionParams.TapAt

    /** Any other action from a vision-only view must go through the owner's approval, not the candidate. */
    fun needsOwner(params: ActionParams): Boolean = !mayAuthorise(params)

    /**
     * The tap a candidate may produce, or null when the candidate is absent/unconfirmed and the screen may not be
     * acted on. Kept here rather than in the planner so the rule has one home.
     */
    fun tapFor(candidate: VisionFallback.Outcome.Found?, geometry: FrameGeometry? = null): ActionParams.TapAt? {
        val found = candidate ?: return null
        if (!found.confirmed) return null
        // H2: a located point is in the *picture*. With a window screenshot (a dialog) or a scaled provider answer it
        // is not a screen point, and tapping it directly is off by the origin and the scale. A geometry that cannot
        // be mapped means the tap cannot be placed, so it is not made.
        val target = if (geometry == null) {
            // No geometry: only a caller that knows the picture *is* the screen may do this, and there is none left
            // after H2 — kept so an older replay in a test still compiles, with the point as given.
            found.point
        } else {
            val mapped = geometry.toScreen(found.point.x, found.point.y) ?: return null
            VisionFallback.Point(mapped.first, mapped.second)
        }
        return ActionParams.TapAt(target.x, target.y)
    }
}
