package dev.pocketagent.m0c

import dev.pocketagent.selfcheck.CheckStatus
import dev.pocketagent.selfcheck.SelfCheck
import dev.pocketagent.selfcheck.SelfCheckPort
import dev.pocketagent.selfcheck.SelfCheckReport
import dev.pocketagent.selfcheck.SelfCheckRunner
import dev.pocketagent.selfcheck.SelfCheckState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5e: the self-check says what this phone can actually do, and an item it could not ask is not a failure.
 *
 * The distinction the whole report rests on: "the tap failed" and "the tap could not be tried because the target
 * never opened" send the owner to two different fixes, and reporting the second as the first wastes their time.
 */
class SelfCheckTest {

    /** A phone where everything works, unless a test breaks one thing. */
    private class FakePort(
        var tree: List<String> = listOf("发送", "输入消息", "消息记录"),
        var fieldText: String? = "",
        var mainTop: String? = "dev.pocketagent.appui.proto/.MainActivity",
        var screenshot: String? = "some readable text",
        var displayFails: Throwable? = null,
        var tapFocuses: Boolean = true,
        var focused: Boolean = false,
        var scrollMoves: Boolean = true,
        var typeLands: Boolean = true,
    ) : SelfCheckPort {
        val calls = mutableListOf<String>()
        var released = 0

        override fun ensureDisplay() {
            calls += "display"
            displayFails?.let { throw it }
        }
        override fun openTarget() {
            calls += "open"
        }
        override fun readTree(): List<String> { calls += "readTree"; return tree }
        override fun tap(label: String) { calls += "tap:$label"; if (tapFocuses) { focused = true; fieldText = "" } }
        override fun longPress(label: String) { calls += "longPress:$label" }
        override fun typeIntoTarget(text: String) {
            calls += "type:$text"
            fieldText = if (typeLands) text else text.dropLast(1)
        }
        override fun readBackField(label: String): String? = fieldText
        override fun hasFocus(label: String): Boolean = focused
        override fun scroll() {
            calls += "scroll"
            if (scrollMoves) tree = tree + "滚出来的一项"
        }
        override fun back() { calls += "back" }
        override fun screenshotText(): String? = screenshot
        override fun mainScreenTop(): String? = mainTop
        override fun release() { released++ }
    }

    private fun run(port: FakePort, budget: Long = SelfCheckRunner.TOTAL_BUDGET_MS): SelfCheckState =
        SelfCheckRunner(port = port, budgetMs = budget).run()

    @Test
    fun aHealthyPhonePassesEveryCheck() {
        val port = FakePort()
        val state = run(port)
        assertEquals(SelfCheckState.Phase.Done, state.phase)
        assertEquals(
            0,
            state.failed,
            "a healthy phone must pass everything: " +
                state.results.filter { !it.passed }.map { "${it.check.key}=${it.reason}" },
        )
        assertEquals(0, state.skipped)
    }

    @Test
    fun theDisplayIsAlwaysReleased() {
        // Leaving a virtual display behind is worse than not having run the check.
        val port = FakePort()
        run(port)
        assertEquals(1, port.released)
    }

    @Test
    fun aTargetThatNeverOpensSkipsTheChecksThatNeededItRatherThanFailingThem() {
        // Reporting "tap failed" when the tap could not be tried sends the owner to debug the wrong thing.
        val port = FakePort(displayFails = IllegalStateException("no display"))
        val state = run(port)

        val open = state.of(SelfCheck.VIRTUAL_DISPLAY)
        assertFalse(open.passed)
        // Each item names the first dependency that failed, which is the one the owner can act on.
        mapOf(
            SelfCheck.OPEN_TARGET to SelfCheck.VIRTUAL_DISPLAY,
            SelfCheck.READ_TREE to SelfCheck.OPEN_TARGET,
            SelfCheck.TAP to SelfCheck.READ_TREE,
            SelfCheck.TYPE_CJK to SelfCheck.READ_TREE,
        ).forEach { (check, blockedBy) ->
            val r = state.of(check)
            assertEquals(CheckStatus.Skipped, r.status, "${check.key} must be skipped, not failed")
            assertNotNull("a skipped item must say what it was waiting for", r.reason)
            assertEquals(blockedBy, r.blockedBy, "${check.key} must name ${blockedBy.key} as what it waited for")
        }
        // And the checks that do not need the display still ran.
        assertTrue(state.of(SelfCheck.DEVICE).passed)
    }

    @Test
    fun aMissingControlInTheTreeFailsTheTreeCheck() {
        val port = FakePort(tree = listOf("别的控件"))
        val state = run(port)
        val r = state.of(SelfCheck.READ_TREE)
        assertEquals(CheckStatus.Failed, r.status)
        assertTrue(r.reason!!.contains("输入消息"), "the reason must name what was missing: ${r.reason}")
    }

    @Test
    fun aTapThatDoesNotFocusTheFieldIsAFailure() {
        val port = FakePort(tapFocuses = false, fieldText = "untouched")
        val state = run(port)
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.TAP).status)
        assertTrue(state.of(SelfCheck.TAP).reason!!.contains("focus"))
    }

    @Test
    fun typingIsCheckedInBothLanguagesAndComparedWithTheSameRulesATypeUses() {
        // A trailing space an IME adds must not fail the check for the wrong reason, so the comparison is the one
        // a real type uses.
        val port = FakePort()
        val state = run(port)
        assertTrue(state.of(SelfCheck.TYPE_LATIN).passed)
        assertTrue(state.of(SelfCheck.TYPE_CJK).passed)
        assertTrue(port.calls.any { it == "type:自检通过" }, "the Chinese check must actually type Chinese")
    }

    @Test
    fun textThatDidNotLandIsAFailureWithItsOwnReason() {
        val port = FakePort(typeLands = false)
        val state = run(port)
        val r = state.of(SelfCheck.TYPE_CJK)
        assertEquals(CheckStatus.Failed, r.status)
        assertTrue(r.reason!!.contains("different text"))
    }

    @Test
    fun aScrollThatMovesNothingIsAFailure() {
        val state = run(FakePort(scrollMoves = false))
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.SCROLL).status)
    }

    @Test
    fun noTextRecognitionSkipsTheScreenshotCheckRatherThanFailingIt() {
        // The build may not have OCR; that is not a broken phone.
        val state = run(FakePort(screenshot = null))
        val r = state.of(SelfCheck.SCREENSHOT_TEXT)
        assertEquals(CheckStatus.Skipped, r.status)
        assertTrue(r.reason!!.contains("not built"))
    }

    @Test
    fun aChangedOwnerScreenIsTheMostSeriousFailure() {
        // The check itself touched the screen it promised not to.
        val port = FakePort()
        var moves = 0
        val state = SelfCheckRunner(
            port = object : SelfCheckPort by port {
                override fun mainScreenTop(): String? {
                    moves++
                    // Stable for the run, then changed when the main-screen check reads it.
                    return if (moves < 2) "com.x/.A" else "com.y/.B"
                }
            },
        ).run()
        val r = state.of(SelfCheck.MAIN_SCREEN)
        assertEquals(CheckStatus.Failed, r.status)
        assertTrue(r.reason!!.contains("owner's screen changed"), r.reason!!)
    }

    @Test
    fun anItemThatHangsTimesOutAndTheNextOneStillRuns() {
        // A hung check is indistinguishable from a broken app, so an item must never be able to hang the run.
        val port = FakePort()
        val state = SelfCheckRunner(
            port = object : SelfCheckPort by port {
                override fun tap(label: String) = Thread.sleep(30_000)
            },
        ).run()
        assertEquals(CheckStatus.Failed, state.of(SelfCheck.TAP).status)
        assertTrue(state.of(SelfCheck.TAP).reason!!.contains("timed out"))
        assertTrue(state.of(SelfCheck.SCROLL).passed, "the run must continue past a hang")
    }

    @Test
    fun aSecondRunOnTheSameInstanceDoesNotRunAgain() {
        val port = FakePort()
        val runner = SelfCheckRunner(port)
        val first = runner.run()
        val second = runner.run()
        assertSame(first, second)
        assertEquals(1, port.released, "the port must not be driven twice")
    }

    @Test
    fun theReportLeadsWithTheCountsAndExplainsEverySkip() {
        val state = run(FakePort(displayFails = IllegalStateException("no display")))
        val zh = SelfCheckReport.render(state, "zh")
        assertTrue(zh.startsWith("自检："), zh.take(40))
        assertTrue(zh.contains("跳过"), "the counts must mention skips")
        assertTrue(zh.contains("needs virtual display"), "a skip must say what it waited for")
    }

    @Test
    fun theEnglishReportIsEnglish() {
        val state = run(FakePort())
        val en = SelfCheckReport.render(state, "en")
        assertTrue(en.startsWith("Self-check:"), en.take(40))
        assertTrue(en.all { it.code < 0x3000 }, "the English report must not be Chinese")
    }
}
