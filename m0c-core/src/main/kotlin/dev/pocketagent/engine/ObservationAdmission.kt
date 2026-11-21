package dev.pocketagent.engine

/**
 * Whether a captured screen may be handed to the loop, and what to say about it.
 *
 * Written because the backend used to admit a screen only when its package was the *target* package — and "the
 * target" is the bundled inbox, a concept from when this app could drive exactly one app. The loop drives any
 * installed app now, so on the owner's own screen the rule rejected every screen that was not the inbox: the
 * capture was right (`windows=com.android.settings/71:58*`), the chosen window was right, and the observation
 * came out `elements=0`, which the planning layer turned into "I cannot read the screen".
 *
 * The rule is one sentence: **content decides**. A package name may only ever rank screens, never discard one
 * that has something to read.
 */
object ObservationAdmission {

    enum class Verdict {
        /** The screen has the app the task is driving: the ordinary case. */
        ADMITTED,

        /**
         * The screen is some other app, and it has content.
         *
         * Still admitted: the loop may be walking through a different app (the owner's own screen after a virtual
         * display fell back, a system dialog, the app the plan named rather than the inbox). A loop that refuses
         * to look at what is actually in front cannot report what went wrong, and cannot act either.
         */
        ADMITTED_OTHER_APP,

        /** A window is there but has drawn no nodes yet: a loading page. Ask again rather than refusing. */
        WAIT,

        /** Nothing was captured at all: there is no screen to read. */
        NONE,
    }

    fun judge(
        windowPkg: String?,
        targetPkg: String,
        hasElements: Boolean,
        waitForTarget: Boolean,
    ): Verdict {
        if (windowPkg == null) return Verdict.NONE
        if (!hasElements) return if (waitForTarget) Verdict.WAIT else Verdict.NONE
        return if (windowPkg == targetPkg) Verdict.ADMITTED else Verdict.ADMITTED_OTHER_APP
    }
}
