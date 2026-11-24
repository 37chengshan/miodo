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
    /**
     * The packages this run may never act on (c13c K7).
     *
     * Defaults to the hard-coded set — the AOSP launcher and keyboards, SystemUI, our own app — which is right on the
     * emulator. A session that can ask the platform passes the phone's **actual** HOME handlers and enabled IMEs
     * through [neverAdopted]; vivo's launcher is not `com.android.launcher3`, and a hard-coded list would let the
     * agent adopt the owner's home screen on the one phone this is built for.
     */
    never: Set<String>? = null,
) {
    /** The one rule every adoption path consults: never this, never a blocked app. */
    private val neverAdopted: Set<String> = never ?: hardRefused(ownPackage)

    private val allowed = linkedSetOf<String>().also { if (target.isNotBlank()) it += target }

    /** The action evidence one switch may use: when our last physical action was dispatched, and on which display. */
    private data class Evidence(val atMs: Long, val displayId: Int, val looked: Boolean = false)

    private var evidence: Evidence? = null

    /** Whether [pkg] may never be a task's app, whatever the evidence (c13c K1: banks included, by one rule). */
    fun refuses(pkg: String): Boolean = pkg in neverAdopted || dev.pocketagent.engine.AppBlocklist.blocked(pkg)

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
     * A package `open_app` has just opened, waiting for the next read to confirm it is in front (c13c K2).
     *
     * Why this exists: `adoptable` asks for evidence that one of *our physical actions* caused a switch, and the
     * evidence window is two seconds. `open_app` is not a physical action — it is a tool call the planner makes inside
     * a model turn, which takes six to eight seconds — so on the owner's screen the evidence had always expired, and
     * a first-turn `open_app` had none at all. The package therefore never got adopted and every cross-app task died
     * at the view. The loop is told the package directly instead; the next read still has to confirm it.
     *
     * One-shot, with a deadline: a launch that never came to the front must not leave the run authorised to follow
     * that package hours later.
     */
    private data class Pending(val pkg: String, val displayId: Int, val atMs: Long)
    private var pending: Pending? = null

    /** Record that the run asked for [pkg] and it is expected on [displayId]. */
    fun expect(pkg: String, displayId: Int) {
        if (pkg.isBlank()) return
        pending = Pending(pkg, displayId, clock())
    }

    /**
     * The adoption decision for this read, given [activePkg] — the package the current engine is bound to (c13c K3).
     *
     * Three rules, in this order:
     *  1. **A pending `open_app`**: adopt only that package, only on that display, only while it is fresh, and only
     *     once it is really in front with content.
     *  2. **The front is not the engine's package**: an app the run already knows (A → B → A) needs the engine moved
     *     back, so "already allowed" must not mean "no swap needed". The allowed set says what may be acted on; the
     *     engine says what it is currently bound to, and those are different questions.
     *  3. **Anything else**: the old evidence rule.
     */
    fun needsSwitchTo(observation: Observation, displayId: Int, activePkg: String?): String? {
        pending?.let { p ->
            if (clock() - p.atMs > PENDING_WINDOW_MS) {
                pending = null
                return null
            }
            if (p.displayId != displayId) return null
            val seen = attainable(observation, displayId, p.pkg) ?: return null
            // Already bound to it: the launch confirmed where the engine already is. A rebuild would build the same
            // engine again — and, worse, discard the pending approval and the recipient ref for no reason.
            if (seen == activePkg) {
                pending = null
                return null
            }
            return seen
        }
        val front = readableForeground(observation, displayId) ?: return null
        if (front == activePkg) {
            // Still the app we acted in: that was the first look, and a later switch has only the window.
            evidence = evidence?.copy(looked = true)
            return null
        }
        // Rule 2: it is in front and it is not what the engine is bound to. If it is one this run may act on, the
        // engine has to move; if it is new, the evidence rule below decides whether it may join.
        if (front in allowed) return front
        return adoptable(observation, displayId)
    }

    /**
     * Whether [observation] shows [pkg] in front, readable, on [displayId] — the launch's own proof (c13c K2).
     */
    fun attainable(observation: Observation, displayId: Int, pkg: String): String? {
        val front = readableForeground(observation, displayId) ?: return null
        if (front != pkg) return null
        if (refuses(pkg)) return null
        return pkg
    }

    /** The foreground application package when it is readable on [displayId], else null. */
    private fun readableForeground(observation: Observation, displayId: Int): String? {
        if (observation.displayId != displayId) return null
        val safe = observation.withoutBlockedApp()
        val window = ObservationFacts.foregroundWindow(safe) ?: return null
        if (window.type != WindowType.APPLICATION) return null
        val pkg = window.pkg
        if (pkg.isBlank()) return null
        val inWindow = safe.elements.count { it.pkg == pkg && it.windowId == window.windowId && it.visible }
        return pkg.takeIf { inWindow > 0 }
    }

    /** Clears the pending launch once it has been acted on (or given up on). */
    fun clearExpected() {
        pending = null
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
        if (refuses(pkg)) return null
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
        evidence = cause.copy(looked = true)
        val elapsed = clock() - cause.atMs
        // The first look after our own action is about that action however long the phone took to settle: measured on
        // 5560, the tap that opened Settings' search was read back 2.1 s later, the window had closed 0.1 s before, and
        // the run stared at a readable page until it gave up. Only that one look, and not without a limit.
        return pkg.takeIf { elapsed <= ADOPT_WINDOW_MS || (!cause.looked && elapsed <= FIRST_LOOK_MS) }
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
        if (id.isEmpty() || refuses(id)) return false
        return allowed.add(id)
    }

    companion object {
        /**
         * The packages a task may **never** act on, whatever is in front (c13c K1/K7).
         *
         * [own] is this app's own package. The rest is: the phone rather than an app (the launcher, SystemUI), an IME
         * drawn over the task, and — in the default set below — the AOSP launcher and keyboard ids, which a OEM
         * build may not use. A session that knows the real HOME handler and the enabled IMEs passes them through
         * [neverAdopted]; this function is the fallback for a host that has no package manager.
         */
        fun hardRefused(own: String?, extra: Set<String> = emptySet()): Set<String> =
            NEVER_ADOPTED + extra + listOfNotNull(own?.takeIf { it.isNotBlank() })

        /**
         * Whether [pkg] may never be a task's app, from any caller (c13c K1).
         *
         * The blocklist belongs here beside the launcher/IME/own rules: the session's swap check and the loop's
         * adoption rule have to reach the same verdict, and two copies of "is this refusable" is how a bank got
         * adopted once already.
         */
        fun refuses(pkg: String, own: String?, never: Set<String>? = null): Boolean =
            pkg in (never ?: hardRefused(own)) || dev.pocketagent.engine.AppBlocklist.blocked(pkg)

        /**
         * The set for a device: the defaults, plus the phone's actual launcher and IMEs (c13c K7).
         *
         * The AOSP ids are not the vivo ones, and a hard-coded list of "desktop and keyboard packages" is the kind of
         * thing that is right on the emulator and wrong on the phone. The session answers these two questions from
         * the platform and passes the answer here.
         */
        fun neverAdopted(own: String?, homeHandlers: Collection<String>, imePackages: Collection<String>): Set<String> =
            hardRefused(own, (homeHandlers + imePackages).filter { it.isNotBlank() }.toSet())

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

        /** How late the first look after an action may still be: a gesture, the page settling and one read. */
        internal const val FIRST_LOOK_MS = 8_000L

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
        /** How long an `open_app`'s confirmation may take. A cold start plus a first frame is seconds, not minutes. */
        internal const val PENDING_WINDOW_MS = 20_000L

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
