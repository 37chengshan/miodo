/*
 * W4a: the words that make a sentence a memory request.
 *
 * Data, not copy. These are matched against what the owner typed, so translating them would make the recogniser
 * stop working in the language it was written for — the same reason `KnownApps.kt` holds app names rather than
 * resource strings. `NoHardCodedCopyTest` exempts this file and scans `MemoryCommands.kt`, so the *logic* stays
 * under the gate and only the tables are outside it.
 *
 * Where they came from: nowhere in Mika or PhoneGo — neither recognises a command from the sentence; Mika's model
 * calls a `remember` tool. This list is this app's, and it is deliberately short and closed: a verb that is not here
 * means the sentence is planned as an ordinary task, which is the safe direction.
 */

package dev.pocketagent.agent.memory

/**
 * The phrases that ask to store something, longest first.
 *
 * Longest first is load-bearing: 请帮我记住 must match before 记住, or the stored content would begin with 帮我.
 * English is included because the owner may write in it, and 记得 covers the idiomatic 记得… as well as 记住.
 */
internal object MemoryWords {

    val REMEMBER_VERBS = listOf(
        "请帮我记住", "帮我记住", "记住这个", "记住一下", "记一下", "记住", "记得",
        "please remember", "remember that", "remember this", "remember",
    )

    val FORGET_VERBS = listOf(
        "请帮我忘掉", "帮我忘掉", "忘掉这个", "忘掉一下", "忘掉", "删除记忆", "忘记",
        "please forget", "forget that", "forget about", "forget",
    )

    /**
     * Prefixes that may precede the verb without making it part of a longer instruction.
     *
     * Includes the time-shaped openers (从现在起, from now on) because a standing instruction usually starts with one,
     * and the verb comes after it rather than at position zero.
     */
    val LEADING = listOf(
        "请", "帮我", "麻烦", "能否", "可以",
        "从现在起", "从今以后", "以后", "往后",
        "please", "can you", "could you", "from now on", "starting now",
    )

    /**
     * Ways a sentence ends when it is a question.
     *
     * 记住…了吗？ is the owner asking whether the app remembered; storing its text as a memory would be an answer
     * to a different question.
     */
    val IS_QUESTION = listOf("?", "？", "吗", "吗？")

    /** Trailing punctuation, stripped from what follows the verb. */
    const val TRAILING_PUNCT = "。.,，!！…~～ "

    /**
     * Sentence-final particles: 记住我喜欢喝拿铁啊 → 我喜欢喝拿铁.
     *
     * A closed list on purpose. Guessing which Chinese character is a particle would eventually eat a real word,
     * and a memory with its last character missing is worse than one with a trailing 啊.
     */
    const val TRAILING_PARTICLES = "啊呀吧呢哦嘛啦"

    /**
     * Words that mark a standing instruction rather than a fact.
     *
     * Only chooses which of two headers the line appears under; both are injected, so being wrong here changes
     * nothing the model can act on.
     */
    val PREFERENCE_MARKERS = listOf(
        "以后", "从此", "每次", "默认", "一律", "总是", "不要再",
        "from now on", "always", "by default", "never",
    )
}
