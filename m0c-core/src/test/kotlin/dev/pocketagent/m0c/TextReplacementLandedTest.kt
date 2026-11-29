package dev.pocketagent.m0c

import dev.pocketagent.engine.TextLanded
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * CAP-2: an app that replaces its field still gets an honest read-back.
 *
 * The positive case is Chrome's new-tab search box: after `ACTION_SET_TEXT` the box is gone and the suggestion
 * view's rows carry the typed words. The negative cases are the ones that keep this from becoming a rubber stamp:
 * words that were already on the screen, other words that appeared, and no expected text at all.
 */
class TextReplacementLandedTest {

    private val chromeBefore = listOf(
        "Search or type web address",
        "Start voice search",
        "Navigate: Example Domain: example.com",
        "Example Domain",
        "Navigate: Facebook: m.facebook.com",
        "Facebook",
    )

    @Test
    fun aNewNodeWithTheExactWordsProvesTheWriteLanded() {
        // What Chrome shows after the write: the same top sites, plus suggestion rows whose text is the query.
        val after = chromeBefore + listOf("example.org", "example.org", "example.org domain")
        assertTrue(TextLanded.appearedAfterReplacement("example.org", chromeBefore, after))
    }

    @Test
    fun theSameWordsThatWereAlreadyThereProveNothing() {
        // The failing write: the screen is unchanged. "example.com" occurs inside a top-site description both
        // times, and that must not be read as "the write landed".
        assertFalse(TextLanded.appearedAfterReplacement("example.com", chromeBefore, chromeBefore))
        // Even an exact pre-existing occurrence ("Example Domain") is not evidence of this write.
        assertFalse(TextLanded.appearedAfterReplacement("Example Domain", chromeBefore, chromeBefore))
    }

    @Test
    fun aDifferentNewTextProvesNothing() {
        val after = chromeBefore + listOf("something else")
        assertFalse(TextLanded.appearedAfterReplacement("example.org", chromeBefore, after))
    }

    @Test
    fun aPrefixOrSuffixOfTheWordsProvesNothing() {
        // The suggestion row says "example.org domain"; the field was asked for "example.org". Exact after normal,
        // so this row alone is not an occurrence of the expected text.
        assertFalse(TextLanded.appearedAfterReplacement("example.org", chromeBefore, chromeBefore + "example.org domain"))
    }

    @Test
    fun anEmptyWishIsNeverEvidence() {
        assertFalse(TextLanded.appearedAfterReplacement("", chromeBefore, chromeBefore + ""))
        assertFalse(TextLanded.appearedAfterReplacement("   ", chromeBefore, chromeBefore + "   "))
    }

    @Test
    fun whitespaceAroundTheNewNodeStillCounts() {
        // The comparison goes through the same normalisation as the direct read-back.
        val after = chromeBefore + "  example.org  "
        assertTrue(TextLanded.appearedAfterReplacement("example.org", chromeBefore, after))
    }
}
