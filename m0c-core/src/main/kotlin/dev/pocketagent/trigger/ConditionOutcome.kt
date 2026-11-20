package dev.pocketagent.trigger

import dev.pocketagent.contracts.json.Json
import dev.pocketagent.contracts.json.JsonValue

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the machine result of a condition check.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/trigger/ConditionOutcome.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * One edit: the parser reads this module's own JSON tree (`dev.pocketagent.contracts.json`) instead of
 * kotlinx.serialization's. The rules — including "an unreadable answer and a failed check are never 'the
 * condition does not hold'" — are unchanged.
 */

/**
 * A condition check's machine result. Neither an unparsable answer nor a failed check may be treated as
 * "the condition does not hold": both are [Error], and the caller decides what a failed check means.
 */
sealed interface ConditionOutcome {
    /** [value] is the key value to compare against next time (say, "lowest ¥620"); null when the check gave none. */
    data class Checked(val met: Boolean, val evidence: String?, val value: String? = null) : ConditionOutcome
    data class Error(val reason: String) : ConditionOutcome

    companion object {
        const val VALUE_MAX = 80
        private const val EVIDENCE_MAX = 500

        fun parse(answer: String): ConditionOutcome {
            val raw = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val body = runCatching { Json.parse(raw) as? JsonValue.JsonObject }.getOrNull()
                ?: return Error("condition check returned nothing readable")
            val met = (body.fields["met"] as? JsonValue.JsonBoolean)?.value
                ?: return Error("condition check result has no met state")
            val evidence = text(body.fields["evidence"])?.take(EVIDENCE_MAX)
            val value = text(body.fields["value"])?.let(::normalize)?.ifEmpty { null }
            return Checked(met, evidence, value)
        }

        /** A string, number or boolean is taken as written; JSON null, objects and arrays count as absent. */
        private fun text(e: JsonValue?): String? = when (e) {
            is JsonValue.JsonString -> e.value
            is JsonValue.JsonNumber -> if (e.value == e.value.toLong().toDouble()) {
                e.value.toLong().toString()
            } else {
                e.value.toString()
            }
            is JsonValue.JsonBoolean -> e.value.toString()
            else -> null
        }

        private val FORMAT = Regex("\\p{Cf}")

        // Android's regex (ICU) does not accept inline flags such as (?U); \p{Z} covers ideographic and
        // no-break spaces as well as the line and paragraph separators.
        private val BLANK = Regex("[\\s\\p{Cc}\\p{Z}]+")

        /**
         * An observed value goes into the plan page and into the next check's instruction: strip format
         * characters, collapse whitespace and control characters into one space, and cut to [VALUE_MAX]
         * code points (not UTF-16 units, so a surrogate pair is never split).
         */
        private fun normalize(raw: String): String {
            val flat = raw.replace(FORMAT, "").replace(BLANK, " ").trim()
            if (flat.codePointCount(0, flat.length) <= VALUE_MAX) return flat
            return flat.substring(0, flat.offsetByCodePoints(0, VALUE_MAX)).trimEnd()
        }
    }
}
