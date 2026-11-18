package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.LlmError
import java.util.HashSet

/**
 * Small strict RFC 8259 validator for tool-call arguments and whole protocol documents (SSE data
 * payloads, non-stream response bodies).
 *
 * org.json is lenient (single quotes, unquoted keys, comments, trailing commas, duplicate keys), so
 * strict inputs are validated here before they reach it. The parser builds no value tree: it scans
 * once and stops at the first violation. It only uses plain String/Char operations, so it behaves
 * identically on the JVM and on Android's org.json.
 */
internal object StrictJson {

    /** Requires [text] to hold exactly one complete JSON value; duplicate keys are rejected. */
    fun requireDocument(text: String, what: String, redact: (String) -> String = { it }) {
        Parser(text, what, redact).parseDocument(objectRoot = false)
    }

    /** Requires [text] to hold exactly one complete JSON object; duplicate keys are rejected. */
    fun requireObject(text: String, what: String, redact: (String) -> String = { it }) {
        Parser(text, what, redact).parseDocument(objectRoot = true)
    }

    private const val MAX_DEPTH = 128
    private const val END = '\u0000'

    private class Parser(
        private val text: String,
        private val what: String,
        /** Applied before any quoted diagnostic is shortened, so a key is gone before its tail. */
        private val redact: (String) -> String,
    ) {
        private var index = 0

        fun parseDocument(objectRoot: Boolean) {
            skipWhitespace()
            if (atEnd()) fail("empty input")
            if (objectRoot && peek() != '{') fail("must be a JSON object")
            parseValue(0)
            skipWhitespace()
            if (index != text.length) fail("trailing data after the JSON value")
        }

        private fun parseValue(depth: Int) {
            if (depth > MAX_DEPTH) fail("nesting is too deep")
            skipWhitespace()
            if (atEnd()) fail("unexpected end of input")
            when (peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true")
                'f' -> parseLiteral("false")
                'n' -> parseLiteral("null")
                '-', in '0'..'9' -> parseNumber()
                else -> fail("unexpected character '${peek()}'")
            }
        }

        private fun parseObject(depth: Int) {
            expect('{')
            skipWhitespace()
            if (peek() == '}') {
                index++
                return
            }
            val keys = HashSet<String>()
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("object keys must be double-quoted strings")
                val key = parseString()
                if (!keys.add(key)) fail("duplicate object key \"${redact(key).take(40)}\"")
                skipWhitespace()
                expect(':')
                parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return
                    }
                    else -> fail("expected ',' or '}' after an object member")
                }
            }
        }

        private fun parseArray(depth: Int) {
            expect('[')
            skipWhitespace()
            if (peek() == ']') {
                index++
                return
            }
            while (true) {
                parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return
                    }
                    else -> fail("expected ',' or ']' after an array element")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val value = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                val c = text[index++]
                when {
                    c == '"' -> return value.toString()
                    c == '\\' -> {
                        if (atEnd()) fail("unterminated escape sequence")
                        when (val escaped = text[index++]) {
                            '"' -> value.append('"')
                            '\\' -> value.append('\\')
                            '/' -> value.append('/')
                            'b' -> value.append('\b')
                            'f' -> value.append('\u000C')
                            'n' -> value.append('\n')
                            'r' -> value.append('\r')
                            't' -> value.append('\t')
                            'u' -> {
                                var code = 0
                                repeat(4) {
                                    if (atEnd()) fail("truncated \\u escape")
                                    val digit = hexValue(text[index++])
                                    if (digit < 0) fail("invalid \\u escape")
                                    code = code * 16 + digit
                                }
                                value.append(code.toChar())
                            }
                            else -> fail("invalid escape sequence '\\$escaped'")
                        }
                    }
                    c < ' ' -> fail("unescaped control character in a string")
                    else -> value.append(c)
                }
            }
        }

        private fun parseNumber() {
            if (peek() == '-') index++
            val first = peek()
            if (first == '0') {
                index++
            } else if (first in '1'..'9') {
                index++
                while (peek() in '0'..'9') index++
            } else {
                fail("invalid number")
            }
            if (peek() == '.') {
                index++
                if (peek() !in '0'..'9') fail("invalid number: a digit must follow '.'")
                while (peek() in '0'..'9') index++
            }
            if (peek() == 'e' || peek() == 'E') {
                index++
                if (peek() == '+' || peek() == '-') index++
                if (peek() !in '0'..'9') fail("invalid number: a digit must follow the exponent")
                while (peek() in '0'..'9') index++
            }
        }

        private fun parseLiteral(word: String) {
            if (!text.startsWith(word, index)) fail("invalid literal")
            index += word.length
        }

        private fun expect(expected: Char) {
            if (peek() != expected) fail("expected '$expected'")
            index++
        }

        private fun skipWhitespace() {
            while (!atEnd()) {
                when (text[index]) {
                    ' ', '\t', '\n', '\r' -> index++
                    else -> return
                }
            }
        }

        private fun peek(): Char = if (atEnd()) END else text[index]

        private fun atEnd(): Boolean = index >= text.length

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun fail(message: String): Nothing = throw LlmError.Malformed("$what: $message")
    }
}
