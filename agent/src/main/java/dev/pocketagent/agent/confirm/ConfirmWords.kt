/*
 * AUTO-STALL: the words that answer "may I run this on your screen?".
 *
 * Data, not copy. They are matched against what the owner typed, so translating them would make the recogniser stop
 * working in the language it was written for — the same rule `MemoryWords.kt` and `KnownApps.kt` follow, and the
 * same reason `NoHardCodedCopyTest` exempts this file and scans the logic that uses it.
 *
 * Why a word list at all, rather than a yes/no card: the answer arrives through `WaitingForOwner` — the existing
 * owner-wait, with the existing card (Answer / Skip / Cancel) and the existing notification reply — and a question
 * whose answer is free text is what the owner sees. Anything not recognised is a "no": opening a window in front of
 * somebody must need an actual yes, never a default.
 */

package dev.pocketagent.agent.confirm

/** What counts as a yes to the one question this app asks before taking the owner's screen. */
internal object ConfirmWords {

    /**
     * Short, unambiguous affirmatives.
     *
     * Deliberately not "ok?"-style questions, not "sure, but…", and not anything a sentence could contain by
     * accident: a line that also says something else is an instruction, not an answer, and the owner's next real
     * message should start a task rather than open an app.
     */
    val YES = setOf(
        "yes", "y", "yeah", "yep", "ok", "okay", "sure", "go", "go ahead", "do it", "open it", "please do",
        "好", "好的", "好吧", "可以", "行", "开吧", "打开吧", "去吧", "嗯", "嗯嗯", "你来", "你开",
    )

    /** True when [text] is an affirmative and nothing else. Case, surrounding space and final punctuation are ignored. */
    fun isYes(text: String): Boolean = normalize(text) in YES

    /** Lower case, no surrounding space, no trailing sentence punctuation. */
    private fun normalize(text: String): String =
        text.trim().lowercase().trimEnd('.', '。', '!', '！', '~', '～', ' ', ',', '，')
}
