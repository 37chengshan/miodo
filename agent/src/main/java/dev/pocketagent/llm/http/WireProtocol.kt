package dev.pocketagent.llm.http

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Turn
import okhttp3.Request

/** The part of one provider protocol a single probe request needs (no reply parsing). */
interface WireRequestSpec {
    /** Path relative to the configured base URL, e.g. `v1/messages`. */
    fun endpointPath(model: String): String

    /** Protocol headers. The API key header exists only here; it is never logged or stored. */
    fun applyHeaders(builder: Request.Builder)

    /** The non-stream request body. */
    fun encode(request: ChatRequest): String

    /**
     * Replaces anything that must never appear in an outward message — the API key — with a marker.
     * Applied to every error text the transport or the parser produces.
     */
    fun redact(text: String): String
}

/** Marker shown where a secret was removed. Truncation is not redaction; this is substitution. */
const val REDACTED = "***"

/** A tail this long is a key prefix, not a coincidence: a capped body ends mid-secret. */
private const val MIN_PARTIAL_SECRET = 6

/** A fragment this long found anywhere is a key prefix (a truncated echo), not chance. */
private const val MIN_ANYWHERE_SECRET = 8

/**
 * What a provider body is replaced with when redaction cannot be proven complete. Losing the
 * diagnostic is always better than shipping a decodable copy of the key.
 */
const val OMITTED_BODY = "<provider body omitted>"

/**
 * Removes [secret] from [text] wherever it appears — plain, JSON-escaped (`\\`, `\/`, `\uXXXX`),
 * or as a prefix left behind when a byte cap or a display limit cut it in half. Callers redact the
 * *complete* diagnostic first and only then shorten it for display; truncating first leaves a
 * prefix that no exact match can find.
 */
fun redactSecret(text: String, secret: String?): String {
    if (secret.isNullOrEmpty() || text.isEmpty()) return text
    var out = text
    for (variant in secretVariants(secret)) {
        if (out.contains(variant)) out = out.replace(variant, REDACTED)
    }
    out = redactTruncatedTail(redactPartialAnywhere(out, secret), secret)
    // A JSON document can spell the same character as a `\uXXXX` escape, mixed freely with literal
    // ones. Replacing escapes cannot be exhaustive, so the check is: decode the escapes, and if the
    // decoded text still holds the key (or a fragment of it), the whole diagnostic is dropped.
    return if (containsAfterDecoding(out, secret)) OMITTED_BODY else out
}

/** True when [text], with every `\uXXXX` escape decoded, still holds the key or a long fragment. */
private fun containsAfterDecoding(text: String, secret: String): Boolean {
    val decoded = decodeUnicodeEscapes(text)
    if (decoded.contains(secret)) return true
    for (length in (secret.length - 1) downTo MIN_ANYWHERE_SECRET) {
        if (decoded.contains(secret.substring(0, length))) return true
    }
    return false
}

private fun decodeUnicodeEscapes(text: String): String {
    if (!text.contains("\\u")) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 5 < text.length && text[i + 1] == 'u' &&
            text.substring(i + 2, i + 6).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        ) {
            out.append(text.substring(i + 2, i + 6).toInt(16).toChar())
            i += 6
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

/** The forms a key can take in a JSON document. Longest first, so `\\` is tried before `\`. */
private fun secretVariants(secret: String): List<String> =
    listOf(secret, jsonEscape(secret, escapeSlash = false), jsonEscape(secret, escapeSlash = true))
        .distinct()
        .sortedByDescending { it.length }

private fun jsonEscape(text: String, escapeSlash: Boolean): String {
    val out = StringBuilder(text.length + 8)
    for (c in text) {
        when {
            c == '\\' -> out.append("\\\\")
            c == '"' -> out.append("\\\"")
            c == '/' && escapeSlash -> out.append("\\/")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' -> out.append("\\u%04x".format(c.code))
            else -> out.append(c)
        }
    }
    return out.toString()
}

/**
 * A truncated *echo* keeps a key prefix in the middle of the text (a server clipped its own
 * message, or a display limit cut inside the key). From 8 characters on, a match is not chance.
 */
private fun redactPartialAnywhere(text: String, secret: String): String {
    var out = text
    for (length in (secret.length - 1) downTo MIN_ANYWHERE_SECRET) {
        val prefix = secret.substring(0, length)
        if (out.contains(prefix)) out = out.replace(prefix, REDACTED)
    }
    return out
}

/**
 * A capped read can end in the middle of the key; its remaining prefix (>= 6 chars) is still
 * recoverable, so it is replaced like the whole key would be.
 */
private fun redactTruncatedTail(text: String, secret: String): String {
    val max = minOf(secret.length - 1, text.length)
    for (length in max downTo MIN_PARTIAL_SECRET) {
        if (text.endsWith(secret.substring(0, length))) return text.dropLast(length) + REDACTED
    }
    return text
}

/** A full adapter protocol: request shape plus 2xx body -> [Turn] (same Turn the OpenAI adapter returns). */
interface WireProtocol : WireRequestSpec {
    fun parse(payload: String, attempts: Int): Turn
}
