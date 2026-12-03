package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.uistate.ScreenJson
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.UiTreeJson
import com.wangzan101.mika.core.uistate.UiTreeNode
import com.wangzan101.mika.core.uistate.UiWindowTree
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 速度、Token 压缩（compactContext）与按需工具加载（load_tool_guide）核心回归单测。 */
class CompactContextSpeedTest {

    private var seq = 0
    private fun call(name: String, args: String = "{}") = Part.ToolCall("cc${++seq}", name, args)
    private fun tools(c: Part.ToolCall) = ModelReply(listOf(c), StopReason.ToolUse, null)
    private fun finish() = com.wangzan101.mika.core.testing.answerReply("done")

    private fun uiEl(
        ref: String,
        role: String,
        name: String,
        bounds: List<Int>,
        clickable: Boolean = false,
        resourceId: String? = null,
        hint: Boolean = false,
    ) = UiElement(
        ref = ref,
        role = role,
        name = name,
        centerX = (bounds[0] + bounds[2]) / 2,
        centerY = (bounds[1] + bounds[3]) / 2,
        bounds = bounds,
        resourceId = resourceId,
        clickable = clickable,
        editable = false,
        scrollable = false,
        hint = hint,
    )

    private class RecordingModel(vararg script: ModelReply) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        private val queue = ArrayDeque(script.toList())
        val systems = mutableListOf<String>()
        val requests = mutableListOf<List<Message>>()
        val toolDefs = mutableListOf<List<ToolSpec>>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            systems += system
            requests += messages
            toolDefs += tools
            return queue.removeFirst()
        }
    }

    private fun screenWith(snap: ScreenSnapshot): ScreenPort {
        val delegate = FakeScreen()
        return object : ScreenPort by delegate {
            private var n = 0
            override suspend fun snapshot(): ScreenSnapshot {
                n++
                return snap.copy(snapshotId = "snap$n")
            }

            override suspend fun peek(): ScreenSnapshot = snap.copy(snapshotId = "peek")
        }
    }

    @Test
    fun speedFlagsParseAndDescribeCompactContext() {
        val parsed = SpeedFlags.parse("inlineScreen,tablesAtBirth,compactContext")
        assertTrue(parsed.inlineScreen)
        assertTrue(parsed.tablesAtBirth)
        assertTrue(parsed.compactContext)
        assertTrue("compactContext" in parsed.describe())
    }

    @Test
    fun compactElementTablePacksMixedOptionalKeysIntoOneSlimTable() {
        val elems = (1..25).map { i ->
            uiEl(
                ref = "@e$i",
                role = if (i % 2 == 0) "button" else "text",
                name = "条目 $i 详情",
                bounds = listOf(40, 100 + i * 70, 960, 160 + i * 70),
                clickable = i % 2 == 0,
                resourceId = if (i % 3 == 0) "com.demo:id/item_$i" else null,
                hint = i == 1,
            )
        }
        val snap = ScreenSnapshot("p1", "com.demo", elems, 1080, 2400)
        val rawObj = buildJsonObject {
            put("ok", true)
            put("snapshotId", "p1")
            put("currentApp", "com.demo")
            put("elements", ScreenJson.elements(snap, 200).first)
        }
        val rawStr = rawObj.toString()
        val normalPacked = ScreenElementTable.text(rawObj, enabled = true, compact = false)
        val compactPacked = ScreenElementTable.text(rawObj, enabled = true, compact = true)

        assertTrue("compact table must contain elementTables", "\"elementTables\"" in compactPacked)
        assertTrue("compact table must use xy array instead of center object", "\"xy\"" in compactPacked && "\"center\"" !in compactPacked)
        assertTrue(
            "compact table (${compactPacked.length}) must be significantly smaller than raw (${rawStr.length}) and normal (${normalPacked.length})",
            compactPacked.length < rawStr.length * 0.65 && compactPacked.length < normalPacked.length,
        )
    }

    @Test
    fun compactWindowsPrunesWrapperContainersAndKeepsInteractiveNodes() {
        val b = listOf(0, 0, 999, 999)
        val deepTree = UiWindowTree(
            id = 1, type = "app", layer = 0, title = "Home", packageName = "com.demo", active = true, focused = true,
            nodes = listOf(
                UiTreeNode(
                    role = "container",
                    bounds = b,
                    children = listOf(
                        UiTreeNode(
                            role = "container",
                            bounds = b,
                            children = listOf(
                                UiTreeNode(role = "container", bounds = b), // 纯空壳：应删掉
                                UiTreeNode(role = "button", bounds = listOf(10, 10, 200, 100), ref = "@e1", clickable = true),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val snap = ScreenSnapshot("p1", "com.demo", emptyList(), 1080, 2400, windows = listOf(deepTree))
        val full = UiTreeJson.windows(snap).toString()
        val compact = UiTreeJson.compactWindows(snap).toString()
        assertTrue("interactive node @e1 must remain: $compact", "\"@e1\"" in compact)
        assertTrue("compact tree (${compact.length}) must be much shorter than full (${full.length})", compact.length < full.length * 0.6)
    }

    @Test
    fun currentViewDoesNotDoubleReadScreen() = runTest {
        var peekCalls = 0
        var snapCalls = 0
        val delegate = FakeScreen()
        val screen = object : ScreenPort by delegate {
            override suspend fun peek(): ScreenSnapshot {
                peekCalls++
                return delegate.peek()
            }

            override suspend fun snapshot(): ScreenSnapshot {
                snapCalls++
                return delegate.snapshot()
            }
        }
        val td = toolDispatcher(screen, visionEnabled = true, adaptiveVision = true, compactContext = true)
        val glance = td.lookNow()
        assertTrue(glance != null)
        assertEquals("currentView must not call peek() before observe()", 0, peekCalls)
        assertEquals("currentView must read the screen exactly once", 1, snapCalls)
    }

    @Test
    fun compactContextSlashesPromptAndRollingPrunesOldScreens() = runTest {
        val elems = (1..20).map { i ->
            uiEl("@e$i", "button", "按钮 $i", listOf(20, i * 80, 900, i * 80 + 60), clickable = true)
        }
        val snap = ScreenSnapshot("p1", "com.demo", elems, 1080, 2400)

        val normalModel = RecordingModel(
            tools(call("phone_launch_app", """{"package":"com.demo"}""")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            finish(),
        )
        AgentLoop(
            normalModel,
            toolDispatcher(screenWith(snap), inlineScreen = true, adaptiveVision = true, compactContext = false),
            "BASE",
            flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, compactContext = false),
        ).run("查看 com.demo")

        val compactModel = RecordingModel(
            tools(call("phone_launch_app", """{"package":"com.demo"}""")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            tools(call("phone_observe")),
            finish(),
        )
        AgentLoop(
            compactModel,
            toolDispatcher(screenWith(snap), inlineScreen = true, adaptiveVision = true, compactContext = true),
            "BASE",
            flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, compactContext = true),
        ).run("查看 com.demo")

        val normalLastSys = normalModel.systems.last()
        val compactLastSys = compactModel.systems.last()
        assertTrue(
            "compact system prompt (${compactLastSys.length}) must be <50% of normal (${normalLastSys.length})",
            compactLastSys.length < normalLastSys.length * 0.5,
        )

        val normalDescChars = normalModel.toolDefs.last().sumOf { it.description.length }
        val compactDescChars = compactModel.toolDefs.last().sumOf { it.description.length }
        val normalToolChars = normalModel.toolDefs.last().sumOf { it.description.length + it.parametersJsonSchema.length }
        val compactToolChars = compactModel.toolDefs.last().sumOf { it.description.length + it.parametersJsonSchema.length }
        assertTrue(
            "compact tool descriptions ($compactDescChars) must be <50% of normal ($normalDescChars)",
            compactDescChars < normalDescChars * 0.5,
        )
        assertTrue(
            "compact tool specs ($compactToolChars) must be shorter than normal ($normalToolChars)",
            compactToolChars < normalToolChars * 0.85,
        )

        val lastCompactMsgs = compactModel.requests.last()
        val omittedCount = lastCompactMsgs.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().count { HistoryPruner.OMITTED in it.content }
        val fullTablesCount = lastCompactMsgs.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().count {
            "\"elementTables\":{" in it.content || "\"elementTables\":[" in it.content || "\"elements\":[" in it.content
        }
        assertTrue("older screens must be pruned in compactContext (omitted=$omittedCount)", omittedCount >= 3)
        assertTrue(
            "recent ${ModelCaller.COMPACT_KEEP_SCREENS} screen rounds stay expanded for cross-screen comparison (fullTables=$fullTablesCount)",
            fullTablesCount in 1..ModelCaller.COMPACT_KEEP_SCREENS,
        )

        val normalHistTokens = TokenEstimate.of(normalModel.requests.last())
        val compactHistTokens = TokenEstimate.of(lastCompactMsgs)
        assertTrue(
            "compact history tokens ($compactHistTokens) must be much lower than normal ($normalHistTokens)",
            compactHistTokens < normalHistTokens * 0.65,
        )
        assertFalse("fake model should finish cleanly", compactModel.requests.isEmpty())
    }

    @Test
    fun deferredToolsLoadOnDemandViaLoadToolGuide() = runTest {
        val deferred = setOf("phone_query", "phone_find", "phone_long_press")
        val snap = ScreenSnapshot("p1", "com.demo", listOf(uiEl("@e1", "button", "OK", listOf(10, 10, 200, 100), clickable = true)), 1080, 2400)
        val td = toolDispatcher(
            screenWith(snap),
            inlineScreen = true,
            adaptiveVision = true,
            compactContext = true,
            deferredTools = deferred,
        )
        val model = RecordingModel(
            tools(call("phone_launch_app", """{"package":"com.demo"}""")),
            tools(call("load_tool_guide", """{"topic":"advanced_read,guide:phone_full"}""")),
            finish(),
        )
        AgentLoop(
            model,
            td,
            "BASE",
            flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, compactContext = true),
        ).run("查看 com.demo")

        val step1Tools = model.toolDefs[0].map { it.name }.toSet()
        val step2Tools = model.toolDefs[1].map { it.name }.toSet()
        val step3Tools = model.toolDefs[2].map { it.name }.toSet()
        assertTrue("load_tool_guide must be offered in compact deferred mode", "load_tool_guide" in step1Tools)
        assertFalse("deferred phone_query must be withheld initially", "phone_query" in step2Tools)
        assertTrue("load_tool_guide must dynamically activate phone_query on next turn", "phone_query" in step3Tools)
        assertTrue("load_tool_guide must dynamically activate phone_find on next turn", "phone_find" in step3Tools)
        assertFalse("unrequested phone_long_press stays deferred", "phone_long_press" in step3Tools)
        assertTrue("system prompt includes On-Demand index", "load_tool_guide" in model.systems[0] && "advanced_read" in model.systems[0])
        val guideResult = model.requests[2].flatMap { it.parts }.filterIsInstance<Part.ToolResult>().last().content
        assertTrue("load_tool_guide returns full guide body", "guide:phone_full" in guideResult && "### phone_query" in guideResult)
    }
}
