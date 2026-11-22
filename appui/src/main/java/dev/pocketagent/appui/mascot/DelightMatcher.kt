package dev.pocketagent.appui.mascot

/**
 * M13a: the whole-sentence classification behind the cat's little answers.
 *
 * Moved here from `ui/Play.kt` unchanged in behaviour: it was already a pure function (no Compose, no resources),
 * and the policy needs the same classification as the chat path. One copy, so "喵" cannot mean one thing in the
 * policy and another in the joke.
 *
 * **Whole sentence only.** The owner saying 我家的喵很可爱 is talking about their cat, not to it; matching a
 * substring would turn every mention of a cat into the cat answering, which is the bug this rule exists for. The
 * sentence is trimmed, its leading and trailing punctuation and whitespace are dropped, case is folded, and what
 * remains must *be* the phrase.
 */
enum class DelightMatch {
    /** 「喵」「meow」「喵喵」「nya」— the original all-vowel rule, kept. */
    Meow,

    /** 「你是猫吗」「Are you a cat?」 */
    CatQuestion,

    /** 「击掌」「high five」 */
    HighFive,

    /** 「晚安」「goodnight」「gn」 */
    Goodnight,

    /** 「摸摸头」「摸摸」「pat」「headpat」 — the pre-existing joke, kept for the chat path. */
    HeadPat,
}

object DelightMatcher {

    /**
     * The sentence without what a person types around it: surrounding whitespace, surrounding punctuation, and
     * case. Kept inside the sentence is kept — 「我家的喵很可爱」 must stay that whole sentence.
     */
    fun normalize(text: String): String = text.trim()
        .trim { it.isWhitespace() || it.isPunctuation() }
        .lowercase()
        .trim()

    /** The classification, or null when this is an ordinary message. */
    fun match(text: String): DelightMatch? {
        val s = normalize(text)
        if (s.isEmpty()) return null
        // Meow keeps the original rule: every character is 喵, or it is a run of meow/nya. 喵喵 and Meow!! both
        // match; 我家的喵很可爱 does not, because it has other characters in it.
        val letters = s.filter { it.isLetter() || it.isIdeographic() }
        if (letters.isNotEmpty() && (letters.all { it == '喵' } || Regex("(meow|nya)+").matches(letters))) {
            return DelightMatch.Meow
        }
        val compact = s.filter { it.isLetter() || it.isIdeographic() }
        return when (compact) {
            "你是猫吗", "areyouacat" -> DelightMatch.CatQuestion
            "击掌", "highfive" -> DelightMatch.HighFive
            "晚安", "goodnight", "gn" -> DelightMatch.Goodnight
            "摸摸头", "摸摸", "pat", "headpat" -> DelightMatch.HeadPat
            else -> null
        }
    }
}

/** Ideographic characters (CJK), the same test the old `Play.kt` joke used. */
private fun Char.isIdeographic(): Boolean = Character.isIdeographic(code)

/** Punctuation, in both scripts: ASCII and the CJK marks a person actually types. */
private fun Char.isPunctuation(): Boolean =
    Character.isWhitespace(this) || this in ".,!?;:，。！？；：、—－-…~～「」『』“”\"'（）()[]【】<>《》"
