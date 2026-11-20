/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the rule that a credential is never remembered.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/memory/SensitiveFilter.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Mika's filter has two sides and both are kept: passwords, one-time codes, card numbers and ID numbers are
 * refused, while phone numbers, addresses and birthdays are stored — those are exactly what a phone assistant
 * needs, and refusing them would make the feature useless.
 *
 * Deliberate change: the *vocabulary* is this repository's, not Mika's. `CredentialFields` already decides what an
 * OTP/password box is for the engine's gate, and a second list would drift from it — the same word being a secret
 * to the gate and harmless to memory is precisely the bug a shared list prevents. Mika's own additions that the
 * gate does not cover (CVV, the "pin 1234" rule, the ID/card check digits) are kept on top.
 */
package dev.pocketagent.memory

import dev.pocketagent.engine.CredentialFields

/** Why a piece of text may not be stored. Named so the owner is told the reason, not just "no". */
enum class SensitiveKind {
    /** A password, passphrase or PIN. */
    PASSWORD,

    /** A one-time code: SMS code, 2FA code, "验证码". */
    ONE_TIME_CODE,

    /** A card number (Luhn-valid), CVV, or the card's security code. */
    PAYMENT,

    /** A national ID number (18-digit, checksum-valid), or a passport-like number. */
    ID_NUMBER,

    /** An API key or token, in a shape the redactor already recognises. */
    API_KEY,
}

/** The verdict: [kind] when the text must not be stored, null when it may. */
data class Sensitivity(val kind: SensitiveKind, /** The word or shape that triggered it, for the log and the test. */ val matched: String)

/**
 * Whether a sentence may become a memory.
 *
 * The bias is Mika's and it is the right one: **a doubtful string is treated as a secret.** Refusing to store
 * "我妈电话 138…" because it contains ten digits would make the feature pointless, so the rules are shaped, not
 * "contains digits":
 *
 *  - a credential *word* within a short distance of a value (`GAP`), which is how people write 密码是 1234 and
 *    验证码:8891;
 *  - a bare Luhn-valid card number, and a bare checksum-valid ID number, with no keyword needed;
 *  - an API-key shape the redactor already knows.
 *
 * A phone number is 11 digits and fails both the Luhn and the ID checksum, which is why it passes: that is not a
 * happy accident, it is why the checksum rules are here rather than a "long number" rule.
 */
object SensitiveGate {

    /** Why [text] may not be stored, or null when it may. */
    fun inspect(text: String): Sensitivity? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        val normalized = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC)
        // The gate's own vocabulary first: the same words that make a field a credential field.
        credentialWord(normalized)?.let { return it }
        apiKey(normalized)?.let { return it }
        // Shapes with their own checksum need no keyword.
        cardNumber(normalized)?.let { return it }
        idNumber(normalized)?.let { return it }
        return null
    }

    /** True when [text] may be stored. */
    fun allowed(text: String): Boolean = inspect(text) == null

    // --- the vocabulary the engine's gate already uses -----------------------------------------------

    /**
     * A credential word followed (or preceded) closely by a value.
     *
     * Reusing [CredentialFields]' words means the set cannot drift: a word that makes the engine refuse to type
     * also makes memory refuse to store.
     */
    private fun credentialWord(text: String): Sensitivity? {
        val lower = text.lowercase()
        for (word in CredentialFields.otpWords) {
            if (!lower.contains(word)) continue
            // The word alone is not enough — "我忘了验证码" is not a code. A value has to be near it.
            if (valueNear(lower, word)) return Sensitivity(SensitiveKind.ONE_TIME_CODE, word)
        }
        for (word in CredentialFields.passwordWords) {
            if (!lower.contains(word)) continue
            if (valueNear(lower, word)) return Sensitivity(SensitiveKind.PASSWORD, word)
        }
        // The gate's short OTP words are whole-token matches there (otp inside hotpot is not an OTP), so they need
        // the same treatment here rather than a substring search.
        for (token in CredentialFields.otpTokens) {
            if (!containsWord(lower, token)) continue
            if (valueNear(lower, token)) return Sensitivity(SensitiveKind.ONE_TIME_CODE, token)
        }
        for (token in CredentialFields.passwordTokens) {
            if (!containsWord(lower, token)) continue
            if (valueNear(lower, token)) return Sensitivity(SensitiveKind.PASSWORD, token)
        }
        // Mika's additions the field vocabulary does not carry: they are about what a person types *into* a
        // field, not about the field itself.
        for (word in EXTRA_SECRET_WORDS) {
            if (!lower.contains(word)) continue
            if (valueNear(lower, word)) return Sensitivity(SensitiveKind.PAYMENT, word)
        }
        return null
    }

    /** A whole-token match: `otp` matches in "otp is 1234" and not in "hotpot". */
    private fun containsWord(text: String, word: String): Boolean =
        Regex("""(?<![a-z0-9])${Regex.escape(word)}(?![a-z0-9])""").containsMatchIn(text)

    /**
     * Whether a value sits within [GAP] characters of [word].
     *
     * `GAP` is short on purpose: "密码是多少？我想改密码，顺便记一下我生日是 5 月" must not be refused because the
     * sentence contains both a credential word and a number.
     */
    private fun valueNear(text: String, word: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(word, from)
            if (at < 0) return false
            val after = text.substring((at + word.length).coerceAtMost(text.length))
                .take(GAP)
                .trimStart(' ', ':', '：', '=', '是', '为', '叫', ',', '，', '-', '—')
            // The value may also come first (1234 是密码, 889911 是我的验证码): strip the short connectors people
            // write between the two, then look at what is left immediately before the word.
            val before = CONNECTORS.replace(text.substring(0, at).takeLast(GAP), "")
            if (VALUE_PREFIX.containsMatchIn(after) || VALUE_SUFFIX.containsMatchIn(before)) return true
            from = at + word.length
        }
    }

    private fun apiKey(text: String): Sensitivity? {
        // Shapes a redactor recognises as a key: long provider prefixes and bearer-style tokens.
        for (pattern in API_KEY_SHAPES) {
            pattern.find(text)?.let { return Sensitivity(SensitiveKind.API_KEY, it.value.take(8) + "…") }
        }
        return null
    }

    private fun cardNumber(text: String): Sensitivity? {
        for (match in CARD_LIKE.findAll(text)) {
            val digits = match.value.filter(Char::isDigit)
            if (digits.length in 13..19 && luhn(digits)) {
                return Sensitivity(SensitiveKind.PAYMENT, digits.take(4) + "…" + digits.takeLast(2))
            }
        }
        return null
    }

    private fun idNumber(text: String): Sensitivity? {
        for (match in ID_NUMBER.findAll(text)) {
            if (validId(match.value)) return Sensitivity(SensitiveKind.ID_NUMBER, match.value.take(6) + "…")
        }
        return null
    }

    /** ISO 7064 MOD 11-2 over the 18-digit form, with a real birth date in the middle. */
    private fun validId(id: String): Boolean {
        if (id.length != 18) return false
        val birth = runCatching {
            java.time.LocalDate.of(
                id.substring(6, 10).toInt(),
                id.substring(10, 12).toInt(),
                id.substring(12, 14).toInt(),
            )
        }.getOrNull() ?: return false
        if (birth.year < 1900 || birth.isAfter(java.time.LocalDate.now())) return false
        val sum = (0 until 17).sumOf { (id[it] - '0') * ID_WEIGHTS[it] }
        return ID_CHECK[sum % 11] == id[17].uppercaseChar()
    }

    private fun luhn(digits: String): Boolean {
        var sum = 0
        digits.reversed().forEachIndexed { index, c ->
            var value = c - '0'
            if (index % 2 == 1) {
                value *= 2
                if (value > 9) value -= 9
            }
            sum += value
        }
        return sum % 10 == 0
    }

    /** How close a value has to be to a credential word. Short, so one sentence about two things is not refused. */
    private const val GAP = 12

    /**
     * The short connectors people write between a credential word and its value, in either order.
     *
     * A character class rather than a list of phrases: 是/为/叫/就是/我的 are the shapes, and 是我的 is the same
     * two words without the 的 that a character-class strip would have to guess at.
     */
    private val CONNECTORS = Regex("""[\s:：=,，、\-—]*(?:的|为|是|叫|就|也|我|user|my|is|was|are)*""")

    /** A value after the word: digits or a long token. */
    private val VALUE_PREFIX = Regex("""[A-Za-z0-9]{4,}""")

    /** A value before the word ("1234 是密码"): the same shape. */
    private val VALUE_SUFFIX = Regex("""[A-Za-z0-9]{4,}$""")

    /** Words about a payment credential, which the accessibility gate does not need but memory does. */
    private val EXTRA_SECRET_WORDS = listOf(
        "cvv", "cvc", "安全码", "卡号", "银行卡号", "信用卡号", "有效期", "expiry",
        "网银密码", "支付密码", "交易密码",
    )

    private val API_KEY_SHAPES = listOf(
        Regex("""\bsk-[A-Za-z0-9_-]{16,}"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{16,}"""),
        Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}"""),
        Regex("""\bBearer\s+[A-Za-z0-9._-]{20,}""", RegexOption.IGNORE_CASE),
        Regex("""\bAKIA[0-9A-Z]{16}\b"""),
    )

    private val ID_NUMBER = Regex("""(?<![0-9])[1-9][0-9]{16}[0-9Xx](?![0-9A-Za-z])""")

    /** Digits with single separators, the way a card is printed. */
    private val CARD_LIKE = Regex("""(?<![0-9])[0-9](?:[ -]?[0-9]){12,18}(?![0-9])""")

    private val ID_WEIGHTS = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    private const val ID_CHECK = "10X98765432"
}
