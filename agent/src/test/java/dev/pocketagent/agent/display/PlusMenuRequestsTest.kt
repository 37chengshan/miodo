package dev.pocketagent.agent.display

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.ConversationHistory
import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.agent.displayTaskGoal
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.okhttp.RequestJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlusMenuRequestsTest {
    private class Capture : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val call = if (requests.size == 1) ToolCall("one", "tap", """{"ref":"r0"}""")
                else ToolCall("two", "done", """{"answer":"price found"}""")
            return object : PendingTurn {
                override fun await() = Turn(null, null, listOf(call), StopReason.ToolUse, null, 1)
                override fun cancel() {}
            }
        }
    }

    @Test fun theResolvedGoalAndFirstImageReachTheWireWithoutResendingImages() = runBlocking {
        val plan = AgentPlan("京东查 m6mini 价格", "京东", "com.jingdong.app.mall", "", "",
            listOf("打开京东", "搜索 m6mini", "查看商品价格"))
        val rows = listOf(Row.User(1, "在京东查一下价格："), Row.Assistant(2, "要查哪件商品？"), Row.User(3, "m6mini"))
        val goal = displayTaskGoal(plan, "m6mini", ConversationHistory.recent(rows), "zh")
        for (word in listOf("京东", "m6mini", "搜索", "要查哪件商品")) assertTrue(goal.contains(word))
        val system = ModelPrompts.displayLoopSystem("zh")
        assertTrue(system.contains("先当作关键词"))
        assertTrue(system.contains("先点可编辑输入框"))
        assertTrue(system.contains("说明你的理解和查到的结果"))

        val options = RunOptions(attachments = listOf(
            OutgoingAttachment("photo.jpg", "image/jpeg", byteArrayOf(1, 2, 3)),
            OutgoingAttachment("notes.txt", "text/plain", "reference".toByteArray()),
        ))
        val plannerMessages = LlmPlanner.plannerMessages("zh", "看图", attachments = options.attachments)
        assertTrue((plannerMessages.last() as Message.User).parts.any { it is Part.Image })
        val capture = Capture()
        val model = ModelDisplayPlanner(capture, "fake", "zh", attachments = options.attachments)
        val nodes = listOf(PlanningNode("r0", ElementRole.BUTTON, "可口可乐330ml24瓶"))
        assertTrue(model.next(goal, nodes, emptyList()) is DisplayTool.Tap)
        assertTrue(model.next(goal, nodes, listOf("搜索")) is DisplayTool.Done)
        assertEquals(2, capture.requests.size)
        assertTrue(RequestJson.encode(capture.requests.first()).contains("image_url"))
        assertFalse(RequestJson.encode(capture.requests.last()).contains("image_url"))
        assertTrue(RequestJson.encode(capture.requests.last()).contains("notes.txt"))
    }

    @Test fun toolActivityDistinguishesWaitingRefusalAndRefresh() {
        assertEquals(dev.pocketagent.agent.ToolActivityState.NeedsOwner, DisplayStepResult.AskUser("choose").activityState())
        assertEquals(dev.pocketagent.agent.ToolActivityState.Refused, DisplayStepResult.InvalidRef.activityState())
        assertEquals(dev.pocketagent.agent.ToolActivityState.Refresh, DisplayStepResult.Refresh.activityState())
    }
}
