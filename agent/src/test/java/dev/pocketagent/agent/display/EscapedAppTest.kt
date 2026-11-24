package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 §3: the app left the agent's display for the owner's, and the run must pull it back or stop.
 *
 * The device story (vivo, 07:53): Taobao's WelcomeActivity started with NEW_TASK, the platform put it on display 0,
 * the virtual display was empty, and the task spun until it ran out of time. PhoneGo 6be6d1f solved the same problem
 * and measured the trap: a pull that worked was undone by the next keystroke, and a counter that reset on success
 * pulled one page six times. The cap counts attempts.
 */
class EscapedAppTest {

    private val logs = mutableListOf<String>()

    private fun watcher(
        handedOver: Boolean = false,
        maxAttempts: Int = EscapedApp.MAX_ATTEMPTS,
    ) = EscapedApp(
        pkg = "com.taobao.taobao",
        ownDisplay = 5,
        mainDisplay = 0,
        handedOver = { handedOver },
        maxAttempts = maxAttempts,
        log = { logs += it },
    )

    /** The shape `cmd activity stack list` prints, narrowed to the two lines that matter per root task. */
    private fun listing(vararg rows: Triple<Int, Int, String>): String = buildString {
        rows.forEach { (id, display, pkg) ->
            appendLine("  RootTask id=$id displayId=$display (unknown) bounds=[0,0][1080,2400]")
            appendLine("    taskId=$id: $pkg/u0a123 bounds=[0,0][1080,2400]")
        }
    }

    @Test
    fun aTaskOnTheAgentsDisplayIsFine() {
        val verdict = watcher().judge(listing(Triple(41, 5, "com.taobao.taobao")))
        assertEquals(EscapedApp.Verdict.Fine, verdict)
        assertTrue("nothing is logged for a normal read: $logs", logs.isEmpty())
    }

    @Test
    fun aTaskOnTheOwnersScreenIsPulledBack() {
        val verdict = watcher().judge(listing(Triple(41, 0, "com.taobao.taobao")))
        assertEquals(EscapedApp.Verdict.PullBack(taskId = 41, attempt = 1), verdict)
        assertTrue("the attempt is on the record: $logs", logs.single().contains("outcome=pull"))
    }

    @Test
    fun aHandOverIsNeverPulled() {
        // The owner asked to take the app: the task is on their screen on purpose.
        val verdict = watcher(handedOver = true).judge(listing(Triple(41, 0, "com.taobao.taobao")))
        assertEquals(EscapedApp.Verdict.Fine, verdict)
    }

    @Test
    fun anotherAppsTaskOnTheOwnersScreenIsNotOursToMove() {
        // Their own app in front is not this run's package; the listing may contain it and the verdict is unchanged.
        val verdict = watcher().judge(
            listing(
                Triple(10, 0, "com.android.launcher"),
                Triple(41, 5, "com.taobao.taobao"),
            ),
        )
        assertEquals(EscapedApp.Verdict.Fine, verdict)
    }

    @Test
    fun theCapCountsAttemptsNotFailures() {
        // The measured trap: pull, the app jumps again, pull, ... . Two attempts, then stop with the cause.
        val subject = watcher()
        val tasks = listing(Triple(41, 0, "com.taobao.taobao"))
        assertEquals(EscapedApp.Verdict.PullBack(41, 1), subject.judge(tasks))
        subject.moved(41, dev.pocketagent.m0c.display.TaskMove.MoveOutcome(41, 5, refused = false, verified = true, error = null))
        // It jumped straight back — a success does not reset anything.
        assertEquals(EscapedApp.Verdict.PullBack(41, 2), subject.judge(tasks))
        assertEquals(EscapedApp.Verdict.GaveUp, subject.judge(tasks))
        assertEquals(2, subject.attempts)
    }

    @Test
    fun aRefusedPullIsStillAnAttempt() {
        val subject = watcher()
        val tasks = listing(Triple(41, 0, "com.taobao.taobao"))
        subject.judge(tasks)
        subject.moved(41, dev.pocketagent.m0c.display.TaskMove.MoveOutcome(41, 5, refused = true, verified = false, error = "no"))
        subject.judge(tasks)
        assertEquals("two attempts spent, even though neither landed", EscapedApp.Verdict.GaveUp, subject.judge(tasks))
    }

    @Test
    fun theCapIsLoggedOnce() {
        val subject = watcher()
        val tasks = listing(Triple(41, 0, "com.taobao.taobao"))
        repeat(4) { subject.judge(tasks) }
        assertEquals("one capped line, not one per read", 1, logs.count { it.contains("outcome=capped") })
    }

    @Test
    fun aTaskAlreadyHomeIsNeverPulledEvenWithTheOwnerAlsoHavingOne() {
        // A second task of the same app on the owner's screen is not a reason to move anything: the run has its own.
        val verdict = watcher().judge(
            listing(
                Triple(41, 5, "com.taobao.taobao"),
                Triple(42, 0, "com.taobao.taobao"),
            ),
        )
        assertEquals(EscapedApp.Verdict.Fine, verdict)
    }

    @Test
    fun aRunOnTheOwnersOwnScreenHasNothingToPull() {
        // Foreground mode: the main display *is* the run's display.
        val subject = EscapedApp(pkg = "com.taobao.taobao", ownDisplay = 0, mainDisplay = 0, log = { logs += it })
        assertEquals(EscapedApp.Verdict.Fine, subject.judge(listing(Triple(41, 0, "com.taobao.taobao"))))
    }

    @Test
    fun anUnreadableListingIsNotAVerdict() {
        // A shell that dropped the command says nothing about the app; the next read will answer.
        assertEquals(EscapedApp.Verdict.Fine, watcher().judge(""))
        assertEquals(EscapedApp.Verdict.Fine, watcher().judge("no such service: activity"))
    }

    @Test
    fun anAppThatLeftTheDisplayForGoodIsReportedAsGaveUpOnlyAfterTheCap() {
        // The empty-screen case shares the cap: nothing to move on the first read (the task is not in the listing at
        // all), and the loop's own NO_VIEW handling takes over. This pins that we do not invent an escape.
        val subject = watcher()
        assertEquals(EscapedApp.Verdict.Fine, subject.judge(listing(Triple(10, 0, "com.android.launcher"))))
        assertEquals(0, subject.attempts)
    }

    @Test
    fun theMoveOutcomeIsLoggedWithItsAttempt() {
        val subject = watcher()
        subject.judge(listing(Triple(41, 0, "com.taobao.taobao")))
        subject.moved(41, dev.pocketagent.m0c.display.TaskMove.MoveOutcome(41, 5, refused = false, verified = true, error = null))
        val moved = logs.last()
        assertTrue("the log says it landed: $moved", moved.contains("verified=true"))
        assertTrue("and which attempt it was: $moved", moved.contains("attempt=1"))
        assertNull("no failure is invented", logs.firstOrNull { it.contains("outcome=error") })
    }

    // ---- the listing shapes a real device prints, and what happens at the cap ------------------------------

    /** The exact rows `cmd activity stack list` printed on emulator-5554 (API 34), package on the child row. */
    private val realListing = """
        RootTask id=147 bounds=[0,0][1080,1920] displayId=0 userId=0
          taskId=147: com.taobao.taobao/com.taobao.taobao.Main bounds=[0,0][1080,2400] userId=0 visible=true
        RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0
          taskId=146: com.google.android.apps.nexuslauncher/NexusLauncherActivity bounds=[0,0][1080,2400]
        RootTask id=2 bounds=[0,0][1080,2400] displayId=0 userId=0
          taskId=3: unknown bounds=[0,0][1080,2400] userId=0 visible=false
    """.trimIndent()

    @Test
    fun theRealListingIsReadByPackageNotByChildId() {
        // The parser has to attribute the child row's package to its root even though the numbers match here — and
        // must still leave the home container (root 1 / child 146) and `unknown` tasks unattributed.
        val roots = dev.pocketagent.m0c.display.TaskMove.rootTasks(realListing)
        assertEquals(listOf(147, 1, 2), roots.map { it.id })
        assertEquals("com.taobao.taobao", roots.single { it.id == 147 }.pkg)
        assertNull("the home container is not attributed", roots.single { it.id == 1 }.pkg)
        assertNull("nor an `unknown` task", roots.single { it.id == 2 }.pkg)
    }

    @Test
    fun theRealEscapedListingIsPulledBackOnce() {
        val subject = watcher()
        val verdict = subject.judge(realListing)
        assertEquals(EscapedApp.Verdict.PullBack(147, 1), verdict)
        assertTrue("the attempt is logged with the package", logs.single().startsWith("vd-escape pkg=com.taobao.taobao attempt=1"))
    }

    @Test
    fun theCapIsOneNumberForTheRunAndGaveUpIsWhatTheLoopSees() {
        val subject = watcher()
        repeat(EscapedApp.MAX_ATTEMPTS) { assertEquals(EscapedApp.Verdict.PullBack::class, subject.judge(realListing)::class) }
        // Every mode ends the same way: GaveUp, which the caller turns into its existing handback. There is no second
        // mechanism with a budget of its own.
        assertEquals(EscapedApp.Verdict.GaveUp, subject.judge(realListing))
        assertEquals("one capped line, not one per read", 1, logs.count { it.contains("outcome=capped") })
        assertEquals("the attempt count is the cap, never above it", EscapedApp.MAX_ATTEMPTS, subject.attempts)
    }
}
