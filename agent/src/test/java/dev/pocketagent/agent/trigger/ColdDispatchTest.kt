package dev.pocketagent.agent.trigger

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * D2's cold hand-off, without a device: the file round trip, the one-shot take, a corrupt file reading empty, the
 * drain starting each entry through its own window key, the stale entry reported as needing the person (never run),
 * and the cold host recording the entry before it starts the run service.
 */
@RunWith(RobolectricTestRunner::class)
class ColdDispatchTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val file: File get() = File(context.filesDir, ColdDispatch.FILE_NAME)

    @Before fun clearFile() {
        file.delete()
        ColdDispatch.take(context)
    }

    private fun entry(enqueuedAtMs: Long = System.currentTimeMillis()) =
        ColdDispatchEntry("打开设置看看版本", "win-1", checkGoal = null, targetPkg = "com.android.settings",
            enqueuedAtMs = enqueuedAtMs)

    private class FakeHost : TriggerHost {
        val started = mutableListOf<String>()
        override fun isIdle(): Boolean = true
        override fun startScheduled(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?): Boolean {
            started += windowKey
            return true
        }
        override fun deliverReminder(text: String, windowKey: String) = Unit
    }

    @Test fun anEntryRoundTripsAndIsTakenOnce() {
        assertTrue(ColdDispatch.append(context, entry()))
        assertEquals(1, ColdDispatch.peek(context).size)
        val taken = ColdDispatch.take(context)
        assertEquals(listOf("win-1"), taken.map { it.windowKey })
        assertEquals("com.android.settings", taken.single().targetPkg)
        assertTrue(ColdDispatch.peek(context).isEmpty())
    }

    @Test fun aCorruptFileReadsAsEmpty() {
        file.writeText("{not an array")
        assertTrue(ColdDispatch.peek(context).isEmpty())
        assertTrue(ColdDispatch.append(context, entry()))
        assertEquals(1, ColdDispatch.peek(context).size)
    }

    @Test fun drainStartsFreshEntriesOnTheHostWithTheirOwnWindow() {
        assertTrue(ColdDispatch.append(context, entry()))
        val host = FakeHost()
        ColdDispatch.drain(context, host)
        assertEquals(listOf("win-1"), host.started)
        assertTrue(ColdDispatch.peek(context).isEmpty())
    }

    @Test fun aStaleEntryIsReportedAndNeverStarted() {
        assertTrue(ColdDispatch.append(context, entry(enqueuedAtMs = 1_000)))
        val host = FakeHost()
        val unstarted = mutableListOf<Pair<ColdDispatchEntry, String>>()
        ColdDispatch.drain(context, host, nowMs = 1_000 + ColdDispatch.STALE_MS + 1) { entry, reason ->
            unstarted += entry to reason
        }
        assertTrue(host.started.isEmpty())
        assertEquals(1, unstarted.size)
        assertEquals("win-1", unstarted.single().first.windowKey)
        assertTrue(unstarted.single().second.contains("did not start"))
        assertTrue(ColdDispatch.peek(context).isEmpty())
    }

    @Test fun aRefusedHandOffIsReportedToo() {
        assertTrue(ColdDispatch.append(context, entry()))
        val refusing = object : TriggerHost {
            override fun isIdle(): Boolean = true
            override fun startScheduled(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?) =
                false
            override fun deliverReminder(text: String, windowKey: String) = Unit
        }
        val unstarted = mutableListOf<String>()
        ColdDispatch.drain(context, refusing, nowMs = System.currentTimeMillis()) { _, reason -> unstarted += reason }
        assertEquals(1, unstarted.size)
        assertTrue(unstarted.single().contains("refused"))
    }

    @Test fun theColdHostRecordsBeforeItStartsTheService() {
        var serviceStarts = 0
        val host = ColdTriggerHost(context) { serviceStarts++; true }
        assertTrue(host.isIdle())
        assertTrue(host.startScheduled("goal", "win-cold", "check", "com.tencent.mm"))
        assertEquals(1, serviceStarts)
        val recorded = ColdDispatch.peek(context).single()
        assertEquals("win-cold", recorded.windowKey)
        assertEquals("com.tencent.mm", recorded.targetPkg)
        assertEquals("check", recorded.checkGoal)
    }

    @Test fun aRejectedServiceStartDoesNotBecomeALaterSurpriseRun() {
        val host = ColdTriggerHost(context) { false }
        assertEquals(false, host.startScheduled("goal", "rejected", null, null))
        assertTrue(ColdDispatch.peek(context).isEmpty())
    }

    @Test fun duplicateWakeupsDoNotEnqueueTheSameWindowTwice() {
        assertTrue(ColdDispatch.append(context, entry()))
        assertTrue(ColdDispatch.append(context, entry()))
        val host = FakeHost()
        ColdDispatch.drain(context, host)
        assertEquals(listOf("win-1"), host.started)
    }
}
