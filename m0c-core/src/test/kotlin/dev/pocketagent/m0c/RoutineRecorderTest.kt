package dev.pocketagent.m0c

import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineParameters
import dev.pocketagent.routines.RoutineRecorder
import dev.pocketagent.routines.RoutineStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W4b: recording a successful run as a route, and the one thing a route must never contain — a parameter's value.
 *
 * The step lines are the loop's own format (`DisplayAgentStep.stepLine`), so these tests use real lines: `tap:发送`,
 * `type:收件人`, `scroll:forward`, `back`, `wait`.
 */
class RoutineRecorderTest {

    private fun record(
        lines: List<String>,
        params: RoutineParameters = RoutineParameters(),
        title: String = "给妈妈发消息",
    ): Routine? = RoutineRecorder.record(
        stepLines = lines,
        name = title,
        appPackage = "com.tencent.mm",
        targetTitle = title,
        params = params,
        nowMs = 1_000L,
        id = "r1",
    )

    @Test
    fun `a successful send becomes a route with the recipient and body as parameters`() {
        val route = record(
            lines = listOf("tap:搜索", "type:搜索", "tap:妈妈", "type:消息", "tap:发送", "done"),
            params = RoutineParameters(recipient = "妈妈", message = "今晚回家吃饭"),
        )
        assertNotNull(route)
        assertEquals(5, route!!.steps.size, "done is not a step; it is the run ending")
        // The values are gone from the route entirely: only the names remain.
        assertEquals(listOf("query", "message"), route.params)
        assertEquals("{{query}}", route.steps[1].text)
        assertEquals("{{message}}", route.steps[3].text)
        val flat = route.steps.map { it.target?.label }
        assertEquals(listOf("搜索", "搜索", "妈妈", "消息", "发送"), flat)
    }

    @Test
    fun `a run that opened another app is not a route`() {
        assertNull(record(listOf("tap:关于手机", "open_app:时钟", "tap:闹钟", "done")))
    }

    @Test
    fun `no recorded value is anywhere in the stored route`() {
        val route = record(
            lines = listOf("tap:收件人", "type:收件人", "type:正文", "tap:发送"),
            params = RoutineParameters(recipient = "13800001111", message = "银行卡密码是 1234"),
        )!!
        val rendered = route.toString() + route.steps.map { it.toString() } + route.params
        assertFalse(rendered.contains("13800001111"), "the recipient must not be in the route")
        assertFalse(rendered.contains("银行卡密码"), "the message must not be in the route")
    }

    /**
     * The label is what decides which parameter a field is for. Position alone would get a search-only task wrong,
     * and a send order where the body is typed before the recipient is not exotic.
     */
    @Test
    fun `a field's label decides its parameter, not the order it was typed in`() {
        val route = record(
            lines = listOf("type:搜索", "tap:第一条", "type:发给", "type:正文"),
            params = RoutineParameters(query = "咖啡", recipient = "小王", message = "在吗"),
        )!!
        assertEquals("{{query}}", route.steps[0].text)
        assertEquals("{{recipient}}", route.steps[2].text)
        assertEquals("{{message}}", route.steps[3].text)
    }

    @Test
    fun `a value is claimed by one step only, so the body cannot also become the search term`() {
        val route = record(
            lines = listOf("type:搜索", "type:正文"),
            params = RoutineParameters(query = "妈妈", message = "妈妈"),
        )!!
        // The first field takes `query`; the second must not reuse the same value under another name silently.
        assertEquals("{{query}}", route.steps[0].text)
        assertEquals("{{message}}", route.steps[1].text)
    }

    @Test
    fun `a run of only waits is not a route`() {
        assertNull(record(listOf("wait", "wait", "done")), "nothing was acted on, so nothing can be replayed")
        assertNull(record(emptyList()))
    }

    @Test
    fun `wait and ask are dropped, because a replay cannot check them`() {
        val route = record(listOf("tap:设置", "wait", "ask", "tap:关于"))!!
        assertEquals(listOf("设置", "关于"), route.steps.map { it.target?.label })
    }

    @Test
    fun `a truncated long label is recorded without its ellipsis`() {
        val route = record(listOf("tap:这是一个非常长的按钮名字用来测试截断…"))!!
        assertEquals("这是一个非常长的按钮名字用来测试截断", route.steps[0].target?.label)
    }

    @Test
    fun `the role fallback in a line leaves the target unnamed rather than inventing one`() {
        val route = record(listOf("tap:node", "type:field"))!!
        assertNull(route.steps[0].target, "a tap on a nameless node cannot be replayed")
        assertNull(route.steps[1].target, "the field had no label, so the replay types into whatever has focus")
    }

    @Test
    fun `scroll_to and scroll both become a scroll`() {
        val route = record(listOf("scroll:forward", "scroll_to:设置 (gone)"))!!
        assertEquals(listOf("scroll", "scroll"), route.steps.map { it.action })
    }

    @Test
    fun `a step's parameters are read from its text in order`() {
        val step = RoutineStep(action = "type", text = "{{recipient}} 你好:{{message}}")
        assertEquals(listOf("recipient", "message"), step.parameters)
    }

    @Test
    fun `filling a step reports a missing value instead of typing a blank`() {
        val step = RoutineStep(action = "type", text = "给{{recipient}}发送")
        val filled = RoutineRecorder.fill(step, emptyMap())
        assertEquals(listOf("recipient"), filled.missing)
        assertEquals("给{{recipient}}发送", filled.text, "the hole stays a hole; nothing is silently emptied")

        val ok = RoutineRecorder.fill(step, mapOf("recipient" to "妈妈"))
        assertTrue(ok.missing.isEmpty())
        assertEquals("给妈妈发送", ok.text)
    }

    @Test
    fun `the field-label rules are exposed and cover both languages`() {
        assertEquals("query", RoutineParameters.parameterFor("搜索"))
        assertEquals("query", RoutineParameters.parameterFor("Search"))
        assertEquals("recipient", RoutineParameters.parameterFor("收件人"))
        assertEquals("recipient", RoutineParameters.parameterFor("发给 小王"))
        assertEquals("message", RoutineParameters.parameterFor("正文"))
        assertEquals("message", RoutineParameters.parameterFor(null))
    }
}
