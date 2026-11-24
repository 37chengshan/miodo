package dev.pocketagent.m0c.display

/**
 * Whether the owner is already looking at the app a task is about to launch.
 *
 * Ported from Mika, `app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt:667-672`
 * (`inUseOnMainScreen`), Apache-2.0, Copyright Mika authors — see third_party/mika/LICENSE and NOTICE. Their rule, and
 * the reason: launching an app that is in front of the owner right now moves or interrupts the screen they are
 * reading. A background task of the same app is fine — it is pulled onto the agent's display and continues.
 *
 * **Where this deliberately differs from Mika's shape.** Mika asks `getTasks` for the owner's display and looks for a
 * visible task of that package. The equivalent here would need to know which row of `cmd activity stack list` is on
 * top, and that ordering is *not* a documented contract — AOSP has printed both a "top first" and a "bottom first"
 * list over its life, and a rule that guesses would be exactly backwards on a phone that prints the other order.
 *
 * So the question is asked of the field that says what it means: the **focused window on the owner's display**, which
 * the platform reports per display (`mCurrentFocus`/`mResumedActivity` inside a display's section). That is the same
 * dump `LaunchVerify.frontOnDisplay` already parses for "did my launch reach the front", so there is one reading of
 * the platform here, not two.
 *
 * What is *not* copied: Mika also compares the task's user id (multi-user phones). This app never starts into another
 * user, so the package is the whole identity; the check is narrower rather than pretending to a rule it cannot
 * evaluate.
 */
object MainScreenUse {

    /** What the caller should do about a launch. */
    enum class Verdict {
        /** Nothing of this package is in front on the owner's screen: launch. */
        FREE,

        /** The app the owner is looking at is this package: do not launch. */
        IN_USE,
    }

    /**
     * Judges the package in front of the owner, as the platform reports it.
     *
     * [frontPkg] is null when the dump could not be read. An unreadable dump is [Verdict.FREE] rather than a refusal:
     * "I could not look" must not become "you are using it", or a shell hiccup would silently stop every launch.
     */
    fun judge(frontPkg: String?, pkg: String): Verdict {
        if (pkg.isBlank() || frontPkg.isNullOrBlank()) return Verdict.FREE
        return if (frontPkg == pkg) Verdict.IN_USE else Verdict.FREE
    }

    /**
     * The same question, asked of a `dumpsys activity activities` dump.
     *
     * Split out so the parsing and the rule are separately testable: [frontOnMain] is the platform read,
     * [judge] is the decision, and neither needs a device.
     */
    fun frontOnMain(dump: String, mainDisplayId: Int): String? =
        LaunchVerify.frontOnDisplay(dump, mainDisplayId)

    /** The dump-based form of [judge]. */
    fun judge(dump: String, pkg: String, mainDisplayId: Int): Verdict =
        judge(frontOnMain(dump, mainDisplayId), pkg)
}
