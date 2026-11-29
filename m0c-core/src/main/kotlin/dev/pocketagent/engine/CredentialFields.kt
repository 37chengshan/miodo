package dev.pocketagent.engine

/**
 * Which inputs are **credential fields**: password boxes and one-time-code (OTP) boxes.
 *
 * Pure and Android-free on purpose. The observation backend reads `AccessibilityNodeInfo`
 * and hands the strings here; the engine's gate uses the same answer, so the mask and the
 * refusal can never disagree about what a field is.
 *
 * The bias is deliberate: **a questionable field is treated as a credential field**. Missing
 * an OTP box means its digits reach an observation and a model prompt; wrongly flagging a
 * search box means the agent refuses to type there and the owner types it themselves. The
 * second failure is annoying, the first one is a leak.
 */
object CredentialFields {

    /**
     * Hint/id words that name a one-time code. English is matched after lowercasing and
     * stripping separators, so `one-time-code`, `oneTimeCode` and `ONE_TIME_CODE` all land on
     * `onetimecode`; Chinese is matched as a substring because it has no word separators.
     */
    val otpWords: List<String> = listOf(
        // English: long enough to match as a substring without false hits
        "verificationcode",
        "verifycode",
        "verification",
        "securitycode",
        "authcode",
        "onetimecode",
        "onetimepassword",
        "onetime",
        "smscode",
        "smsotp",
        "passcode",
        // Chinese
        "验证码",
        "校验码",
        "动态码",
        "动态密码",
        "短信码",
        "确认码",
        "授权码",
        "一次性密码",
        "安全码",
    )

    /**
     * Short OTP words that must match a **whole token**, not a substring.
     *
     * `otp` inside `footprint` and `hotpot`, or `2fa` inside nothing but still short enough to
     * surprise — at three or four letters a substring rule starts refusing ordinary words. These
     * are compared against the tokens produced by [tokens] instead.
     */
    val otpTokens: Set<String> = setOf("otp", "totp", "smsotp", "2fa", "mfa")

    /**
     * Words that name a password box. `isPassword` on the node is the primary signal; these
     * catch a field whose flag the platform did not set (a web view, a custom control).
     */
    val passwordWords: List<String> = listOf(
        "password",
        "passwd",
        "passphrase",
        "密码",
        "口令",
    )

    /** Short password words, matched as whole tokens for the same reason as [otpTokens]. */
    val passwordTokens: Set<String> = setOf("pwd")

    /**
     * `AutofillHints` values Android defines for one-time codes. These are the strongest
     * signal available: an app only sets them when it actually wants an OTP autofilled.
     */
    val otpAutofillHints: Set<String> = setOf(
        "oneTimeCode",
        "smsOTPCode",
    )

    /**
     * `InputType` variations that mean "password" for a **text** field (`TYPE_TEXT_VARIATION_*`).
     *
     * The class bits matter: `0x10` is `TYPE_TEXT_VARIATION_URI` for a text field and
     * `TYPE_NUMBER_VARIATION_PASSWORD` only for a number field. Masking the variation alone
     * called Chrome's URL bar a password box and refused every write into it
     * (`sensitive_field`, measured 20261129-114604).
     */
    private val textPasswordVariations: Set<Int> = setOf(
        0x00000080, // TYPE_TEXT_VARIATION_PASSWORD
        0x00000090, // TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        0x000000e0, // TYPE_TEXT_VARIATION_WEB_PASSWORD
        // 0xb0 (TYPE_TEXT_VARIATION_FILTER) was here and is not a password variation; it refused filter/search
        // fields the same way 0x10 refused the omnibox.
    )

    /** `InputType.TYPE_MASK_VARIATION`. */
    private const val VARIATION_MASK = 0x00000ff0

    /** `InputType.TYPE_MASK_CLASS`. */
    private const val CLASS_MASK = 0x0000000f
    private const val CLASS_TEXT = 0x00000001
    private const val CLASS_NUMBER = 0x00000002

    /** `TYPE_NUMBER_VARIATION_PASSWORD` — only a password when the field is a number field. */
    private const val NUMBER_VARIATION_PASSWORD = 0x00000010

    /**
     * Whether [inputType] says "password".
     *
     * A field with no class bits (a caller that passed the bare variation) is judged by the text rules, which is
     * what every existing caller and test meant; `0x10` is deliberately **not** among them, because without a
     * number class it is the URI variation — the omnibox, not a password.
     */
    private fun inputTypeIsPassword(inputType: Int): Boolean {
        val variation = inputType and VARIATION_MASK
        return when (inputType and CLASS_MASK) {
            CLASS_NUMBER -> variation == NUMBER_VARIATION_PASSWORD
            CLASS_TEXT -> variation in textPasswordVariations
            else -> variation in textPasswordVariations
        }
    }

    /**
     * True when [element]'s hint, resource id, autofill hints or input type name a password.
     *
     * [isPassword] is the node's own flag and wins on its own; the rest is the fallback for a
     * backend or a platform that did not set it.
     */
    fun isPassword(
        isPassword: Boolean,
        hint: String? = null,
        resourceId: String? = null,
        autofillHints: Collection<String>? = null,
        inputType: Int? = null,
    ): Boolean {
        if (isPassword) return true
        if (inputType != null && inputTypeIsPassword(inputType)) return true
        if (autofillHints?.any { it.equals("password", ignoreCase = true) } == true) return true
        return containsAny(hint, passwordWords) ||
            containsAny(resourceId, passwordWords) ||
            containsToken(hint, passwordTokens) ||
            containsToken(resourceId, passwordTokens)
    }

    /**
     * True when the field asks for a one-time code.
     *
     * Any one signal is enough: an autofill hint, a word in the hint, a word in the resource
     * id. There is no "and" here on purpose — see the bias note on this file.
     */
    fun isOtp(
        hint: String? = null,
        resourceId: String? = null,
        autofillHints: Collection<String>? = null,
        label: String? = null,
    ): Boolean {
        if (autofillHints?.any { hint -> otpAutofillHints.any { it.equals(hint, ignoreCase = true) } } == true) {
            return true
        }
        return containsAny(hint, otpWords) ||
            containsAny(resourceId, otpWords) ||
            containsToken(hint, otpTokens) ||
            containsToken(resourceId, otpTokens) ||
            containsToken(label, otpTokens)
    }

    /**
     * The single question the observation layer and the gate both ask.
     *
     * A field is a credential field when it is a password box or an OTP box. Nothing about it
     * can make it safe: the answer is a property of the field, not of the text someone wants
     * to put in it.
     */
    fun isCredentialField(
        isPassword: Boolean = false,
        hint: String? = null,
        resourceId: String? = null,
        autofillHints: Collection<String>? = null,
        label: String? = null,
        inputType: Int? = null,
    ): Boolean = isPassword(
        isPassword = isPassword,
        hint = hint,
        resourceId = resourceId,
        autofillHints = autofillHints,
        inputType = inputType,
    ) || isOtp(
        hint = hint,
        resourceId = resourceId,
        autofillHints = autofillHints,
        label = label,
    )

    /** Separators out, lowercase in: `one-time-code` and `oneTimeCode` become one word. */
    private fun squash(text: String): String =
        text.filter { it.isLetterOrDigit() }.lowercase()

    /**
     * The pieces of [text] a short word may match: split on anything that is not a letter or
     * digit, then again at camelCase boundaries.
     *
     * `smsOtpCode` yields `sms`, `otp`, `code`, `smsotpcode`; `sms-otp` yields `sms`, `otp`;
     * `otp_input` yields `otp`, `input`; `footprint` yields only `footprint`.
     */
    fun tokens(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        val out = LinkedHashSet<String>()
        // camelCase before lowercasing: the capital is the only boundary marker there.
        for (part in text.split(Regex("[^A-Za-z0-9\\u4e00-\\u9fff]+"))) {
            if (part.isEmpty()) continue
            out += part.lowercase()
            out += part.split(Regex("(?<=[a-z0-9])(?=[A-Z])")).map { it.lowercase() }
        }
        return out
    }

    /** A long or Chinese word: a substring anywhere is enough. */
    private fun containsAny(text: String?, words: List<String>): Boolean {
        if (text.isNullOrBlank()) return false
        val squashed = squash(text)
        if (squashed.isEmpty()) return false
        return words.any { squashed.contains(it) }
    }

    /** A short word: it must be one of the tokens, not a piece of a longer one. */
    private fun containsToken(text: String?, words: Set<String>): Boolean =
        tokens(text).any { it in words }
}
