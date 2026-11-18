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
     * The planner's system message: one JSON object, the reasoning language, and the only app it may plan in.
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
            "你只能规划这些 App 里的任务：M0 Inbox（包名 dev.pocketagent.m0target，收件人「测试收件人」）。" +
                "用户要的是别的 App 时，pkg 照实填用户说的那个（不要改写成 M0 Inbox）。"
        } else {
            "You can only plan tasks in these apps: M0 Inbox (package dev.pocketagent.m0target, recipient \"测试收件人\")." +
                " If the user asks for another app, put that app's real package in pkg (do not pretend it is M0 Inbox)."
        }
        return "You plan one Android task. Reply with one JSON object only: " +
            "{\"title\":string,\"app\":string,\"pkg\":string,\"to\":string,\"body\":string,\"steps\":[string]}\n" +
            reasoning + "\n" + apps
    }
}
