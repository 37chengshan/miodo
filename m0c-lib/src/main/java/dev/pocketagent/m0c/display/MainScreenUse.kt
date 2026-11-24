package dev.pocketagent.m0c.display

/**
 * Whether the owner is already using the app a task is about to launch.
 *
 * Ported from Mika, `app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt:667-672` and
 * `:667` (`inUseOnMainScreen`), Apache-2.0, Copyright Mika authors — see third_party/mika/LICENSE and NOTICE.
 *
 * Their rule, and the reason it exists: launching an app that is *in front of the owner right now* moves or
 * interrupts the screen they are looking at. A background task of the same app is fine — it is pulled onto the agent's
 * display and continues from where it was. Mika's task list is `IActivityTaskManager.getTasks` with a visibility
 * flag; our shell gives us `cmd activity stack list`, whose `RootTask` rows carry the display and the package
 * (`TaskMove.rootTasks`), so the same question is answered from the same kind of evidence: a root task of that
 * package on display 0 that is visible.
 *
 * What is *not* copied: Mika also compares the task's user id (multi-user phones). This app never starts into
 * another user, so the package is the whole identity here; the check is deliberately narrower rather than
 * pretending to a rule it cannot evaluate.
 */
object MainScreenUse {

    /** What the caller should do about a launch. */
    enum class Verdict {
        /** Nothing of this package is in front on the owner's screen: launch. */
        FREE,

        /** A task of this package is on the owner's screen and in front: do not launch. */
        IN_USE,
    }

    /**
     * Judges a task listing.
     *
     * [mainDisplayId] is passed in rather than assumed so a phone whose display 0 differs (a car head unit, a
     * folded screen) still answers correctly, and so a test can state its world.
     *
     * "In front" is the ordering contract of `cmd activity stack list`: rows come bottom to top, so the last root
     * task on a display is the one on top. That is the same contract `TaskMove.taskFor` already relies on; using it
     * here keeps one reading of the listing rather than two.
     */
    fun judge(roots: List<TaskMove.RootTask>, pkg: String, mainDisplayId: Int): Verdict {
        if (pkg.isBlank()) return Verdict.FREE
        val onMain = roots.filter { it.displayId == mainDisplayId && it.pkg == pkg }
        if (onMain.isEmpty()) return Verdict.FREE
        val topOnMain = roots.filter { it.displayId == mainDisplayId }.lastOrNull() ?: return Verdict.FREE
        return if (topOnMain.pkg == pkg) Verdict.IN_USE else Verdict.FREE
    }

    /**
     * Whether a launch may proceed, given the listing and whether the app is on the agent's own display.
     *
     * Already on the agent's display is the case the reuse work is for: the task is theirs to drive, whatever the
     * owner is looking at.
     */
    fun judge(roots: List<TaskMove.RootTask>, pkg: String, mainDisplayId: Int, agentDisplayId: Int): Verdict {
        if (agentDisplayId != mainDisplayId && roots.any { it.displayId == agentDisplayId && it.pkg == pkg }) {
            return Verdict.FREE
        }
        return judge(roots, pkg, mainDisplayId)
    }
}
