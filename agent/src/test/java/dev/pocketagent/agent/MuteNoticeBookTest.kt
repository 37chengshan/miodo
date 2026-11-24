package dev.pocketagent.agent

import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2 (tt 2026-11-23): a mute failure is told to the owner **once for the whole app**, not once per app.
 *
 * The vivo run posted the sentence under every task, and the first port (once per app) still posted it once for
 * every app the channel failed on. What the owner asked is whether muting works on this phone at all, and that
 * answer does not change between apps.
 */
class MuteNoticeBookTest {

    private fun book(store: MemoryKeyValueStore = MemoryKeyValueStore()) = MuteNoticeBook(store)

    @Test
    fun theFirstFailureIsWorthASentenceAndEveryLaterOneIsNot() {
        val b = book()
        assertTrue("the first time is news", b.firstTime())
        assertFalse("the second task is not", b.firstTime())
        assertFalse("and not the third", b.firstTime())
    }

    @Test
    fun aSecondAppDoesNotGetItsOwnSentence() {
        // The point of H2: the book has no per-package state at all, so nothing about a second app can make it
        // answer true again. Two runs in a row, in the order a person would open apps.
        val b = book()
        assertTrue(b.firstTime())
        assertFalse("another app's failure is not news", b.firstTime())
    }

    @Test
    fun onceMeansOnceAcrossRestarts() {
        // "Once" that resets with the process would say it again on the next launch.
        val store = MemoryKeyValueStore()
        assertTrue(book(store).firstTime())
        assertFalse("a fresh instance reads the same record", book(store).firstTime())
        assertTrue("and the flag is what it read", book(store).told())
    }

    @Test
    fun aStoreThatCannotWriteDoesNotTurnIntoRepeats() {
        // Fail closed: saying nothing is better than the every-task promise the book exists to end, and the device
        // log still has the attempt.
        val unwritable = object : KeyValueStore {
            override fun get(key: String): String? = null
            override fun put(key: String, value: String): Boolean = false
            override fun putAll(values: Map<String, String>): Boolean = false
            override fun remove(key: String): Boolean = false
            override fun clear(): Boolean = false
        }
        val b = MuteNoticeBook(unwritable)
        assertFalse("nothing was recorded, so nothing is claimed", b.firstTime())
        assertFalse(b.firstTime())
    }

    @Test
    fun forgettingMakesTheNextFailureNewsAgain() {
        val b = book()
        assertTrue(b.firstTime())
        b.forget()
        assertFalse("not told, so it is news", b.told())
        assertTrue("after a re-pair the owner is told again", b.firstTime())
    }
}
