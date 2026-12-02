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
    fun aProseAnswerIsAnAnswerNotAParseFailure() {
        // G3c, vivo 11-23 05:32: asked what apps are on the phone, the model answered with a list and the owner
        // read "the model's reply was unreadable". Anything that is not a plan-shaped reply is shown as the answer.
        val prose = "你的手机上有：微信、淘宝、Notion、设置、相机。"
        val plan = parse(prose)
        assertEquals(prose, plan.reply)
        assertTrue("an answer carries no task", plan.steps.isEmpty())
        assertEquals("", plan.pkg)

        // A markdown list is prose too: it is the shape a model reaches for when listing apps.
        val bulleted = "- 微信 = com.tencent.mm\n- 淘宝 = com.taobao.taobao"
        assertEquals(bulleted, parse(bulleted).reply)
    }

    @Test
    fun aTruncatedAnswerIsStillShownButATruncatedPlanIsNot() {
        // Ran into the token cap while writing prose: the owner gets what the model managed to say.
        val cut = "你的手机上有：微信、淘宝、Notion、设置、相机、相册、日历、时钟"
        val plan = PlannerJson.parse(cut, StopReason.MaxTokens, context)
        assertEquals(cut, plan.reply)

        // Ran into the cap inside a JSON object: half a plan is not an answer, and the missing half is the part
        // that says what to do. It stays a failure.
        assertThrows(PlannerUnavailable::class.java) {
            PlannerJson.parse("""{"title":"整理笔记","app":"Notion","steps":["打开""", StopReason.MaxTokens, context)
        }
    }

    @Test
    fun aPlanShapedFragmentIsNeverShownAsAChatAnswer() {
        for (fragment in listOf("{", "[\"微信\"]", """{"steps":["打开设置"]}""")) {
            assertThrows("$fragment must stay a parse failure", PlannerUnavailable::class.java) { parse(fragment) }
        }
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

    @Test
    fun wrappedMarkdownFenceWithProseAndUppercaseTagParses() {
        val wrapped = """
            好的，我来帮你发这条消息：
            ```JSON
            {"title":"给爸发微信","app":"微信","pkg":"com.tencent.mm","to":"爸","body":"我是37","steps":["打开微信","搜索联系人爸","发送消息"]}
            ```
            接下来我会按步骤执行。
        """.trimIndent()
        val plan = parse(wrapped)
        assertEquals("com.tencent.mm", plan.pkg)
        assertEquals("爸", plan.to)
        assertEquals("我是37", plan.body)
        assertEquals(3, plan.steps.size)
    }

    @Test
    fun trailingCommasSingleElementArrayAndRawProseWrapperParse() {
        val trailingComma = """
            计划如下：{"title":"查拼多多订单","app":"拼多多","pkg":"com.xunmeng.pinduoduo","to":"","body":"","steps":["打开拼多多","进入我的订单",],}
        """.trimIndent()
        val p1 = parse(trailingComma)
        assertEquals("com.xunmeng.pinduoduo", p1.pkg)
        assertEquals(listOf("打开拼多多", "进入我的订单"), p1.steps)

        val wrappedArray = """[{"title":"京东比价","app":"京东","pkg":"com.jingdong.app.mall","to":"","body":"","steps":["打开京东","搜索 Mac mini M4"]}]"""
        val p2 = parse(wrappedArray)
        assertEquals("com.jingdong.app.mall", p2.pkg)
        assertEquals(2, p2.steps.size)
    }
}
