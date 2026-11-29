/*
 * The retry and send-check rules are ported from Poki — https://github.com/poki/poki, commit 1d27f306
 *   Original: native/ios/PokiCore/Sources/PokiCore/Computer.swift (recoverType ~1615-1650, sendCheck ~1320)
 *   AGPL-3.0. Logic only; the Swift was rewritten for Android's tree and this repo's [TextLanded] comparison.
 * See NOTICE at the repository root.
 */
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
     * What to do after a type that failed or timed out — the three rules from Poki's `recoverType`.
     *
     * The situation: the write reported an error, but the field may hold the text anyway (the runner answered
     * late, or reported an error after typing). Reading the field is what turns that into a decision instead of
     * a guess, and the guess has two failure modes that are both bad: typing again doubles the message, and
     * giving up loses text the owner already dictated.
     *
     *  - **All of it is there** → it counts as typed. Nothing else to do.
     *  - **The field is empty** (a placeholder is not text) → retry once. A second try cannot double anything,
     *    and this is what the README's "type it again" expectation is based on.
     *  - **Anything else** — someone else's text, a half-typed field, an unreadable one → **do not type again**.
     *    The caller reports what the field holds; retyping here is how an app ends up with the message twice.
     */
    enum class AfterFailure {
        /** The text is in the field: the action counts as done. */
        AlreadyThere,

        /** The field is empty, so one more attempt is safe. */
        RetryOnce,

        /** Something else is in the field: never type again. */
        DoNotRetype,
    }

    fun afterFailure(expected: String, readBack: String?): AfterFailure = when {
        readBack == null -> AfterFailure.DoNotRetype
        compare(expected, readBack) == Verdict.Landed -> AfterFailure.AlreadyThere
        normalize(readBack).isEmpty() -> AfterFailure.RetryOnce
        else -> AfterFailure.DoNotRetype
    }

    /**
     * Whether a send really went out, after Return in a chat app — Poki's `sendCheck`.
     *
     * The signal is the input field: after a successful send the message field is cleared, because the text moved
     * into a bubble. A field that still holds the text means the Return did not send it.
     *
     * What this deliberately does **not** claim is that the message arrived. A send that failed and one that is
     * still in flight look identical in the tree, and no app has been checked for the marks that separate them —
     * so the answer is "it left the field", and the caller looks at the screen again for the rest.
     */
    enum class SendCheck {
        /** The field no longer holds the text: the send left the composer. */
        LeftTheField,

        /** The field still holds the text: Return did not send it. */
        StillInTheField,
    }

    fun afterSend(typed: String, fieldNow: String?): SendCheck {
        if (fieldNow == null) return SendCheck.StillInTheField
        if (normalize(fieldNow).isEmpty()) return SendCheck.LeftTheField
        // Some apps keep the text and send anyway; the honest read is "still there", not a guess about bubbles.
        return if (compare(typed, fieldNow) == Verdict.Landed) {
            SendCheck.StillInTheField
        } else {
            // Different text in the field: the composer was cleared and something new was typed (or a draft was
            // restored). The message left.
            SendCheck.LeftTheField
        }
    }

    /**
     * What the field's text should be read as after the platform's own hint answer is applied.
     *
     * An empty editor shows its `hintText` as `text`, and `isShowingHintText` is the platform's own flag for exactly
     * that: a cleared Settings search box reads "Search settings", a cleared omnibox reads "Search or type web
     * address". Comparing that to "" says the clear did not land (set01 20261129-094457, msg01 20261129-095514).
     * A field that is showing a hint is empty by definition; so is a field whose text equals its hint even when the
     * flag is missing, and a field with no readable text.
     *
     * Fail-closed is kept: this only turns "the field shows its placeholder" into "", it never invents text.
     */
    fun fieldText(text: String?, hint: String?, showingHint: Boolean): String? {
        if (showingHint) return ""
        if (text == null) return ""
        if (hint != null && text == hint) return ""
        return text
    }

    /**
     * Chrome's new-tab search box (`com.android.chrome:id/search_box_text`) disappears the moment it has text: the
     * omnibox becomes a suggestion view whose rows carry the typed words (`line_1`/`line_2`), and the field node
     * the write was aimed at is gone by the time the read-back runs. A comparison against that stale node is
     * therefore "not landed" for a write that plainly landed — measured on chr01, 3/3 runs
     * (`text_not_landed` in the journal, while the suggestion list showed the URL and the page opened).
     *
     * The evidence here is a *new* exact occurrence of the words, compared with the screen as it was **before**
     * the write. That distinction is the fail-closed part: a node that already said `example.com` (a top-site
     * title, a history row, the previous field text) proves nothing, because it was there before the action; a
     * different new string proves nothing either. Only words that were not on the screen before and are there
     * now count, and the caller only asks this after the direct field read-back failed.
     *
     * @param expected the words the action asked to write.
     * @param before every text/description string the target window held immediately before the write.
     * @param after the same list, read again after the write.
     */
    fun appearedAfterReplacement(expected: String, before: List<String>, after: List<String>): Boolean {
        val want = normalize(expected)
        if (want.isEmpty()) return false
        fun occurrences(list: List<String>): Int = list.count { normalize(it) == want }
        return occurrences(after) > occurrences(before)
    }

    /**
     * How many characters of [readBack] may be recorded.
     *
     * The journal records a length and the verdict, never the text: a message can carry a phone
     * number or an address, and it is not the journal's business. This exists so callers never
     * hand-roll a `length` that could later be replaced by a `toString()`.
     */
    fun recordedLength(readBack: String?): Int = readBack?.length ?: -1
}
