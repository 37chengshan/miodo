/*
 * Ported from PhoneGo — https://github.com/HKUDS/PhoneGo, commit fd08dc8
 *   Original: phoneagent/devices/virtual.py:572-746 (Device.launch) and apps.py
 *   MIT, Copyright (c) PhoneGo authors. See NOTICE at the repository root.
 *
 * Changes from upstream: rewritten in Kotlin as a pure decision over "what is in front" reads, instead of a
 * blocking retry loop inside a Python method. The rules (verify the target really reached the front, treat a
 * dialog host as "not launched", unwind what holds the task, retry once after a hard stop) are upstream's; the
 * loop and the sleeps are the caller's.
 */
package dev.pocketagent.m0c.display

/**
 * Whether the app a task launched really came up, decided from what is in front.
 *
 * The failure this exists for is quiet: `am start --display N` returns success, the app's task already existed
 * somewhere else, and the front window is still whatever was there before — or, worse, a system dialog about the
 * launch. Without a check the loop then observes a screen belonging to a different app and every later step fails
 * for the wrong reason.
 *
 * Pure on purpose. The reads come from a shell, and a shell is not available in a test; the *decision* is what
 * has the rules in it, so the decision is what this file contains.
 */
object LaunchVerify {

    /**
     * Packages that show a launch-time prompt on top of the display.
     *
     * From upstream, with the two that matter on Chinese ROMs added: a clone/work-profile chooser and a vendor
     * "associated launch" box both take the front and are not the app. This list is intentionally short and
     * explicit — a guessed host package would silently turn "the app did not open" into "we dismissed something
     * and now it is fine".
     */
    val DIALOG_HOSTS: Set<String> = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.miui.securitycenter",
        // 「选择要使用的应用」/ clone picker.
        "com.android.intentresolver",
        // vivo 关联启动 confirmation.
        "com.vivo.permissionmanager",
    )

    /** What the front of the display is right now. */
    sealed interface Front {
        /** Nothing could be read: the tree was unavailable, or the shell dropped the dump. */
        data object Unknown : Front

        /** A package is in front. */
        data class On(val pkg: String) : Front
    }

    /** The verdict for one read. */
    sealed interface Verdict {
        /** The app is in front — the launch worked. */
        data object Visible : Verdict

        /**
         * Something else is in front and it is a launch-time prompt.
         *
         * Dismissing it and reading again is the next step; the launch has neither succeeded nor failed yet.
         */
        data class Dismiss(val host: String) : Verdict

        /**
         * Another app is holding the task.
         *
         * Upstream unwinds this by pressing back (a page that handed the screen over keeps holding it, and the
         * launcher activity being singleTask means a relaunch is delivered to that same task and nothing moves).
         */
        data class Unwind(val pkg: String) : Verdict

        /** The read failed. Not a launch failure: a shell that dropped one dump is not evidence about the app. */
        data object Unreadable : Verdict
    }

    /**
     * One read, judged.
     *
     * The retry count is the caller's business: every verdict except [Verdict.Visible] means "look again", and
     * deciding when to stop looking belongs to whoever is paying for the reads. An earlier version took a
     * `readFailures` count and returned the same value on both sides of the test — a parameter that could never
     * change the answer, which is a guard nobody can prove.
     */
    fun judge(targetPkg: String, front: Front): Verdict = when (front) {
        is Front.On -> when {
            front.pkg == targetPkg -> Verdict.Visible
            front.pkg in DIALOG_HOSTS -> Verdict.Dismiss(front.pkg)
            // A package id with no dot cannot be an app; upstream treats it as "not a package at all" and stops
            // unwinding, because pressing back against a parse artefact is pressing back blind.
            front.pkg.contains('.') -> Verdict.Unwind(front.pkg)
            else -> Verdict.Unreadable
        }
        Front.Unknown -> Verdict.Unreadable
    }

    /**
     * The package in front **on one display**, or null when that display's section says nothing usable.
     *
     * The display scoping is the whole point, and getting it wrong is dangerous rather than merely wrong: a
     * `grep -m1 mCurrentFocus` over the whole dump returns the *first* display, which is the owner's own screen.
     * On a real phone that screen usually shows this app itself, so the read says "another package is in front"
     * — and the caller's next step is to press Back, on the owner's screen, for every launch.
     *
     * So: find the section that describes [displayId], read only that section, and return null when no such
     * section is present. **Never** fall back to another display: a missing section is "I could not read this
     * display", which the caller reports as uncertain, while a fallback would silently answer about the wrong
     * screen.
     *
     * Both dumps are accepted because both are what a device actually prints for one display:
     * `Display #33` sections in `dumpsys activity activities`, and `Display: mDisplayId=33` sections in
     * `dumpsys window displays`.
     */
    fun frontOnDisplay(dump: String, displayId: Int): String? {
        val section = sectionFor(dump, displayId) ?: return null
        return section.lineSequence()
            .firstNotNullOfOrNull { line ->
                if (line.contains("mCurrentFocus") || line.contains("mFocusedApp") ||
                    line.contains("topResumedActivity") || line.contains("ResumedActivity")
                ) {
                    pkgFromFocusLine(line)
                } else {
                    null
                }
            }
    }

    /**
     * The slice of a dump that describes [displayId], or null.
     *
     * A section starts at its header and runs to the next display header or the end. A dump with no display
     * headers at all is a dump that cannot answer the question — not a dump about display 0 — because deciding
     * that would be the fallback this whole function exists to avoid.
     */
    private fun sectionFor(dump: String, displayId: Int): String? {
        val header = DISPLAY_HEADERS
        val lines = dump.lines()
        // containsMatchIn, not matches: the header line continues after the id
        // ("Display #33 (activities from top to bottom):"), and requiring the whole line to match made every
        // section invisible.
        val start = lines.indexOfFirst { header.containsMatchIn(it) && headerDisplayId(it) == displayId }
        if (start < 0) return null
        val end = ((start + 1 until lines.size).firstOrNull { header.containsMatchIn(lines[it]) }) ?: lines.size
        return lines.subList(start + 1, end).joinToString("\n")
    }

    /** `Display #33` or `Display: mDisplayId=33`. */
    private val DISPLAY_HEADERS = Regex(
        "^(\\s*)Display\\s+#(\\d+)|^(\\s*)Display:\\s+mDisplayId=(\\d+)",
    )

    private fun headerDisplayId(line: String): Int? {
        val m = DISPLAY_HEADERS.find(line) ?: return null
        return (m.groupValues[2].takeIf { it.isNotEmpty() } ?: m.groupValues[4]).toIntOrNull()
    }

    /**
     * Whether a Back press is safe on what the caller read.
     *
     * Unwinding is only allowed when the blocking package is on **this** display and is an ordinary app: an
     * own-UI window (our own sheets) and a system authentication page are screens the owner is looking at, and
     * backing out of either is an action on their screen rather than on the task's.
     */
    fun mayUnwind(pkg: String): Boolean {
        if (!pkg.contains('.')) return false
        if (pkg in NEVER_UNWIND) return false
        return OWN_UI.none { pkg.startsWith(it) }
    }

    /** Our own package prefixes, and the system surfaces a task must never back out of. */
    private val OWN_UI = listOf("dev.pocketagent.")
    private val NEVER_UNWIND = setOf(
        "com.android.systemui",
        "com.android.settings.biometrics",
        "com.android.settings.Biometric",
        "com.google.android.settings.biometrics",
        "com.android.keyguard",
    )

    /**
     * The package named on a `mCurrentFocus`/`mFocusedApp` line, or null when the line has none.
     *
     * Two shapes are in the wild: `Window{abc u0 com.x/com.x.Main}` and `ActivityRecord{abc u0 com.x/.Main t12}`.
     * Both put the component in the same place — the first token after the user id — so one rule reads both. A
     * line like `mCurrentFocus=null` yields null, which the caller treats as "could not read", not "no app".
     */
    fun pkgFromFocusLine(line: String): String? =
        Regex("""\bu\d+\s+([A-Za-z0-9_.]+)/""").find(line)?.groupValues?.get(1)?.takeIf { it.contains('.') }

    /**
     * The whole plan for one launch, as a list of steps to run in order.
     *
     * A pure plan rather than a loop: the caller executes it against a real shell, and a test reads it. Upstream's
     * sequence is preserved exactly — look, dismiss a dialog and look again, then (once) hard-stop and unwind what
     * holds the task, then look again.
     */
    fun plan(targetPkg: String, resolveActivity: String? = null): List<Step> = listOf(
        // Attempt 1: start, then look until something is decided.
        Step.Start(resolveActivity),
        Step.Look,
        Step.Look,
        // Attempt 2: clear what is holding the task, then start again.
        Step.HardStopAndUnwind,
        Step.Start(resolveActivity),
        Step.Look,
        Step.Look,
    )

    /** One thing to do, in order. */
    sealed interface Step {
        /** `am start` the target (with a resolved component when one is known). */
        data class Start(val component: String?) : Step

        /** Read the front once. */
        data object Look : Step

        /** `am force-stop` the target, then press back up to three times while another package holds the front. */
        data object HardStopAndUnwind : Step
    }

    /**
     * How many consecutive unreadable dumps mean "stop trying to tell" rather than "retry".
     *
     * Upstream uses three; the number matters because each failed read costs a shell round trip on a phone that is
     * already busy launching an app.
     */
    const val UNREADABLE_GIVE_UP = 3

    /**
     * How many times the target is launched before the caller stops.
     *
     * Two: the first attempt, and one more after the hard stop and unwind. A third is a loop that hides the real
     * problem — an app that genuinely cannot come up here.
     */
    const val MAX_ATTEMPTS = 2

    /** Up to three back presses, per upstream: measured on a page that handed the screen over twice. */
    const val MAX_UNWIND_PRESSES = 3

    /**
     * How many times the front is read before the caller gives up.
     *
     * A cold start draws its first window after a measurable delay (Settings measured at 2.7 s on the device),
     * so the reads have to span seconds rather than milliseconds. 2.5 s (upstream's order) is shorter than that
     * measured start, and slow apps on a real phone take 5–8 s: the window is 48 looks 250 ms apart = 12 s, the
     * same allowance as the loop's own cold-start budget (BLIND_BEFORE_FIRST_VIEW_MS). A visible target still
     * returns on the first look that sees it, so a fast launch pays nothing for the longer ceiling.
     */
    const val MAX_LOOKS = 48
    const val LOOK_INTERVAL_MILLIS = 250L
}
