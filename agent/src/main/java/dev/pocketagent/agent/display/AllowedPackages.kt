package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.ObservationFacts

/*
 * TOOLS-1124 A1–A3: which packages this run may read.
 *
 * The measured failure (5560, 11-24): the model tapped "Search settings" in Settings, the phone handed the tap to
 * `com.google.android.settings.intelligence` (its SearchActivity, 18 readable elements), and this loop refused every
 * read with `window.pkg != packageName` — 30 consecutive reads — then told the owner "I could not read the screen of
 * 设置". The screen was readable. Any task that crosses into another package stopped there.
 *
 * Two things were conflated and are now separate:
 *  - **can it be read** — `ObservationAdmission` and `blockedApp` answer that, and nothing here re-decides it;
 *  - **may this run act on it** — that is this set.
 *
 * The set starts as the target package and grows only on evidence:
 *  1. `open_app` succeeded (the loop asked for that app);
 *  2. one of our own physical actions was dispatched and, on the **same display**, a different package came to the
 *     front within a short window. A tap that opens a settings sub-activity in another package is the same gesture
 *     continuing; a tap that happens to precede the owner switching apps is not.
 *
 * On the owner's own screen (display 0) the second rule is deliberately narrower than anywhere else, because that is
 * the only display the owner is also using: a switch with no action of ours before it, or one that arrives after the
 * window closed, is theirs and is never adopted. A virtual display has no owner, so the same-evidence rule is enough
 * there — and no wider.
 *
 * Never adopted, whatever the evidence: launcher, SystemUI, an IME, and this app itself. Adopting our own package
 * would make the agent act on its own UI, which every own-UI refusal in the gate exists to prevent.
 */
class AllowedPackages(
    target: String,
    private val ownPackage: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val allowed = linkedSetOf<String>().also { if (target.isNotBlank()) it += target }

    /** The action evidence one switch may use: when our last physical action was dispatched, and on which display. */
    private data class Evidence(val atMs: Long, val displayId: Int)

    private var evidence: Evidence? = null

    /** Every package this run may currently act on, in adoption order. */
    fun current(): Set<String> = allowed.toSet()

    /** Whether [pkg] is one this run may act on. The target is always one. */
    fun allows(pkg: String?): Boolean = pkg != null && pkg in allowed

    /**
     * One of our actions was dispatched on [displayId] at this moment.
     *
     * [toolName] matters: only an action that *can* hand control to another app counts as the cause of a switch. A
     * `wait` or a `done` changes nothing on screen, and using one as the evidence for the next foreground package
     * would adopt whatever the owner did in between.
     */
    fun noteDispatched(toolName: String, displayId: Int) {
        if (toolName !in HANDOVER_TOOLS) return
        evidence = Evidence(clock(), displayId)
    }

    /**
     * The foreground package [observation] shows, if this run may adopt it now.
     *
     * Null means "not ours to follow": no actionable window, a package that is never adopted, a blocked read, or no
     * evidence that one of our own actions caused it.
     */
    fun adoptable(observation: Observation, displayId: Int): String? {
        // The same admission the rest of the engine uses: content decides whether a screen can be read.
        //
        // `withoutBlockedApp` is the *only* blocklist rule here, on purpose (TOOLS-1124 A1–A3 item 3: do not invent a
        // second one). It drops a blocked package's elements and reports `blockedApp`; the content test below then
        // finds nothing to act on and this returns null. An explicit `blockedApp` check was written first and removed
        // because it could never be the deciding one — a mutation that deleted it changed no behaviour, which is how
        // a redundant guard announces itself.
        val safe = observation.withoutBlockedApp()
        val window = ObservationFacts.foregroundWindow(safe) ?: return null
        if (window.type != WindowType.APPLICATION) return null
        val pkg = window.pkg
        if (pkg.isBlank() || pkg in allowed) return null
        // Readability is the same question the rest of the engine asks (`ObservationAdmission`): a window with no
        // nodes of its own is a page still drawing, and the loop's loading path is what handles it. Adopting here
        // would turn "the new app has not painted yet" into "the run switched to it", which is how a run ends up
        // planning against an empty tree. Content decides; a package name only ranks.
        val inWindow = safe.elements.count { it.pkg == pkg && it.windowId == window.windowId && it.visible }
        if (inWindow == 0) return null
        if (pkg == ownPackage) return null
        if (pkg in NEVER_ADOPTED) return null
        // On a virtual display the owner cannot be tapping, so our own action's display is the whole rule: the same
        // display proves the gesture went there and not to the owner's screen.
        if (displayId != OWNER_DISPLAY) {
            val cause = evidence ?: return null
            return pkg.takeIf { cause.displayId == displayId }
        }
        // On the owner's own screen two people act, so both halves are required: an action of ours on this display,
        // and recently enough that the switch is plausibly its effect.
        val cause = evidence ?: return null
        if (cause.displayId != displayId) return null
        return pkg.takeIf { clock() - cause.atMs <= ADOPT_WINDOW_MS }
    }

    /**
     * Record [pkg] as allowed. Called for `open_app` (the loop asked for exactly this app).
     *
     * The blocklist is checked **here** as well as in [adoptable] (c13 b): `open_app` reaches this directly, having
     * done its own launch checks, and the rule "a bank never becomes part of a run" must not depend on the caller
     * having remembered one of them. `adoptable`'s check alone was a hole a test found — `adopt("com.icbc")` returned
     * true.
     */
    fun adopt(pkg: String): Boolean {
        val id = pkg.trim()
        if (id.isEmpty() || id in NEVER_ADOPTED || id == ownPackage) return false
        if (dev.pocketagent.engine.AppBlocklist.blocked(id)) return false
        return allowed.add(id)
    }

    companion object {
        /** The owner's own screen: the only display where someone else is also acting. */
        const val OWNER_DISPLAY = 0

        /**
         * How long after one of our actions a foreground switch may still be attributed to it, on the owner's screen.
         *
         * Measured against the device trace this came from: the tap was dispatched and the new activity was in front
         * 300–900 ms later (an activity transition, including the app's own splash). Two seconds covers a slow phone
         * and a cold activity start while still being far shorter than a person switching apps for their own reasons;
         * five seconds was the first draft and was rejected because it attributed ordinary owner navigation to us.
         */
        internal const val ADOPT_WINDOW_MS = 2_000L

        /** Tools whose dispatch can hand the front to another app. `wait`/`done`/`ask_user` cannot. */
        internal val HANDOVER_TOOLS = setOf(
            "tap", "tap_text", "long_press", "scroll", "scroll_to", "swipe", "back", "type", "press_key",
            "locate", "need_verification", "open_app",
        )

        /**
         * Packages that are never adopted, whatever the evidence.
         *
         * Not a blocklist of dangerous apps (that is `AppBlocklist`, and it is applied elsewhere): these are the
         * things that are not "an app the task walked into" at all. The launcher and SystemUI are the phone rather
         * than an app; an IME is drawn over the task; and our own package is the one the gate's own-UI rules exist to
         * keep the agent away from.
         */
        internal val NEVER_ADOPTED = setOf(
            "com.android.systemui",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.inputmethod.latin",
            "com.android.inputmethod.latin",
        )
    }
}
