package dev.pocketagent.agent.memory

import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.ContextKind
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Part
import dev.pocketagent.agent.mika.MikaGoalPinning
import dev.pocketagent.agent.mika.MikaMemoryPinning
import dev.pocketagent.memory.MemoryItem
import dev.pocketagent.memory.MemoryKind
import dev.pocketagent.memory.MemorySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3's memory seam: the envelope the loop receives, the live read (a forgotten memory cannot return), the app scope,
 * the held-block guard, the trace that cannot leak the owner's sentence, and the resolved-goal text.
 */
class MikaMemoryForRunTest {
    private val wechat = "com.tencent.mm"
    private val jd = "com.jingdong.app.mall"

    private fun item(id: String, content: String, app: String? = null, pinned: Boolean = false, at: Long = 1_000L) =
        MemoryItem(
            id = id,
            kind = if (pinned) MemoryKind.Preference else MemoryKind.Fact,
            content = content,
            keywords = content.split(' ').filter { it.isNotBlank() },
            source = MemorySource("记住：$content", "main", at),
            appPackage = app,
            pinned = pinned,
        )

    @Test fun aPinnedAndAnAppMemoryTravelInTheMemoryEnvelope() {
        val pinned = item("m1", "周末喜欢喝茶拿铁", pinned = true)
        val appFact = item("m2", "微信里老板叫张总", app = wechat)
        val memory = MikaMemoryForRun.build({ listOf(pinned, appFact) }, "打开微信给张总发消息", wechat)
        assertFalse(memory.isEmpty)
        val text = memory.block.text!!
        assertTrue(text.contains("周末喜欢喝茶拿铁"))
        assertTrue(text.contains("微信里老板叫张总"))
        assertEquals(setOf("m1", "m2"), memory.block.usedIds.toSet())
        val message = memory.message!!
        val body = (message.parts.single() as Part.Text).text
        assertTrue("the block must be the memory context kind", body.contains("kind=\"memory\""))
        assertEquals(ContextKind.Memory, ContextBuilder.kindOf(message))
        assertEquals(Author.Mika, message.author)
    }

    @Test fun nothingMeansNoMessageAtAll() {
        val memory = MikaMemoryForRun.build({ emptyList() }, "打开设置看版本", null)
        assertTrue(memory.isEmpty)
        assertNull(memory.block.text)
        assertNull(memory.message)
        assertNull(MikaMemoryForRun.traceLine(memory))
        assertTrue("nothing to send is always fresh", MikaMemoryForRun.stillFresh(memory, { emptyList() }))
    }

    @Test fun aForgottenMemoryCannotComeBack() {
        var store = listOf(item("m1", "妈妈的电话是 13800001111", pinned = true))
        val held = MikaMemoryForRun.build({ store }, "给妈妈打电话", null)
        assertTrue(MikaMemoryForRun.stillFresh(held, { store }))
        store = emptyList()
        assertFalse("a held block whose id is gone must be dropped", MikaMemoryForRun.stillFresh(held, { store }))
        val next = MikaMemoryForRun.build({ store }, "给妈妈打电话", null)
        assertTrue(next.isEmpty)
    }

    @Test fun theBlockIsScopedToTheAppsTask() {
        val pinned = item("m1", "回答用中文", pinned = true)
        val wechatFact = item("m2", "微信里的老板叫张总", app = wechat, at = 2_000L)
        val jdFact = item("m3", "京东收货地址是小雨花园", app = jd, at = 3_000L)

        val forWechat = MikaMemoryForRun.build({ listOf(pinned, wechatFact, jdFact) }, "打开微信给张总发消息", wechat)
        assertTrue(forWechat.block.text!!.contains("微信里的老板叫张总"))
        assertFalse(forWechat.block.text!!.contains("京东收货地址"))

        val forJd = MikaMemoryForRun.build({ listOf(pinned, wechatFact, jdFact) }, "在京东查收货地址", jd)
        assertTrue(forJd.block.text!!.contains("京东收货地址"))
        assertFalse(forJd.block.text!!.contains("微信里的老板"))
    }

    @Test fun theTraceNamesIdsAndLengthNotTheOwnersSentence() {
        val memory = MikaMemoryForRun.build({ listOf(item("m1", "周末喜欢喝茶拿铁", pinned = true)) }, "周末喝什么", null)
        val line = MikaMemoryForRun.traceLine(memory)!!
        assertTrue(line.startsWith("memory ids=1 chars="))
        assertFalse("the trace is a file; the owner's sentence must not be in it", line.contains("茶拿铁"))
    }

    @Test fun theMatchTextIsTheResolvedGoalNotTheLastNoun() {
        val goal = MikaGoalPinning.Goal(
            title = "京东查询 m6mini 价格", app = "京东", pkg = jd,
            steps = listOf("打开京东", "搜索 m6mini"),
            owner = "m6mini",
        )
        val folded = MikaMemoryPinning.goalText(goal)
        assertTrue(folded.contains("京东"))
        assertTrue(folded.contains("价格"))
        val fact = item("m1", "京东的价格在商品页看", app = null)
        val withGoal = MikaMemoryForRun.build({ listOf(fact) }, folded, jd)
        assertTrue("the resolved goal must find the fact", withGoal.block.text!!.contains("京东的价格在商品页看"))
        val bareNoun = MikaMemoryForRun.build({ listOf(fact) }, "m6mini", jd)
        assertTrue("a bare noun alone would have to rely on the app scope only", bareNoun.block.text == null)
    }
}
