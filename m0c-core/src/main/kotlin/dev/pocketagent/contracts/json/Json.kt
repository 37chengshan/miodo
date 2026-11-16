package dev.pocketagent.contracts.json

/**
 * Minimal immutable JSON tree. The execution contract must not depend on a JSON
 * library: this module is pure JVM and will be reused by :contracts, so it keeps
 * its own small, strict parser/writer.
 */
sealed interface JsonValue {
    data class JsonObject(val fields: Map<String, JsonValue>) : JsonValue

    data class JsonArray(val items: List<JsonValue>) : JsonValue

    data class JsonString(val value: String) : JsonValue

    data class JsonNumber(val value: Double) : JsonValue

    data class JsonBoolean(val value: Boolean) : JsonValue

    data object JsonNull : JsonValue
}

operator fun JsonValue.get(key: String): JsonValue? = (this as? JsonValue.JsonObject)?.fields?.get(key)

fun JsonValue.asString(): String =
    (this as? JsonValue.JsonString)?.value ?: throw JsonTypeException("expected string, got $this")

fun JsonValue.asInt(): Int =
    (this as? JsonValue.JsonNumber)?.value?.toInt() ?: throw JsonTypeException("expected number, got $this")

fun JsonValue.asLong(): Long =
    (this as? JsonValue.JsonNumber)?.value?.toLong() ?: throw JsonTypeException("expected number, got $this")

fun JsonValue.asBoolean(): Boolean =
    (this as? JsonValue.JsonBoolean)?.value ?: throw JsonTypeException("expected boolean, got $this")

fun JsonValue.asArray(): List<JsonValue> =
    (this as? JsonValue.JsonArray)?.items ?: throw JsonTypeException("expected array, got $this")

fun JsonValue.asObject(): Map<String, JsonValue> =
    (this as? JsonValue.JsonObject)?.fields ?: throw JsonTypeException("expected object, got $this")

fun JsonValue.stringOrNull(key: String): String? =
    (this[key] as? JsonValue.JsonString)?.value

fun JsonValue.intOrNull(key: String): Int? =
    (this[key] as? JsonValue.JsonNumber)?.value?.toInt()

fun JsonValue.longOrNull(key: String): Long? =
    (this[key] as? JsonValue.JsonNumber)?.value?.toLong()

fun JsonValue.arrayOrEmpty(key: String): List<JsonValue> =
    (this[key] as? JsonValue.JsonArray)?.items ?: emptyList()

fun JsonValue.objectOrEmpty(key: String): Map<String, JsonValue> =
    (this[key] as? JsonValue.JsonObject)?.fields ?: emptyMap()

fun jsonObject(vararg fields: Pair<String, JsonValue>): JsonValue.JsonObject =
    JsonValue.JsonObject(linkedMapOf(*fields))

fun jsonArray(items: Iterable<JsonValue>): JsonValue.JsonArray = JsonValue.JsonArray(items.toList())

fun jsonStrings(items: Iterable<String>): JsonValue.JsonArray = jsonArray(items.map { JsonValue.JsonString(it) })

class JsonParseException(message: String) : RuntimeException(message)

class JsonTypeException(message: String) : RuntimeException(message)

/**
 * Strict RFC 8259 subset: objects, arrays, strings with escapes, numbers,
 * booleans and null. Trailing commas, comments and duplicate detection are not
 * supported; duplicate keys keep the last value.
 */
object Json {
    fun parse(text: String): JsonValue {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd) parser.fail("trailing data at offset ${parser.offset}")
        return value
    }

    fun stringify(value: JsonValue): String = buildString { write(value, this) }

    /** Decodes [text], returning null instead of throwing on malformed input. */
    fun parseOrNull(text: String): JsonValue? = runCatching { parse(text) }.getOrNull()

    private fun write(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonValue.JsonObject -> {
                out.append('{')
                var first = true
                for ((key, child) in value.fields) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    write(child, out)
                }
                out.append('}')
            }

            is JsonValue.JsonArray -> {
                out.append('[')
                value.items.forEachIndexed { index, child ->
                    if (index > 0) out.append(',')
                    write(child, out)
                }
                out.append(']')
            }

            is JsonValue.JsonString -> writeString(value.value, out)
            is JsonValue.JsonNumber -> out.append(formatNumber(value.value))
            is JsonValue.JsonBoolean -> out.append(if (value.value) "true" else "false")
            JsonValue.JsonNull -> out.append("null")
        }
    }

    private fun formatNumber(value: Double): String {
        require(value.isFinite()) { "cannot encode non-finite number $value" }
        val asLong = value.toLong()
        return if (asLong.toDouble() == value) asLong.toString() else value.toString()
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (char.code < 0x20) {
                    out.append("\\u")
                    out.append(char.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(char)
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        var offset = 0
            private set

        val atEnd: Boolean
            get() = offset >= text.length

        fun fail(message: String): Nothing = throw JsonParseException("$message in JSON input")

        fun skipWhitespace() {
            while (!atEnd && text[offset].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) {
                offset++
            }
        }

        fun parseValue(): JsonValue {
            if (atEnd) fail("unexpected end of input")
            return when (text[offset]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.JsonString(parseString())
                't' -> parseLiteral("true", JsonValue.JsonBoolean(true))
                'f' -> parseLiteral("false", JsonValue.JsonBoolean(false))
                'n' -> parseLiteral("null", JsonValue.JsonNull)
                else -> parseNumber()
            }
        }

        private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
            if (!text.startsWith(literal, offset)) fail("expected $literal at offset $offset")
            offset += literal.length
            return value
        }

        private fun parseObject(): JsonValue.JsonObject {
            offset++ // {
            skipWhitespace()
            val fields = linkedMapOf<String, JsonValue>()
            if (!atEnd && text[offset] == '}') {
                offset++
                return JsonValue.JsonObject(fields)
            }
            while (true) {
                skipWhitespace()
                if (atEnd || text[offset] != '"') fail("expected object key at offset $offset")
                val key = parseString()
                skipWhitespace()
                if (atEnd || text[offset] != ':') fail("expected ':' at offset $offset")
                offset++
                skipWhitespace()
                fields[key] = parseValue()
                skipWhitespace()
                if (atEnd) fail("unterminated object")
                when (text[offset]) {
                    ',' -> offset++
                    '}' -> {
                        offset++
                        return JsonValue.JsonObject(fields)
                    }

                    else -> fail("expected ',' or '}' at offset $offset")
                }
            }
        }

        private fun parseArray(): JsonValue.JsonArray {
            offset++ // [
            skipWhitespace()
            val items = mutableListOf<JsonValue>()
            if (!atEnd && text[offset] == ']') {
                offset++
                return JsonValue.JsonArray(items)
            }
            while (true) {
                skipWhitespace()
                items += parseValue()
                skipWhitespace()
                if (atEnd) fail("unterminated array")
                when (text[offset]) {
                    ',' -> offset++
                    ']' -> {
                        offset++
                        return JsonValue.JsonArray(items)
                    }

                    else -> fail("expected ',' or ']' at offset $offset")
                }
            }
        }

        private fun parseString(): String {
            offset++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd) fail("unterminated string")
                val char = text[offset++]
                when {
                    char == '"' -> return out.toString()
                    char == '\\' -> {
                        if (atEnd) fail("unterminated escape")
                        when (val escape = text[offset++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (offset + 4 > text.length) fail("short unicode escape")
                                val hex = text.substring(offset, offset + 4)
                                offset += 4
                                val code = hex.toIntOrNull(16) ?: fail("bad unicode escape $hex")
                                out.append(code.toChar())
                            }

                            else -> fail("bad escape \\$escape")
                        }
                    }

                    char.code < 0x20 -> fail("raw control character in string")
                    else -> out.append(char)
                }
            }
        }

        private fun parseNumber(): JsonValue.JsonNumber {
            val start = offset
            if (!atEnd && text[offset] == '-') offset++
            while (!atEnd && text[offset].isDigit()) offset++
            if (!atEnd && text[offset] == '.') {
                offset++
                while (!atEnd && text[offset].isDigit()) offset++
            }
            if (!atEnd && (text[offset] == 'e' || text[offset] == 'E')) {
                offset++
                if (!atEnd && (text[offset] == '+' || text[offset] == '-')) offset++
                while (!atEnd && text[offset].isDigit()) offset++
            }
            val raw = text.substring(start, offset)
            val number = raw.toDoubleOrNull() ?: fail("bad number '$raw'")
            return JsonValue.JsonNumber(number)
        }
    }
}
