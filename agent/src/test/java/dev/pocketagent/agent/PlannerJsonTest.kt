package dev.pocketagent.agent

import dev.pocketagent.llm.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M10a: the two shapes that are not a task, and the reminder shape that is a schedule with nothing to open.
 *
 * Everything here is the parser's contract with the prompt: the same JSON the prompt describes is the JSON these
 * tests read, so a prompt edit that drifts from the parser fails here before a phone is involved.
 */
class PlannerJsonTest {

    private val context = PlanContext(language = "zh")

    private fun parse(text: String): AgentPlan = PlannerJson.parse(text, StopReason.EndTurn, context)

    @Test
    fun replyAndClarifyAreNotTasks() {
        val reply = parse("""{"reply":"你好呀，我是喵办。"}""")
        assertEquals("你好呀，我是喵办。", reply.reply)
        assertTrue("a reply has no task rows", reply.steps.isEmpty())
        assertEquals("", reply.pkg)
        assertEquals(null, reply.schedule)

        val clarify = parse("""{"clarify":"要发到哪个收件人？"}""")
        assertEquals("要发到哪个收件人？", clarify.clarify)
        assertTrue(clarify.steps.isEmpty())
        assertEquals("", clarify.app)
    }

    @Test
    fun aMixedOrEmptyNonTaskAnswerIsRefused() {
        // One request, one shape: a model that returns two answers could not decide, and picking one would guess.
        for (mixed in listOf(
            """{"reply":"你好","clarify":"你指哪一个？"}""",
            """{"reply":"你好","settings":{"action":"get","ids":["live.fps"]}}""",
            """{"clarify":"你指哪一个？","settings":{"action":"open","page":"model"}}""",
        )) {
            assertThrows(PlannerUnavailable::class.java) { parse(mixed) }
        }
        assertThrows(PlannerUnavailable::class.java) { parse("""{"reply":""}""") }
        assertThrows(PlannerUnavailable::class.java) { parse("""{"clarify":null}""") }
        assertThrows(PlannerUnavailable::class.java) { parse("""{"reply":42}""") }
    }

    @Test
    fun plainReminderNeedsNoApp() {
        // "提醒我买牛奶" with a time: a reminder is delivered as text, so there is no app to open. The parser must
        // accept exactly what the prompt tells the model to emit for this shape.
        val plan = parse(
            """{"title":"买牛奶","app":"","pkg":"","to":"","body":"","steps":["设置提醒"],
               "schedule":{"goal":"买牛奶","reminder":"买牛奶","repeatAt":"08:00"}}""",
        )
        assertEquals("", plan.app)
        assertEquals("", plan.pkg)
        assertEquals(listOf("设置提醒"), plan.steps)
        assertNotNull("the reminder survives", plan.schedule?.reminder)
        assertEquals("the reminder text is what the owner sees", "买牛奶", plan.schedule?.reminder)
    }

    @Test
    fun aScheduledTaskStillNeedsTheAppItWillDrive() {
        // The relaxation is only for a reminder. A scheduled *action* ("如果降价就买") runs the loop at the time
        // and must name the app it drives; an empty pkg here would become a plan that can never run.
        assertThrows(PlannerUnavailable::class.java) {
            parse("""{"title":"查价格","app":"","pkg":"","steps":["打开"],"schedule":{"goal":"看看价格","repeatAt":"08:00"}}""")
        }
    }

    @Test
    fun legacyPlanStillParses() {
        // The pre-M04 plan is the shape every existing stored plan and every older provider answer uses.
        val legacy = parse(
            """{"title":"看看 Wi-Fi","app":"设置","pkg":"com.android.settings","to":"","body":"","steps":["打开设置"]}""",
        )
        assertEquals("看看 Wi-Fi", legacy.title)
        assertEquals("设置", legacy.app)
        assertEquals("com.android.settings", legacy.pkg)
        assertEquals(listOf("打开设置"), legacy.steps)
        assertEquals(null, legacy.reply)
        assertEquals(null, legacy.clarify)
        assertEquals(null, legacy.settings)

        val scheduled = parse(
            """{"title":"Weather","app":"Weather","pkg":"com.example.weather","to":"",
               "body":"","steps":["open Weather"],"schedule":{"goal":"check","repeatAt":"08:00"}}""",
        )
        assertEquals("com.example.weather", scheduled.pkg)
        assertNotNull(scheduled.schedule)
    }
}
