package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * VD-1124 a15 (2): a still the helper says it does not have is not worth the rest of the deadline.
 *
 * On a virtual display that has not drawn, the helper answers `frame` with `NOFRAME` immediately and no PNG is ever
 * written. The capture used to wait out its whole deadline anyway — 2 s for the live window's first picture, 5 s for
 * the OCR pass — all of it inside the task's time. The reply is now read on the capture's own buffer, so the wait
 * ends as soon as the helper has said there is nothing.
 */
class CaptureNoFrameWaitTest {

    /** A live shell whose stdout is scripted per command: the `OK` first, then `NOFRAME` for every `frame`. */
    private class NoFrameLive(
        /** False for the "helper says nothing about the still" case. */
        private val answerFrames: Boolean = true,
    ) : AdbShell.LiveShell {
        val inbox = ArrayDeque<String>()
        var frameCommands = 0
        private var greeted = false

        override fun write(data: ByteArray, length: Int) {
            val line = String(data, 0, length).trim()
            if (line.startsWith("frame")) {
                frameCommands++
                if (answerFrames) inbox.addLast("NOFRAME\n")
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!greeted) {
                greeted = true
                val head = "NOTE display-flags flags=97737\nOK display=4 size=1080x1920 flags=97737\n"
                val bytes = head.toByteArray()
                val n = minOf(bytes.size, length)
                bytes.copyInto(buffer, offset, 0, n)
                if (n < bytes.size) inbox.addFirst(String(bytes, n, bytes.size - n))
                return n
            }
            val next = inbox.pollFirst() ?: return 0
            val bytes = next.toByteArray()
            val n = minOf(bytes.size, length)
            bytes.copyInto(buffer, offset, 0, n)
            return n
        }

        override fun close() = Unit
    }

    /** A clock the test advances on demand, so "how long did it wait" is a number rather than a stopwatch. */
    private class SteppedClock {
        var now = 1_000L
        val elapsed get() = now - 1_000L
        fun step(ms: Long) { now += ms }
    }

    private fun device(clock: SteppedClock, live: NoFrameLive): LeaseVirtualDisplayDevice {
        val session = AdbShellSession(live)
        return LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String {
                    // `stat` never finds the file; `rm` succeeds; the frame command is written to the session.
                    clock.step(40)
                    return ""
                }
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int): Unit = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 1920, 420),
            clock = { clock.now },
        )
    }

    @Test
    fun aNoFrameEndsTheWaitWithoutSpendingTheDeadline() {
        val clock = SteppedClock()
        val live = NoFrameLive()
        val subject = device(clock, live)
        val created = runBlocking { subject.create(DebugConnectionId("conn-1"), DisplaySpec(1080, 1920, 420)) }
        assertTrue("the helper created the display: $created", created is DisplayCreation.Created)
        val lease = (created as DisplayCreation.Created).lease

        val frame = runBlocking { subject.capturePreviewPng(lease, timeoutMs = 5_000L) }

        assertNull("no picture, and the helper said so", frame)
        assertTrue("it did ask", live.frameCommands >= 1)
        assertTrue(
            "the wait ended on the NOFRAME, not on the 5 s deadline (took ${clock.elapsed} ms of the run's time)",
            clock.elapsed < 5_000L,
        )
        assertEquals("and the reason names it", "helper_noframe", subject.lastCaptureRefusal)
    }

    @Test
    fun aSilentHelperStillWaitsItsDeadline() {
        // The counterpart: with nothing said, the capture keeps its bound and gives up at the deadline as before.
        val clock = SteppedClock()
        val live = NoFrameLive(answerFrames = false)
        val subject = device(clock, live)
        val created = runBlocking { subject.create(DebugConnectionId("conn-2"), DisplaySpec(1080, 1920, 420)) }
        val lease = (created as DisplayCreation.Created).lease

        // Ask for a very short bound: the test measures the *stop*, not how many seconds a device would spend.
        val frame = runBlocking { subject.capturePreviewPng(lease, timeoutMs = 400L) }
        assertNull(frame)
        assertTrue("it waited the bound it was given", clock.elapsed >= 400L)
    }

    @Test
    fun anEarlierStillsLateNoFrameDoesNotEndThisOne() {
        val clock = SteppedClock()
        val live = NoFrameLive(answerFrames = false)
        val subject = device(clock, live)
        val lease = (runBlocking { subject.create(DebugConnectionId("conn-3"), DisplaySpec(1080, 1920, 420)) } as DisplayCreation.Created).lease
        live.inbox.addLast("NOFRAME\n")

        runBlocking { subject.capturePreviewPng(lease, timeoutMs = 400L) }

        assertTrue("the answer was to an earlier still", subject.lastCaptureRefusal != "helper_noframe")
    }

    @Test
    fun theProbeLeavesAReplySomeoneIsWaitingFor() {
        val clock = SteppedClock()
        val live = NoFrameLive(answerFrames = false)
        val subject = device(clock, live)
        runBlocking { subject.create(DebugConnectionId("conn-4"), DisplaySpec(1080, 1920, 420)) }
        val session = AdbShellSession(live)
        live.inbox.addLast("NOFRAME\n")
        val lock = LeaseVirtualDisplayDevice::class.java.getDeclaredField("replyLock").apply { isAccessible = true }
            .get(subject) as java.util.concurrent.locks.ReentrantLock
        val held = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val waiter = Thread { lock.lock(); held.countDown(); done.await(); lock.unlock() }.apply { start() }
        held.await()

        val ended = subject.helperSaidNoFrame(session)
        done.countDown()
        waiter.join()

        assertTrue("nothing was read while a command waited", !ended && live.inbox.size == 1)
    }
}
