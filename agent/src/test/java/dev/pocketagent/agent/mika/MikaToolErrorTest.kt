package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3, root cause 3: a tool error is the result of *that* call, and a notice never pushes the goal out of the way.
 *
 * The device run's fourth record starts with `## Notice` about `swipe`, then the owner's `m6mini`, then the screen.
 * The model read the notice as its instructions ("没有明确任务"), forgot the search, and asked the owner what to do.
 * Two separate defects produced that:
 *
 *  1. `swipe({})` was not turned into an argument error for its own `callId`; and
 *  2. a sentence about the loop was prepended *above* the task.
 *
 * These tests pin both: the error is a parseable result keyed by the call, and the turn's text always begins with
 * the goal so nothing can be read in its place.
 */
class MikaToolErrorTest {

    private val jd = MikaGoalPinning.Goal(
        title = "京东查询 m6mini 价格",
        app = "京东",
        pkg = "com.jingdong.app.mall",
        steps = listOf("打开京东", "搜索 m6mini", "查看商品价格"),
        owner = "m6mini",
        answered = listOf("你要查哪个商品的价格？" to "m6mini"),
    )

    // ---- the error belongs to the call ---------------------------------------------------------

    @Test
    fun emptySwipeArgumentsBecomeAnArgumentErrorNotAnEmptySwipe() {
        val failure = MikaToolErrors.argumentFailure(
            tool = "swipe",
            argumentsJson = "{}",
            required = listOf("startX", "startY", "endX", "endY"),
        )
        assertNotNull("swipe({}) must be refused before any input", failure)
        assertEquals("invalid_arguments", failure!!.error)
        assertTrue(failure.recoverable)
        for (field in listOf("startX", "startY", "endX", "endY")) {
            assertTrue("the message must name the missing field $field", failure.message.contains(field))
        }
    }

    @Test
    fun aBlankArgumentStringFailsTheSameWay() {
        val failure = MikaToolErrors.argumentFailure("swipe", "   ", listOf("startX"))
        assertNotNull(failure)
        assertEquals("invalid_arguments", failure!!.error)
    }

    @Test
    fun completeArgumentsAreNotAnError() {
        assertNull(
            MikaToolErrors.argumentFailure(
                "swipe",
                """{"startX":500,"startY":800,"endX":500,"endY":200}""",
                listOf("startX", "startY", "endX", "endY"),
            ),
        )
    }

    @Test
    fun theErrorTextIsParseableSoACallIdCanCarryIt() {
        val json = MikaToolErrors.MISSING_ARGUMENT.json()
        val parsed = org.json.JSONObject(json)
        assertFalse("ok must be false so the loop marks the result an error", parsed.getBoolean("ok"))
        assertEquals("invalid_arguments", parsed.getString("error"))
        assertTrue(parsed.getBoolean("recoverable"))
    }

    // ---- the notice never displaces the goal ---------------------------------------------------

    @Test
    fun aNoticeComesAfterTheGoalNotBeforeIt() {
        val notice = "the tool call for 'swipe' was not usable: use only the tools listed"
        val text = MikaGoalPinning.composeTurnText(jd, notice = notice, nudge = null, answered = emptyList())
        assertTrue("the task must be the first thing read", text.startsWith("京东查询 m6mini 价格"))
        assertTrue("the goal's owner words are still present", text.contains("Owner: m6mini"))
        val noticeAt = text.indexOf("## Notice")
        val goalAt = text.indexOf("京东查询 m6mini 价格")
        assertTrue("the notice must follow the goal", noticeAt > goalAt)
        // The failure this pins: on the device the notice was at offset 0.
        assertFalse("a notice must never be the first line", text.startsWith("## Notice"))
    }

    @Test
    fun aNudgeAndAnAnswerAlsoStayBelowTheGoal() {
        val text = MikaGoalPinning.composeTurnText(
            jd,
            notice = "## already-headed notice",
            nudge = "carry it out",
            answered = listOf("你要查哪个商品的价格？" to "m6mini"),
        )
        assertTrue(text.startsWith("京东查询 m6mini 价格"))
        val goalAt = text.indexOf("京东查询 m6mini 价格")
        for (block in listOf("Notice", "carry it out", "你要查哪个商品的价格？")) {
            assertTrue("«$block» must come after the goal", text.indexOf(block) > goalAt)
        }
    }

    @Test
    fun theTurnTextKeepsEveryAnchorTheDeviceLost() {
        // The exact set JD01 checks: the app, the item, the plan step, and the exchange that resolved it.
        val text = MikaGoalPinning.composeTurnText(jd, notice = "some notice", nudge = null, answered = emptyList())
        for (word in listOf("京东", "m6mini", "搜索", "你要查哪个商品的价格？")) {
            assertTrue("the turn lost «$word»:\n$text", text.contains(word))
        }
    }
}
