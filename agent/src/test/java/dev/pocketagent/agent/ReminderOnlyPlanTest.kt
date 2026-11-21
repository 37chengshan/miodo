package dev.pocketagent.agent

import dev.pocketagent.llm.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reminder with no app is a task, not an unreadable answer.
 *
 * Device run (5560, 2026-11-19): "Every day at 8am remind me to check the weather" planned correctly the first
 * time and failed the second time — new conversation, the model's reasoning said "纯提醒没有 App", and the owner
 * got "模型回复看不懂，请再试一次" (ModelFailure: the answer was unusable). The plan was fine; the *parser* refused
 * it, because `pkg` and `app` were required fields and a reminder has neither.
 *
 * Four shapes come up in practice and all four have to work: the bare reminder, the same with explicit nulls, the
 * JSON wrapped in a markdown fence (models do this constantly), and the whole plan nested under `{"plan": {…}}`.
 */
class ReminderOnlyPlanTest {

    private val context = PlanContext(language = "zh")

    private fun parse(json: String): AgentPlan =
        PlannerJson.parse(json, StopReason.EndTurn, context)

    private val reminder = """
        {"title":"每天提醒看天气","steps":["每天早上 8 点提醒我看天气"],
         "schedule":{"goal":"每天早上 8 点提醒我看天气","reminder":"该看天气了","repeatAt":"08:00"}}
    """.trimIndent()

    @Test
    fun `a reminder with no app or package parses`() {
        val plan = parse(reminder)
        assertEquals("每天提醒看天气", plan.title)
        assertNotNull("the schedule is the task", plan.schedule)
        assertNotNull("the reminder text is what the owner sees", plan.schedule?.reminder)
    }

    @Test
    fun `an explicit null app and package parse too`() {
        val json = """
            {"title":"每天提醒看天气","app":null,"pkg":null,"steps":["提醒我看天气"],
             "schedule":{"goal":"提醒我看天气","reminder":"该看天气了","repeatAt":"08:00"}}
        """.trimIndent()
        val plan = parse(json)
        assertNotNull(plan.schedule)
        assertEquals("", plan.pkg)
        assertEquals("", plan.app)
    }

    @Test
    fun `an empty string app and package parse`() {
        val json = """
            {"title":"提醒","app":"","pkg":"","steps":["提醒我"],
             "schedule":{"goal":"提醒我","reminder":"提醒","repeatAt":"08:00"}}
        """.trimIndent()
        assertNotNull(parse(json).schedule)
    }

    @Test
    fun `a plan inside a markdown fence parses`() {
        val fenced = "```json\n" + reminder + "\n```"
        assertNotNull(parse(fenced).schedule)
    }

    @Test
    fun `a plan nested under a plan key parses`() {
        // Some providers answer with {"plan": {...}} when the schema was described that way.
        val nested = """{"plan": $reminder}"""
        assertNotNull(parse(nested).schedule)
    }

    @Test
    fun `a long model-written step is cut to what a card can show`() {
        // Device run: the card showed "Launch the Settings app (com.android.settings) from the launcher or an
        // intent" folded over two lines, with a package name in it. A step is a short phrase for the owner, not
        // the model's plan paragraph.
        val json = """
            {"title":"看看 wifi","app":"Settings","pkg":"com.android.settings",
             "steps":["Launch the Settings app (com.android.settings) from the launcher or an intent",
                      "进入「网络和互联网」分类（若首页直接有「Wi-Fi」入口则直接点它）"]}
        """.trimIndent()
        val plan = parse(json)
        plan.steps.forEach { step ->
            assertTrue("no package name in a step: $step", !step.contains("com.android.settings"))
            assertTrue("no parenthesis: $step", !step.contains("(") && !step.contains("（"))
            assertTrue("short enough for the card: $step", step.codePointCount(0, step.length) <= 18)
        }
    }

    @Test
    fun `a plain short step is left exactly as it is`() {
        val json = """
            {"title":"看看 wifi","app":"Settings","pkg":"com.android.settings","steps":["打开设置","点 Internet"]}
        """.trimIndent()
        assertEquals(listOf("打开设置", "点 Internet"), parse(json).steps)
    }

    @Test
    fun `an app task still needs the app it drives`() {
        // The relaxation is only for a task with no app. An app task whose package is missing is still refused:
        // guessing "some app" would open the wrong screen.
        val json = """{"title":"看看 wifi","steps":["打开设置"]}"""
        assertThrows(PlannerUnavailable::class.java) { parse(json) }
    }

    @Test
    fun `a reminder with no clock keeps the owner in the editor rather than inventing a time`() {
        // Relaxing the app must not relax the schedule. A reminder with no time is *not* a planner failure the
        // owner sees as "unreadable": the timing arrives empty and the schedule editor asks for it, which is the
        // one place a time can be chosen honestly (see scheduleOrNull: an out-of-range clock is left out on
        // purpose so the editor reports a missing time instead of "could not read 25:99").
        val json = """
            {"title":"提醒","steps":["提醒我"],"schedule":{"goal":"提醒我","reminder":"提醒"}}
        """.trimIndent()
        val plan = parse(json)
        val timing = plan.schedule?.timing
        assertNotNull("the schedule survives", plan.schedule)
        assertNull("and it carries no time it made up", timing?.repeatAt)
        assertNull("nor a date", timing?.at)
    }
}
