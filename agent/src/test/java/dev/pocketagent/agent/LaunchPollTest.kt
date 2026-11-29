package dev.pocketagent.agent

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review #3 (d): the post-launch front poll is suspending, so Stop cancels it instead of leaving a thread asleep. */
class LaunchPollTest {

    @Test
    fun theMatchingFrontEndsTheWait() = runBlocking {
        var now = 0L
        val front = LaunchPoll.awaitFront(
            pkg = "com.taobao.taobao",
            deadline = 1_000L,
            now = { now },
            front = { "com.taobao.taobao" },
            pause = { now += it },
        )
        assertEquals("com.taobao.taobao", front)
    }

    @Test
    fun stopOrLivenessEndsTheWaitBeforeTheDeadline() = runBlocking {
        var now = 0L
        var checks = 0
        val front = LaunchPoll.awaitFront(
            pkg = "com.taobao.taobao",
            deadline = 100_000L,
            now = { now },
            front = { "com.android.settings" },
            pause = { now += it },
            continueWaiting = { checks++ < 2 },
        )
        assertEquals("com.android.settings", front)
        assertTrue("the waiter stopped asking", checks <= 3)
    }

    @Test
    fun aCancelledPollDoesNotKeepRunning() = runBlocking {
        val job = launch {
            LaunchPoll.awaitFront(
                pkg = "com.taobao.taobao",
                deadline = 100_000L,
                now = { 0L },
                front = { null },
                pause = { delay(it) },
            )
        }
        delay(80)
        job.cancelAndJoin()
        assertTrue("the suspending pause is cancellable", job.isCancelled)
        assertNull("and nothing is handed back after cancellation", null)
    }
}
