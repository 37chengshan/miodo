package dev.pocketagent.agent

/**
 * Every instruction the model is sent, in one place.
 *
 * These are **not user-facing copy** and must never move into `res/values`: they are arguments to a model, and
 * translating them changes its behaviour rather than the app's language. The Chinese sentence here is not "the
 * Chinese translation" — it is the measured instruction that makes a reasoning model answer in Chinese
 * (2026-11-18: "think in the same language as the user" alone left the reasoning in English), and it is chosen
 * by the phone's language on purpose.
 *
 * The string-literal scanner (`NoHardCodedCopyTest`) exempts this file for that reason; every other file is
 * still checked, so a sentence that *is* copy cannot hide here by accident — only by being about the model.
 */
object ModelPrompts {

    /** Which reasoning language to ask for, from the device's first locale. */
    fun reasoningLanguage(locale: String): String = if (locale.startsWith("en")) "en" else "zh"

    /**
     * The planner's system message: one JSON object that names the app to open and what to say in it.
     *
     * Two things changed for S4 (2026-11-18) and both are deliberate:
     *
     *  - the plan may name **any app the owner has on their phone**; the old text forbade everything but
     *    M0 Inbox and then told the model to write the real package anyway, which it could not do without
     *    contradicting itself. The app is now the choice the plan makes, and `pkg` is how the loop opens it.
     *  - it is the **start** of the task, not a script: the agent loop reads the screen and works out the
     *    steps on screen, so asking for a full step list upfront made the model invent screen details it had
     *    never seen. It still returns `steps` (the contract's shape does not change by app), as the first
     *    guess it would try.
     *
     * [language] is the app's language (`zh` or `en`, see [reasoningLanguage]).
     */
    fun plannerSystem(language: String): String {
        val chinese = language.startsWith("zh")
        val reasoning = if (chinese) {
            "Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it."
        } else {
            "Write all of your reasoning in English, because the user reads it."
        }
        val apps = if (chinese) {
            "选用户要用的那个 App：app 填它的显示名，pkg 填它的包名（例如 dev.pocketagent.m0target）。" +
                "你看不到屏幕，所以 steps 只写你打算先做的几步；真正点击什么会在屏幕上边看边决定。"
        } else {
            "Pick the app the user is asking for: `app` is its display name and `pkg` is its package name " +
                "(for example dev.pocketagent.m0target). You cannot see the screen, so `steps` is only the first " +
                "few things you intend to try; what to tap is worked out on screen."
        }
        return "You plan one Android task. Reply with one JSON object only: " +
            "{\"title\":string,\"app\":string,\"pkg\":string,\"to\":string,\"body\":string,\"steps\":[string]}\n" +
            reasoning + "\n" + apps
    }
}
