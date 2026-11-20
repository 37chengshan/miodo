/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/record/Redactor.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: this is the text redaction only. Mika's version also masks whole argument objects for
 * specific tools (`type_text` into a password field, script sources, phone commands); this app has no such tool
 * surface yet, and porting masking rules for tools that do not exist would be rules nobody exercises. The patterns
 * (key shapes, bearer tokens, and the "when unsure, mask it" default) are upstream's.
 */
package dev.pocketagent.diagnostics

/**
 * Removes the things a diagnostic report must never carry.
 *
 * The rule that governs every decision here: **when unsure, mask it.** A report is written to be shared with
 * someone else, and a secret that survives one of these is not recoverable — the owner has no way to know it leaked.
 * So a pattern that might be a key is masked even when it is probably not, and a phone number is masked even when it
 * might be an order id.
 *
 * What this does *not* do is decide what is interesting. It takes text and returns text, so the collector can build
 * the report normally and hand the whole thing through at the end — one place to audit, instead of a mask call
 * beside every field that might be sensitive.
 */
object Redactor {

    /** What a masked value becomes. Fixed, so a report diffs cleanly between runs. */
    const val MASK = "***"

    /**
     * Key-shaped strings.
     *
     * Ordered longest-first so `sk-ant-` is matched before `sk-`, and a match consumes the whole token rather than
     * leaving half of it behind — a half-masked key is still a leaked key.
     */
    private val KEY_SHAPES = listOf(
        Regex("""\bsk-ant-[A-Za-z0-9_\-]{8,}"""),
        Regex("""\bsk-proj-[A-Za-z0-9_\-]{8,}"""),
        Regex("""\bsk-[A-Za-z0-9_\-]{16,}"""),
        Regex("""\bAIza[0-9A-Za-z_\-]{20,}"""),
        Regex("""\bAQ\.[0-9A-Za-z_\-]{20,}"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""\bxox[baprs]-[A-Za-z0-9\-]{10,}"""),
        Regex("""\bglpat-[A-Za-z0-9_\-]{16,}"""),
        Regex("""\b[0-9a-f]{32}\b"""), // bare 32-char hex: hex api keys, some session ids
    )

    /** `Authorization: Bearer …` and a bare `Bearer …`. */
    private val BEARER = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=\-]{8,}""")

    /** A credential in a query string: `?key=…`, `&token=…`, `&api_key=…`. */
    private val QUERY_SECRET = Regex(
        """(?i)([?&](?:key|api_?key|token|access_token|auth|secret|password|sig|signature)=)[^&\s"']+""",
    )

    /** A URL's whole query string, which is redacted separately from a named credential in it. */
    private val URL_QUERY = Regex("""(https?://[^\s?"']+)\?[^\s"']+""")

    /**
     * Mainland mobile numbers, with or without the country code, and with the separators people paste.
     *
     * The separators are inside the pattern rather than stripped first: a report that keeps `138-1234-5678` readable
     * would otherwise be a report with a phone number in it.
     */
    private val PHONE = Regex("""(?<!\d)(?:\+?86[\s-]?)?1[3-9]\d(?:[\s-]?\d{4}){2}(?!\d)""")

    /** Landline-ish: an area code in brackets or dashes followed by seven or eight digits. */
    private val LANDLINE = Regex("""(?<!\d)0\d{2,3}[-\s]?\d{7,8}(?!\d)""")

    private val EMAIL = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")

    /** A verification code the way Chinese apps say it: "验证码 123456" or "验证码：123456". */
    private val VERIFICATION_ZH = Regex("""(验证码|校验码|动态码)\s*[:：]?\s*\d{4,8}""")

    /** The English form: "code: 123456", "OTP 123456", "verification code 123456". */
    private val VERIFICATION_EN = Regex("""(?i)\b(code|otp|pin)\s*[:：]?\s*\d{4,8}\b""")

    /** A card number: sixteen digits in groups. */
    private val CARD = Regex("""(?<!\d)(?:\d{4}[-\s]?){3}\d{4}(?!\d)""")

    /** A JWT: three base64url segments. */
    private val JWT = Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}""")

    /**
     * Redacts [text].
     *
     * Order matters: the longest, most specific shapes go first, and the URL query rule runs before the phone rule
     * so a number inside a query string is removed with it rather than replaced twice (which would leave `***`s in
     * a URL that then reads oddly).
     */
    fun text(text: String): String {
        var out = text
        for (shape in KEY_SHAPES) out = shape.replace(out, MASK)
        out = JWT.replace(out, MASK)
        out = BEARER.replace(out, "Bearer $MASK")
        // The whole query first, then the named credential's own marker restored on top: doing it the other way
        // round lets the broad rule swallow the `key=***` the reader needs to see, and doing only the broad rule
        // loses which parameter was the credential.
        val named = mutableListOf<String>()
        out = QUERY_SECRET.replace(out) { m ->
            named += m.groupValues[1] + MASK
            "\u0000${named.size - 1}\u0000"
        }
        out = URL_QUERY.replace(out) { m -> m.groupValues[1] + "?" + MASK }
        // A placeholder that landed outside a URL (a bare `key=...` line) is restored too.
        named.forEachIndexed { i, original -> out = out.replace("\u0000$i\u0000", original) }
        out = CARD.replace(out, MASK)
        out = EMAIL.replace(out, MASK)
        out = VERIFICATION_ZH.replace(out) { m -> m.groupValues[1] + " " + MASK }
        out = VERIFICATION_EN.replace(out) { m -> m.groupValues[1] + " " + MASK }
        out = PHONE.replace(out, MASK)
        out = LANDLINE.replace(out, MASK)
        return out
    }

    /**
     * Whether [text] carries anything this would mask.
     *
     * Exists for the one decision a collector has to make: a chat body is excluded by default, and this lets a
     * caller assert afterwards that it did not sneak one in.
     */
    fun containsSensitive(text: String): Boolean = text(text) != text
}
