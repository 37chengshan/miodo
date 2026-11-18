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

    /**
     * OCR-F3 repro: the same key spelled with `\uXXXX` escapes (mixed with literal characters)
     * decodes to the key, so no textual replacement can be proven complete. The diagnostic is then
     * dropped entirely rather than shipped.
     */
    @Test
    fun aUnicodeEscapedEchoIsOmittedEntirely() {
        val key = "sk-test-123456789"
        val escaped = """["\u0073k-test-123456789"]"""
        val redacted = redactSecret(escaped, key)
        assertEquals("the whole diagnostic is dropped", OMITTED_BODY, redacted)
        assertFalse(redacted.contains("123456789"))
    }

    @Test
    fun aMixedLiteralAndEscapedEchoIsOmitted() {
        val key = "sk-test-123456789"
        val mixed = """failed for \u0073k-test-\u0031\u0032\u0033456789 (x-api-key)"""
        assertEquals(OMITTED_BODY, redactSecret(mixed, key))
    }

    @Test
    fun anEscapeFreeDiagnosticIsKept() {
        // Nothing to hide: the omission must not fire on ordinary text.
        val text = "invalid model 'gpt-4o-mini' for this base URL"
        assertEquals(text, redactSecret(text, "sk-test-123456789"))
    }

    @Test
    fun anUnrelatedEscapeDoesNotTriggerOmission() {
        val text = """the word \u4e2d is Chinese"""
        assertEquals(text, redactSecret(text, "sk-test-123456789"))
    }
}
