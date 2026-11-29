package dev.pocketagent.m0c

import dev.pocketagent.engine.TextLanded
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The read-back comparison, on its own.
 *
 * `ACTION_SET_TEXT` can return `true` and leave the field untouched, so "did it land" is answered
 * by reading the field and comparing. These are the cases the spec names plus the ones that decide
 * whether the rule is too lenient: a wrong character is not a landed write.
 */
class TextLandedTest {

    @Test
    fun anIdenticalReadBackLanded() {
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("今晚晚点回家", "今晚晚点回家"))
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("see you at 8", "see you at 8"))
    }

    @Test
    fun surroundingWhitespaceDoesNotCount() {
        // An IME commonly adds or trims a trailing space; that is not a different message.
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("报告正文", "报告正文 "))
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("报告正文", "  报告正文"))
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("报告正文", "\n报告正文\n"))
    }

    @Test
    fun anImeAddingATrailingSpaceStillLanded() {
        // The named case: the field holds what was asked for plus one space the keyboard added.
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("hello", "hello "))
    }

    @Test
    fun lineEndingsAreUnified() {
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("a\nb", "a\r\nb"))
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("a\nb", "a\rb"))
        // Trailing spaces per line are the IME's doing too.
        assertEquals(TextLanded.Verdict.Landed, TextLanded.compare("a\nb", "a \nb  "))
    }

    @Test
    fun aFieldShowingItsHintReadsAsEmpty() {
        // The platform's own flag wins: a cleared search box that renders "Search settings" is empty.
        assertEquals("", TextLanded.fieldText("Search settings", "Search settings", showingHint = true))
        assertEquals("", TextLanded.fieldText("Search or type web address", "Search or type web address", true))
        // Even without the flag, text equal to the hint is the hint.
        assertEquals("", TextLanded.fieldText("Search settings", "Search settings", showingHint = false))
        assertEquals("", TextLanded.fieldText(null, "Search settings", showingHint = false))
    }

    @Test
    fun realTextIsReturnedUnchanged() {
        assertEquals("example.com", TextLanded.fieldText("example.com", "Search or type web address", false))
        // A field's real text is never mistaken for its hint just because a hint exists.
        assertEquals("5551234", TextLanded.fieldText("5551234", "Type a name, phone number, or email", false))
    }

    @Test
    fun anEmptyReadBackDidNotLand() {
        // The failure this whole card exists for: the action said yes and the field is empty.
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("报告正文", ""))
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("报告正文", "   "))
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("报告正文", null))
    }

    @Test
    fun theOldContentDidNotLand() {
        // The other half: the field kept what was there before.
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("报告正文", "旧的正文"))
    }

    @Test
    fun aChangedCharacterDidNotLand() {
        // Autocorrect that changes the message is a mismatch: the owner approved different text.
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("meet at 8", "meet at 9"))
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("Hello", "hello"))
        // Internal whitespace is content, not padding.
        assertEquals(TextLanded.Verdict.NotLanded, TextLanded.compare("a b", "a  b"))
    }

    @Test
    fun theJournalGetsALengthAndNeverTheText() {
        assertEquals(5, TextLanded.recordedLength("hello"))
        assertEquals(-1, TextLanded.recordedLength(null))
        // A prefix or suffix of the message must not be recoverable from this number alone beyond
        // its length; the assertion is that the helper returns a count, not the content.
        val secret = "13800138000"
        assertEquals(secret.length, TextLanded.recordedLength(secret))
        assertFalse(TextLanded.recordedLength(secret).toString().contains(secret))
    }

    @Test
    fun theBooleanShortcutAgreesWithTheVerdict() {
        assertTrue(TextLanded.landed("x", "x "))
        assertFalse(TextLanded.landed("x", "y"))
    }
}
