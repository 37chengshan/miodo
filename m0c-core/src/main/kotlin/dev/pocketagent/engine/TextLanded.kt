package dev.pocketagent.engine

/**
 * Whether a text write actually landed, decided by reading the field back.
 *
 * `ACTION_SET_TEXT` returning `true` only means the request was accepted, not that the field now
 * holds what was asked for. A WebView or a custom IME control can accept the action and keep its
 * old text, and then the engine would report a successful write and press send on an empty or stale
 * message.
 *
 * Pure on purpose: the device side reads the node back, this decides. That makes the rule testable
 * on the JVM and keeps the comparison from quietly drifting between call sites.
 */
object TextLanded {

    /** The verdict for one write. */
    enum class Verdict {
        /** The field holds the text that was asked for. */
        Landed,

        /**
         * The field holds something else (or nothing). The caller may try one more mechanism and
         * read again; if it still is not [Landed], the action is `NOT_DISPATCHED/text_not_landed`.
         */
        NotLanded,
    }

    /**
     * Compare what was written with what was read back.
     *
     * Normalization is deliberately small and only covers differences an input method legitimately
     * introduces:
     * - leading and trailing whitespace is dropped (an IME often adds or trims a trailing space);
     * - line endings are unified (`\r\n` and `\r` become `\n`);
     * - trailing whitespace on each line is dropped, for the same reason as the ends.
     *
     * Everything else must match exactly. Case, internal spacing and punctuation are the user's
     * text: an autocorrect that changes a character means the message is not the one that was
     * approved, and it must not be reported as landed.
     */
    fun compare(expected: String, readBack: String?): Verdict {
        if (readBack == null) return Verdict.NotLanded
        return if (normalize(readBack) == normalize(expected)) Verdict.Landed else Verdict.NotLanded
    }

    /** True when [compare] would say Landed. */
    fun landed(expected: String, readBack: String?): Boolean =
        compare(expected, readBack) == Verdict.Landed

    /** The one normalization both sides go through, so the comparison can never be one-sided. */
    fun normalize(text: String): String =
        text.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .trim()

    /**
     * How many characters of [readBack] may be recorded.
     *
     * The journal records a length and the verdict, never the text: a message can carry a phone
     * number or an address, and it is not the journal's business. This exists so callers never
     * hand-roll a `length` that could later be replaced by a `toString()`.
     */
    fun recordedLength(readBack: String?): Int = readBack?.length ?: -1
}
