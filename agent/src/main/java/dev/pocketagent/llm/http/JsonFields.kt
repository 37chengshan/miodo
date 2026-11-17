package dev.pocketagent.llm.http

import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.okhttp.StrictJson
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict field readers shared by the non-OpenAI protocols: a present field of the wrong type is a
 * protocol violation ([LlmError.Malformed]), never a silent coercion. Missing and null are the same
 * "absent" value.
 */
internal fun stringOrNull(source: JSONObject, key: String, path: String): String? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is String -> value
        else -> throw LlmError.Malformed("$path.$key must be a string or null")
    }
}

internal fun objectOrNull(source: JSONObject, key: String, path: String): JSONObject? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is JSONObject -> value
        else -> throw LlmError.Malformed("$path.$key must be an object")
    }
}

internal fun arrayOrNull(source: JSONObject, key: String, path: String): JSONArray? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is JSONArray -> value
        else -> throw LlmError.Malformed("$path.$key must be an array")
    }
}

internal fun intOrNull(source: JSONObject, key: String, path: String): Int? {
    if (!source.has(key)) return null
    val value = source.opt(key)
    if (value === JSONObject.NULL) return null
    val number = value as? Number ?: throw LlmError.Malformed("$path.$key must be an integer")
    val asDouble = number.toDouble()
    if (!asDouble.isFinite() || asDouble != Math.floor(asDouble) ||
        asDouble < Int.MIN_VALUE.toDouble() || asDouble > Int.MAX_VALUE.toDouble()
    ) {
        throw LlmError.Malformed("$path.$key must be an integer")
    }
    return asDouble.toInt()
}

internal fun booleanOrNull(source: JSONObject, key: String, path: String): Boolean? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is Boolean -> value
        else -> throw LlmError.Malformed("$path.$key must be a boolean")
    }
}

/**
 * One tool call's arguments must be exactly one JSON object of at most 64 KiB — the same rule the
 * OpenAI adapter enforces, so a Turn means the same thing whichever provider produced it.
 */
internal fun requireToolArguments(toolCallId: String, arguments: String, redact: (String) -> String = { it }) {
    if (utf8ByteLength(arguments) > MAX_TOOL_ARGUMENT_BYTES) {
        throw LlmError.Malformed("tool call $toolCallId arguments exceed 64 KiB")
    }
    StrictJson.requireObject(arguments, "tool call $toolCallId arguments", redact)
}

/** Exact UTF-8 byte length. */
internal fun utf8ByteLength(text: CharSequence): Long {
    var bytes = 0L
    var index = 0
    while (index < text.length) {
        val c = text[index]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            Character.isHighSurrogate(c) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1]) -> {
                index++
                4
            }
            else -> 3
        }
        index++
    }
    return bytes
}

private const val MAX_TOOL_ARGUMENT_BYTES = 64L * 1024

/** `[0]`-style path element for error messages. */
internal fun at(path: String, index: Int) = "$path[$index]"

internal fun abbreviate(text: String, max: Int = 200): String =
    if (text.length <= max) text else text.take(max) + "\u2026"

/**
 * A 200 body carrying an `error` object is a protocol violation in every provider shape. The
 * provider's text is redacted *before* it is shortened: abbreviating first would keep a key prefix
 * that no exact replacement can find.
 */
internal fun rejectErrorObject(root: JSONObject, redact: (String) -> String) {
    if (root.has("error") && !root.isNull("error")) {
        throw LlmError.Malformed("error object in a 200 response: ${abbreviate(redact(root.opt("error")?.toString().orEmpty()))}")
    }
}
