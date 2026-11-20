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
}
