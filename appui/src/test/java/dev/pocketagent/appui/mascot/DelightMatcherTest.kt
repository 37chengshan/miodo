package dev.pocketagent.appui.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * M13a: the cat answers the whole sentence, not a word inside it.
 *
 * The rule exists because of the other sentence in this file: 我家的喵很可爱 is the owner talking *about* their cat.
 * A contains-matcher would make the cat answer that, and then every mention of a cat anywhere becomes an
 * interruption — which is how a delight becomes a nuisance.
 */
class DelightMatcherTest {

    @Test
    fun wholeSentenceOnly() {
        // The three the spec names, each as a whole sentence.
        assertEquals(DelightMatch.Meow, DelightMatcher.match("喵"))
        assertEquals(DelightMatch.Meow, DelightMatcher.match("Meow!"))
        assertNull("a sentence that mentions a cat is not the cat being addressed", DelightMatcher.match("我家的喵很可爱"))
        assertNull("and neither is a sentence that starts with it", DelightMatcher.match("喵，你帮我看下设置"))

        // Punctuation and whitespace around the sentence are not part of it.
        assertEquals(DelightMatch.Meow, DelightMatcher.match("  喵～ "))
        assertEquals(DelightMatch.CatQuestion, DelightMatcher.match("你是猫吗？"))
        assertEquals(DelightMatch.CatQuestion, DelightMatcher.match("Are you a cat?"))
        assertNull("the question must be the whole sentence", DelightMatcher.match("你是猫吗我在想"))
        assertEquals(DelightMatch.HighFive, DelightMatcher.match("击掌！"))
        assertEquals(DelightMatch.HighFive, DelightMatcher.match("High five"))
        assertEquals(DelightMatch.Goodnight, DelightMatcher.match("晚安"))
        assertEquals(DelightMatch.Goodnight, DelightMatcher.match("Goodnight!"))
        assertEquals(DelightMatch.Goodnight, DelightMatcher.match("gn"))

        // Case folding, and the pre-existing jokes that the chat path already had.
        assertEquals(DelightMatch.Meow, DelightMatcher.match("MEOW"))
        assertEquals(DelightMatch.Meow, DelightMatcher.match("喵喵"))
        assertEquals(DelightMatch.HeadPat, DelightMatcher.match("摸摸头"))
        assertEquals(DelightMatch.HeadPat, DelightMatcher.match("headpat"))

        // Ordinary messages.
        assertNull(DelightMatcher.match(""))
        assertNull(DelightMatcher.match("   "))
        assertNull(DelightMatcher.match("帮我打开设置"))
        assertNull(DelightMatcher.match("晚安，帮我把闹钟定到七点"))
    }
}
