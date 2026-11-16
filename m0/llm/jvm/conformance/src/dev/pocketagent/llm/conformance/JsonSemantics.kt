package dev.pocketagent.llm.conformance

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal

/**
 * Semantic JSON comparison used by the shape checks: key order is ignored, arrays are ordered,
 * numbers compare by value (1 == 1.0), JSONObject.NULL == absent-where-allowed == Java null.
 */
internal object JsonSemantics {

    /** True when both texts parse and describe the same JSON value. Throws if either is not JSON. */
    fun equal(expectedJson: String, actualJson: String): Boolean =
        same(parse(expectedJson), parse(actualJson))

    fun parse(text: String): Any? = try {
        JSONTokener(text).nextValue()
    } catch (e: JSONException) {
        throw IllegalArgumentException("not valid JSON: ${abbreviate(text)}", e)
    }

    fun same(expected: Any?, actual: Any?): Boolean {
        val left = unwrap(expected)
        val right = unwrap(actual)
        return when {
            left == null || right == null -> left == null && right == null
            left is JSONObject && right is JSONObject -> {
                val leftKeys = left.keySet()
                leftKeys == right.keySet() && leftKeys.all { key -> same(left.opt(key), right.opt(key)) }
            }
            left is JSONArray && right is JSONArray ->
                left.length() == right.length() && (0 until left.length()).all { index ->
                    same(left.opt(index), right.opt(index))
                }
            left is Number && right is Number ->
                BigDecimal(left.toString()).compareTo(BigDecimal(right.toString())) == 0
            else -> left == right
        }
    }

    /** Returns a human-readable first difference between two JSON values, or null when equal. */
    fun difference(expected: Any?, actual: Any?, path: String = "$"): String? {
        val left = unwrap(expected)
        val right = unwrap(actual)
        if (left == null || right == null) {
            return if (left == null && right == null) null
            else "$path: expected ${render(left)}, was ${render(right)}"
        }
        if (left is JSONObject && right is JSONObject) {
            val missing = left.keySet() - right.keySet()
            if (missing.isNotEmpty()) return "$path: missing key(s) $missing"
            val unexpected = right.keySet() - left.keySet()
            if (unexpected.isNotEmpty()) return "$path: unexpected key(s) $unexpected"
            for (key in left.keySet()) {
                difference(left.opt(key), right.opt(key), "$path.$key")?.let { return it }
            }
            return null
        }
        if (left is JSONArray && right is JSONArray) {
            if (left.length() != right.length()) {
                return "$path: expected ${left.length()} element(s), was ${right.length()}"
            }
            for (index in 0 until left.length()) {
                difference(left.opt(index), right.opt(index), "$path[$index]")?.let { return it }
            }
            return null
        }
        if (left is Number && right is Number) {
            return if (BigDecimal(left.toString()).compareTo(BigDecimal(right.toString())) == 0) null
            else "$path: expected $left, was $right"
        }
        return if (left == right) null else "$path: expected ${render(left)}, was ${render(right)}"
    }

    private fun unwrap(value: Any?): Any? = if (value === JSONObject.NULL) null else value

    private fun render(value: Any?): String = when (value) {
        null -> "null"
        is String -> "'${abbreviate(value)}'"
        else -> abbreviate(value.toString())
    }
}
