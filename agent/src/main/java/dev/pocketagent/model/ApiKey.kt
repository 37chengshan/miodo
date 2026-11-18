package dev.pocketagent.model

/**
 * What a saved API key may contain: printable ASCII (0x21..0x7E), no spaces, no newlines.
 *
 * This is not cosmetic. OkHttp refuses to set a header whose value has a control character or a
 * non-ASCII byte, and its `IllegalArgumentException` message *contains the whole value* — so a key
 * with a stray newline (a common copy/paste accident) would leak itself into a crash report. It is
 * therefore rejected before it is stored, and the message below never quotes it.
 */
object ApiKey {

    const val MAX_LENGTH = 4_096

    /** Why a key cannot be stored; the UI turns it into words, so nothing here can quote the key. */
    enum class Problem { Empty, TooLong, BadCharacters }

    /** null when [key] is acceptable. */
    fun problem(key: String): Problem? = when {
        key.isEmpty() -> Problem.Empty
        key.length > MAX_LENGTH -> Problem.TooLong
        key.any { it.code < 0x21 || it.code > 0x7E } -> Problem.BadCharacters
        else -> null
    }
}
