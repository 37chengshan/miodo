package dev.pocketagent.agent

import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2 / VIVO-BUGS C2 (tt 2026-11-28): a mute failure is told to the owner **once per app**, not once per task and
 * not once for the whole install.
 *
 * The vivo run posted the sentence under every task. The previous ports went per-install, then per-app without
 * persistence; this one is per app and persists across task boundaries and process restarts.
 */
class MuteNoticeBookTest {

    private fun book(store: MemoryKeyValueStore = MemoryKeyValueStore()) = MuteNoticeBook(store)

    @Test
    fun theFirstFailureForAnAppIsNewsAndTheSecondIsNot() {
        val b = book()
        assertTrue("the first time is news", b.firstTime("com.tencent.mm"))
        assertFalse("the second task is not", b.firstTime("com.tencent.mm"))
        assertFalse("and not the third", b.firstTime("com.tencent.mm"))
    }

    @Test
    fun aSecondAppGetsItsOwnSentence() {
        // The point of the 11-28 decision: each app has its own one sentence; one app's failure does not silence
        // another app's first failure.
        val b = book()
        assertTrue(b.firstTime("com.tencent.mm"))
        assertFalse(b.firstTime("com.tencent.mm"))
        assertTrue("another app's first failure is its own fact", b.firstTime("com.xingin.xhs"))
        assertFalse(b.firstTime("com.xingin.xhs"))
    }

    @Test
    fun onceMeansOncePerAppAcrossRestarts() {
        val store = MemoryKeyValueStore()
        assertTrue(book(store).firstTime("com.tencent.mm"))
        assertFalse("a fresh instance reads the same per-app record", book(store).firstTime("com.tencent.mm"))
        assertTrue("an app that has not failed yet is still news", book(store).firstTime("com.xingin.xhs"))
    }

    @Test
    fun theRecordIsOneVisibleKeyPerApp() {
        val store = MemoryKeyValueStore()
        book(store).firstTime("com.tencent.mm")
        assertNotNull(store.get("${MuteNoticeBook.KEY}:com.tencent.mm"))
        assertNull("no global key is used", store.get(MuteNoticeBook.KEY))
        assertNull("another app has no record", store.get("${MuteNoticeBook.KEY}:com.xingin.xhs"))
    }

    @Test
    fun aStoreThatCannotWriteDoesNotTurnIntoRepeats() {
        // Fail closed per app: saying nothing is better than the every-task promise the book exists to end, and the
        // device log still has the attempt.
        val unwritable = object : KeyValueStore {
            override fun get(key: String): String? = null
            override fun put(key: String, value: String): Boolean = false
            override fun putAll(values: Map<String, String>): Boolean = false
            override fun remove(key: String): Boolean = false
            override fun clear(): Boolean = false
        }
        val b = MuteNoticeBook(unwritable)
        assertFalse("nothing was recorded, so nothing is claimed", b.firstTime("com.tencent.mm"))
        assertFalse(b.firstTime("com.tencent.mm"))
        assertFalse(b.firstTime("com.xingin.xhs"))
    }

    @Test
    fun forgettingOneAppLeadsTheOtherAppAlone() {
        val b = book()
        assertTrue(b.firstTime("com.tencent.mm"))
        assertTrue(b.firstTime("com.xingin.xhs"))
        b.forget("com.tencent.mm")
        assertFalse("only the named app is forgotten", b.told("com.tencent.mm"))
        assertTrue("the other app keeps its record", b.told("com.xingin.xhs"))
        assertTrue("after a re-pair the owner is told again", b.firstTime("com.tencent.mm"))
        assertFalse("the other app still does not repeat", b.firstTime("com.xingin.xhs"))
    }
}
