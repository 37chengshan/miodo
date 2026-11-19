package dev.pocketagent.engine

/**
 * Which display our own UI belongs on.
 *
 * VD-MC-WIRE-FIX2: after `am start --display N` the virtual display can become where new activities land by
 * default. An approval card or the chat opening there covers the very window the loop is reading; the engine then
 * sees our own window instead of the target, refuses to treat it as the target — correctly — and reports
 * `NO_VIEW`. The task looks unobservable and the real cause is one of our windows in the way.
 *
 * The rule is one sentence and belongs in the pure module so it can be asserted without a device: our UI opens on
 * the owner's display, always. A task's target is the only thing that goes to a lease's display, and it goes
 * through the lease's shell, never through an activity start.
 */
object OwnUiDisplay {

    /** The display the owner is looking at. Named as a constant so no call site passes its own. */
    const val OWNER = 0

    /** The display a start must be pinned to. There is no other answer, which is the point. */
    fun forOwnUi(): Int = OWNER

    /**
     * Whether a start of [componentPackage] by an app whose package is [ownPackage] is our own UI.
     *
     * Note this is *not* the test for "may this be launched on a lease": the bundled inbox is our package and is
     * a legitimate task target. This predicate only keeps non-target UI off a lease.
     */
    fun isOwnUi(componentPackage: String?, ownPackage: String): Boolean =
        componentPackage != null && componentPackage == ownPackage
}
