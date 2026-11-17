package dev.pocketagent.llm.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The redaction primitive: a secret is replaced everywhere — plain, JSON-escaped, or cut in half —
 * because the goal is that no fragment of a key survives in an outward diagnostic. (Redacting by
 * truncating would do the opposite: keep a prefix and drop the rest.)
 */
class RedactionTest {

    private val key = "sk-test-0123456789abcdef"

    @Test
    fun aPlainOccurrenceIsReplaced() {
        val text = "invalid key $key for x-api-key: $key"
        val redacted = redactSecret(text, key)
        assertFalse(redacted.contains(key))
        assertTrue(redacted.contains(REDACTED))
        assertEquals("invalid key *** for x-api-key: ***", redacted)
    }

    @Test
    fun jsonEscapedBackslashesAndSlashesAreReplaced() {
        val backslashKey = "sk-test\\with\\backslash"
        val json = """{"error":"echo \\sk-test\\with\\backslash\\ here"}"""
        assertFalse(redactSecret(json, backslashKey).contains("with\\backslash"))

        val slashKey = "sk-test/with/slashes"
        val escaped = """{"error":"echo sk-test\/with\/slashes"}"""
        val redacted = redactSecret(escaped, slashKey)
        assertFalse(redacted.contains("with\\/slashes"))
        assertTrue(redacted.contains(REDACTED))
    }

    @Test
    fun aKeyCutInHalfIsReplacedAsPrefix() {
        val body = "prefix " + key.substring(0, 10)
        val redacted = redactSecret(body, key)
        assertFalse("a 10-char prefix is still recoverable", redacted.contains(key.substring(0, 6)))
        assertEquals("prefix ***", redacted)
    }

    @Test
    fun aShortTailIsLeftAlone() {
        // Five characters are not enough to be a key fragment; redacting them would eat innocent text.
        val body = "abcde"
        assertEquals(body, redactSecret(body, key))
    }

    @Test
    fun aWhitespaceOrEmptySecretChangesNothing() {
        assertEquals("text", redactSecret("text", null))
        assertEquals("text", redactSecret("text", ""))
    }

    @Test
    fun redactionIsIdempotent() {
        val text = "leak $key and ${key.substring(0, 8)}"
        val once = redactSecret(text, key)
        assertEquals(once, redactSecret(once, key))
    }

    @Test
    fun aFullEchoAndItsTruncatedTailAreBothGone() {
        val text = "full $key then tail ${key.substring(0, 12)}"
        val redacted = redactSecret(text, key)
        assertEquals("full *** then tail ***", redacted)
    }
}
