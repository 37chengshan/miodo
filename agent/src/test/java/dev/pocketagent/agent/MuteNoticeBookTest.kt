package dev.pocketagent.agent

import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G4 (tt 2026-11-23): a mute failure is told to the owner **once per app**, not on every task.
 *
 * The vivo run posted "暂时没法把「微信」静音，它可能会出声" under every task that touched WeChat, because the device
 * layer's read failed each time. The sentence is about the app's plumbing rather than anything the owner did, so it
 * is worth saying when it is new and is noise afterwards — and the device log keeps every attempt either way.
 */
class MuteNoticeBookTest {

    private fun book(store: MemoryKeyValueStore = MemoryKeyValueStore()) = MuteNoticeBook(store)

    @Test
    fun theFirstFailureForAnAppIsWorthASentenceAndTheSecondIsNot() {
        val b = book()
        assertTrue("the first time is news", b.firstTime("com.tencent.mm"))
        assertFalse("the second task is not", b.firstTime("com.tencent.mm"))
        assertFalse("and not the third either", b.firstTime("com.tencent.mm"))
    }

    @Test
    fun eachAppIsItsOwnFirstTime() {
        val b = book()
        assertTrue(b.firstTime("com.tencent.mm"))
        assertTrue("a different app has not been reported", b.firstTime("com.taobao.taobao"))
        assertEquals(setOf("com.tencent.mm", "com.taobao.taobao"), b.reported())
    }

    @Test
    fun onceMeansOnceAcrossRestarts() {
        // "Once" that resets with the process would say it again on the next launch, which is the noise tt asked
        // to remove. The store is the memory that survives.
        val store = MemoryKeyValueStore()
        assertTrue(book(store).firstTime("com.tencent.mm"))
        assertFalse("a fresh instance reads the same record", book(store).firstTime("com.tencent.mm"))
    }

    @Test
    fun aStoreThatCannotWriteDoesNotTurnIntoRepeats() {
        // An unwritable store must fail closed: saying nothing is better than the every-task promise the book
        // exists to end, and the device log still has the attempt.
        val unwritable = object : dev.pocketagent.secrets.KeyValueStore {
            override fun get(key: String): String? = null
            override fun put(key: String, value: String): Boolean = false
            override fun putAll(values: Map<String, String>): Boolean = false
            override fun remove(key: String): Boolean = false
            override fun clear(): Boolean = false
        }
        val b = MuteNoticeBook(unwritable)
        assertFalse("nothing was recorded, so nothing is claimed", b.firstTime("com.tencent.mm"))
        assertFalse(b.firstTime("com.tencent.mm"))
    }

    @Test
    fun aBlankPackageIsNeverReported() {
        assertFalse(book().firstTime(""))
        assertTrue(book().reported().isEmpty())
    }

    @Test
    fun forgettingAnAppMakesItsNextFailureNewsAgain() {
        val b = book()
        assertTrue(b.firstTime("com.tencent.mm"))
        b.forget("com.tencent.mm")
        assertTrue("after a re-pair the owner is told again", b.firstTime("com.tencent.mm"))
    }
}
