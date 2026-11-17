package dev.pocketagent.llm.http

import dev.pocketagent.llm.LlmError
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

/** `[0]`-style path element for error messages. */
internal fun at(path: String, index: Int) = "$path[$index]"

internal fun abbreviate(text: String, max: Int = 200): String =
    if (text.length <= max) text else text.take(max) + "\u2026"

/** A 200 body carrying an `error` object is a protocol violation in every provider shape. */
internal fun rejectErrorObject(root: JSONObject) {
    if (root.has("error") && !root.isNull("error")) {
        throw LlmError.Malformed("error object in a 200 response: ${abbreviate(root.opt("error")?.toString().orEmpty())}")
    }
}
