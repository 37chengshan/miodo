/*
 * W4b: resolving a recorded target against a live screen — the check that makes a replay safe.
 *
 * Poki's rule (`Routines.swift`, `SkillTarget.matches` 55–80): an element is the recorded one when its identifier
 * matches, else when its type and label both do; containers never match, and an element read from a picture never
 * matches. Its replay resolves the target, requires a *unique* match, and stops when the screen is not the recorded
 * one (`replay`, 1121–1400).
 *
 * This file keeps those rules and adds the one this app needs: **the place is a tie-breaker, not a destination**.
 * Two "发送" on one screen are told apart by which is nearer where the recorded one was, and the tap then goes to the
 * element that won — never to the coordinate. That is the difference between a route and a macro, and it is the reason
 * a route does not have to be re-recorded when a banner appears at the top of the screen.
 */
package dev.pocketagent.routines

/** An element as a replay sees it: enough to match on, plus where it is, so a tap can still be dispatched to it. */
data class ReplayNode(
    /** The platform's resource id, when the app publishes one. */
    val identifier: String?,
    val role: String,
    val label: String?,
    /** The element's handle in the live observation; how the caller dispatches the action. */
    val ref: String,
    val xFraction: Double,
    val yFraction: Double,
    /** True for a node that came from OCR of a screenshot: never a tap target for a replay. */
    val fromPicture: Boolean = false,
)

/** What resolving one step's target found. */
sealed interface TargetResolution {
    data class Found(val node: ReplayNode) : TargetResolution

    /** Nothing on the screen is the recorded element. */
    data object Missing : TargetResolution

    /** Several candidates and no way to choose honestly; the two distances are equally good, or there is no place. */
    data class Ambiguous(val candidates: List<ReplayNode>) : TargetResolution
}

object RoutineResolver {

    /**
     * Roles that are surfaces, not targets: a scroll container or a list can carry a label without being the thing the
     * owner meant. Poki excludes its container types for the same reason. A replay never taps one.
     */
    val CONTAINER_ROLES = setOf("scrollview", "list", "recyclerview", "grid", "container", "root", "window")

    /**
     * The element [target] names on [nodes], or why it cannot be named.
     *
     * Order of evidence, strongest first:
     *  1. a node whose **identifier** equals the recorded one — at that point the label does not have to agree, because
     *     the app itself said which element it is and apps rename their own labels;
     *  2. a node whose **label** matches and whose role matches (a blank recorded role matches any role).
     *
     * Label matching is case-insensitive and treats the recorded label as a **prefix**: the loop truncates long labels
     * to 22 characters plus `…`, so a recorded label is often the beginning of the live one and an exact comparison
     * would miss the element it was recorded from.
     */
    fun resolve(target: RoutineTarget, nodes: List<ReplayNode>): TargetResolution {
        val candidates = nodes.filter { it.isCandidateFor(target) }
        if (candidates.isEmpty()) return TargetResolution.Missing
        if (candidates.size == 1) return TargetResolution.Found(candidates.single())
        return chooseByPlace(target, candidates)
    }

    /**
     * The one of several matches that sits where the recorded one did.
     *
     * Only a clear winner is a match. Two candidates at the same distance, or a target recorded without a place, is
     * [TargetResolution.Ambiguous] — and the replay stops, because tapping the wrong one of two identical buttons is
     * exactly the accident a route must not cause.
     */
    private fun chooseByPlace(target: RoutineTarget, candidates: List<ReplayNode>): TargetResolution {
        if (!target.hasPlace) return TargetResolution.Ambiguous(candidates)
        val ranked = candidates
            .map { node -> node to squaredDistance(target, node) }
            .sortedBy { it.second }
        val best = ranked[0]
        val runnerUp = ranked[1]
        // A clear winner is one that is much nearer than the next candidate. "Much" is a ratio, and it is the whole
        // rule: two rows of a list are the same distance from nowhere in particular, and picking the marginally nearer
        // one would be a coin toss dressed as evidence.
        return if (best.second < TIE * runnerUp.second) {
            TargetResolution.Found(best.first)
        } else {
            TargetResolution.Ambiguous(candidates)
        }
    }

    private fun squaredDistance(target: RoutineTarget, node: ReplayNode): Double {
        val dx = target.xFraction - node.xFraction
        val dy = target.yFraction - node.yFraction
        return dx * dx + dy * dy
    }

    /** Two matches closer than this ratio of each other are the same place, which is no evidence at all. */
    private const val TIE = 0.5

    /** Distances this small are the same spot on the screen, however near the other candidate is. */
    private const val SAME_PLACE = 0.0004

    private fun ReplayNode.isCandidateFor(target: RoutineTarget): Boolean {
        if (fromPicture) return false
        if (role.lowercase() in CONTAINER_ROLES) return false
        val recordedId = target.identifier
        if (!recordedId.isNullOrBlank() && identifier == recordedId) return true
        val recordedLabel = target.label
        if (recordedLabel.isNullOrBlank()) {
            // A target with neither id nor label names nothing; it only ever matches a role, and only when the role was
            // recorded. This is what a step whose label had been the role fallback produces, and it is not replayable.
            return false
        }
        if (!labelMatches(recordedLabel, label)) return false
        if (target.role.isBlank()) return true
        return role.equals(target.role, ignoreCase = true)
    }

    /**
     * Whether a live label is the recorded one.
     *
     * Case-insensitive, and a recorded label that is a prefix of the live text counts — that is the loop's truncation
     * (`labelize` keeps 22 characters) coming back, not a loosened match. The reverse is not allowed: a live label
     * shorter than the recorded one is a different element (a heading where the button used to be).
     */
    fun labelMatches(recorded: String, live: String?): Boolean {
        if (live.isNullOrBlank()) return false
        return live.equals(recorded, ignoreCase = true) ||
            live.length > recorded.length && live.regionMatches(0, recorded, 0, recorded.length, ignoreCase = true)
    }

    /**
     * Whether the screen carries [texts], all of them (Poki's step `expect`).
     *
     * Read off the labels with no model. A text is present when some node's label *contains* it, because the recorded
     * expectation is a fragment ("Networks") of a row that reads more ("Networks, 3 available").
     */
    fun carries(nodes: List<ReplayNode>, texts: List<String>): Boolean = texts.all { wanted ->
        wanted.isNotBlank() && nodes.any { node ->
            val live = node.label
            !live.isNullOrBlank() && live.contains(wanted, ignoreCase = true)
        }
    }
}
