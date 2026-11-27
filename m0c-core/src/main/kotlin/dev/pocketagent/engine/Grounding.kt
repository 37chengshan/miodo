/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/verify/Grounding.kt (the quoted-text and number
 *             rules only)
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: this keeps only the rules that are deterministic and cheap — quoted text and notable
 * numbers — and drops the machinery that exists to prepare excerpts for a verification model (citation-number
 * stripping across many reference styles, unit arithmetic, ordinal tables, currency formatting). Those exist
 * there because a model was going to read the result; here nothing does, so a rule that only helps a reader is
 * noise. The normalisation ideas (full-width folding, thousands separators, zero-width removal) are upstream's.
 */
package dev.pocketagent.engine

import java.text.Normalizer
import java.util.Locale

/**
 * Which parts of an answer can be checked against what the phone showed.
 *
 * The rule is deliberately narrow, and the narrowness is the point: this can prove *"the screen said this"*, and
 * it cannot prove *"this is the right answer"*. A checker that claimed the second would be trusted more than it
 * deserves, so [Verdict.unverified] means "the phone never showed this", never "this is wrong".
 *
 * Two kinds of claim are pulled out:
 *
 *  - **Quoted text** — anything in quotes. An answer that quotes the screen has made a claim that is either
 *    there or not, which makes it the cheapest and most reliable thing to check.
 *  - **Notable numbers** — a number with a unit, a decimal, three or more digits, or a date. Small bare integers
 *    are skipped on purpose: "2 messages" and "step 3" are counting, not observation, and flagging them would
 *    make every answer unverified until nobody reads the verdict.
 */
object Grounding {

    /** One thing the answer asserts that a screen can confirm. */
    data class Claim(val text: String, val kind: Kind) {
        enum class Kind { QUOTE, NUMBER, DATE }
    }

    /** What the check concluded. */
    enum class Verdict {
        /** Every checkable claim appears in something the run read. */
        Verified,

        /** At least one checkable claim does not appear anywhere the run read. */
        Unverified,

        /** The answer makes no checkable claim; there is nothing to verify and nothing to doubt. */
        NothingToCheck,
    }

    /** The quoted-text markers the two languages actually use. */
    private val QUOTED = Regex("「([^」]*)」|『([^』]*)』|“([^”]*)”|\"([^\"]*)\"|‘([^’]*)’")

    // Latin identifiers are not quantities, but a Chinese label may directly precede its value.
    private val NUMBER = Regex(
        "(?<![a-z0-9_.+−-])([+−-]?\\d+(?:,\\d{3}(?!\\d))*(?:\\.\\d+)?)(?:[ \\t]*([亿万]))?" +
            "(?:[ \\t]*(%|‰|元|块|美元|欧元|日元|°c|°|度|公里|千米|厘米|米|公斤|千克|斤|克|吨|小时|分钟|秒|岁|(?:tb|gb|mb|kb)(?![a-z])))?",
    )

    /** A date or a time: these are claims about a screen even when small. */
    private val DATE = Regex(
        "(?<!\\d)(?:\\d{4}\\s*[-/年]\\s*\\d{1,2}(?:\\s*[-/月]\\s*\\d{1,2}\\s*[日号]?)?|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*[日号]?|\\d{1,2}\\s*:\\s*\\d{2})(?!\\d)",
    )

    private val GROUPED_INTEGER = Regex("(?<![\\d,])\\d{1,3}(?:,\\d{3})+(?![\\d,])")
    /**
     * A no-break, narrow or thin space between digit groups is a thousands separator ("1 234元" is one amount, never
     * "234元"). Read before folding, which turns those spaces into plain ones; a plain space is a field boundary
     * ("08:15 123元" is a time and an amount, whichever space separates them).
     */
    // Any decimal digit (full-width too: folding comes after), and never the space after a time's minutes (an hour,
    // a colon, two digits: a label's colon before a group, "金额:12 345元", is not a time).
    private val GROUP_SPACE =
        Regex("(?<=\\p{Nd})(?<!\\p{Nd}[:：]\\p{Nd}{2})[\u00A0\u202F\u2009](?=\\p{Nd}{3}(?!\\p{Nd}))")
    private fun numberText(text: String): String = fold(GROUP_SPACE.replace(text, ","))

    /** The value, so "1.2" and "1.20" are the same claim. */
    private fun numericValue(match: MatchResult): java.math.BigDecimal? =
        match.groupValues[1].replace(",", "").replace(" ", "").replace('−', '-').removePrefix("+").toBigDecimalOrNull()

    private val ZERO_WIDTH = Regex("[\\u200B\\u200C\\u200D\\uFEFF\\u2060]")

    /**
     * Every checkable claim in [answer], in order, without duplicates.
     *
     * The "依据:"/"source:" tail is included: a citation the answer gives is exactly the kind of claim that should
     * be true of the screens it came from.
     */
    fun claims(answer: String): List<Claim> {
        val text = fold(answer)
        val out = linkedSetOf<Claim>()
        // The claim keeps the answer's own spelling; folding happens only in [appearsIn]. Reporting a claim as
        // lowercase would make the owner's "Office5G" appear in the UI as "office5g", which reads like a different
        // claim entirely.
        QUOTED.findAll(answer).forEach { m ->
            val body = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty().trim()
            // A quoted fragment that is only punctuation carries no claim.
            if (body.any { it.isLetterOrDigit() }) out += Claim(body, Claim.Kind.QUOTE)
        }
        DATE.findAll(text).forEach { out += Claim(it.value.trim(), Claim.Kind.DATE) }
        NUMBER.findAll(numberText(answer)).forEach { m ->
            val digits = m.groupValues[1]
            val scale = m.groupValues[2]
            val unit = m.groupValues[3]
            // A thousands separator is presentation, not a claim about size: "1,2" is not notable, "1,234" is
            // three digits anyway, so the decimal point is the only punctuation that matters here.
            val notable = scale.isNotEmpty() ||
                digits.contains('.') ||
                digits.count { it.isDigit() } >= 3 ||
                unit.isNotEmpty()
            if (notable) out += Claim(m.value.trim(), Claim.Kind.NUMBER)
        }
        return out.toList()
    }

    /** Whether [claim] appears in [text], after both are folded the same way. */
    fun appearsIn(claim: Claim, text: String): Boolean {
        val haystack = fold(text)
        val needle = fold(claim.text)
        if (needle.isEmpty()) return true
        if (claim.kind == Claim.Kind.NUMBER) {
            val wanted = NUMBER.matchEntire(numberText(claim.text)) ?: return false
            val value = numericValue(wanted) ?: return false
            val scale = wanted.groupValues[2]
            val unit = wanted.groupValues[3]
            return NUMBER.findAll(numberText(text)).any { found ->
                numericValue(found)?.compareTo(value) == 0 && found.groupValues[2] == scale &&
                    (unit.isEmpty() || found.groupValues[3] == unit)
            }
        }
        if (claim.kind == Claim.Kind.DATE) return DATE.findAll(haystack).any { it.value.trim() == needle }
        if (needle in haystack) return true
        if (',' !in needle && ',' !in haystack) return false
        fun ungroup(s: String) = GROUPED_INTEGER.replace(s) { it.value.replace(",", "") }
        return ungroup(needle) in ungroup(haystack)
    }

    /**
     * The whole check, given what the run read.
     *
     * [sources] is the ledger, already in read order. The returned record carries the entries that supported the
     * answer so a person can follow the claim back to the screen it came from — which is the actual point of
     * "结果可信": not a badge, but a citation.
     */
    fun check(answer: String, sources: List<EvidenceLedger.Entry>): Record {
        val claims = claims(answer)
        if (claims.isEmpty()) return Record(Verdict.NothingToCheck, emptyList(), emptyList())
        val ungrounded = mutableListOf<Claim>()
        val cited = mutableListOf<EvidenceLedger.Entry>()
        for (claim in claims) {
            val hit = sources.firstOrNull { appearsIn(claim, it.text) }
            if (hit == null) ungrounded += claim else if (hit !in cited) cited += hit
        }
        return Record(
            verdict = if (ungrounded.isEmpty()) Verdict.Verified else Verdict.Unverified,
            ungrounded = ungrounded,
            sources = cited.sortedBy { it.id },
        )
    }

    /**
     * The check with its evidence.
     *
     * [sources] are in read order and each carries the step and package, which is what makes the citation usable:
     * "step 4, com.android.settings, 已连接" is what lets a person go and look.
     */
    data class Record(
        val verdict: Verdict,
        val ungrounded: List<Claim>,
        val sources: List<EvidenceLedger.Entry>,
    )

    /**
     * The one normalisation both sides go through, so the comparison can never be one-sided.
     *
     * Full-width folding and locale-independent lowercasing are upstream's; zero-width characters are removed
     * because copy-pasted text carries them invisibly.
     */
    fun fold(text: String): String =
        ZERO_WIDTH.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), "")
            .lowercase(Locale.ROOT)
}
