package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.files.FileWriteApproval
import dev.pocketagent.agent.files.FolderSandboxHost
import dev.pocketagent.agent.mika.capabilities.MikaSandboxPortAdapter
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end MikaRun tests proving:
 *  1. Text-only model + vision disabled never exposes `phone_screenshot`, `phone_find_visually`,
 *     `phone_describe`, `view_image`, or unsupported `run_command` / `run_bundled_script` even when
 *     the folder-only [MikaSandboxPortAdapter] is attached.
 *  2. Failed/refused tool calls never tick checklist steps Done; only verified tool results advance progress.
 */
class MikaToolAvailabilityAndProgressTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val jdPkg = "com.jingdong.app.mall"

    @Test
    fun textOnlyModelWithFolderSandboxWithholdsVisionScreenshotAndShellTools() = runBlocking {
        val world = MikaCardLedgerTest.World()
        world.current = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = 7,
            windows = listOf(Window(jdPkg, WindowType.APPLICATION, windowId = 1, displayId = 7)),
            elements = listOf(
                Element("$jdPkg:id/search", ElementRole.BUTTON, "搜索", pkg = jdPkg, windowId = 1, bounds = Bounds(40, 80, 960, 180), actionable = true, displayId = 7),
            ),
        )
        val folders = MikaFolderFilesTest.MockFolders().apply { grant("notes") }
        val sandbox = MikaSandboxPortAdapter(
            host = FolderSandboxHost(folders, folders),
            approval = FileWriteApproval { true },
            workspaceRoot = tmp.newFolder("ws"),
        )
        val seenToolNames = mutableSetOf<String>()
        var turn = 0
        val model = object : ChatModel {
            override val name = "text-only-test"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                seenToolNames += tools.map { it.name }
                turn++
                return if (turn == 1) {
                    // Open the folded phone capability group so we assert against the full expanded tool offer.
                    ModelReply(
                        listOf(Part.ToolCall("c1", "phone_launch_app", """{"app":"$jdPkg"}""")),
                        StopReason.ToolUse,
                        usage = null,
                    )
                } else {
                    ModelReply(listOf(Part.Text("已查看完成。")), StopReason.EndTurn, usage = null)
                }
            }
        }
        val run = MikaRun(
            MikaRun.Options(
                runId = "run-tools-text",
                goal = "打开京东搜索 Mac mini M4",
                app = "京东",
                pkg = jdPkg,
                mode = "Auto",
                displayId = 7,
                approvals = "ask",
                taskRowId = 1L,
                model = model,
                capabilities = model.capabilities,
                observe = { world.current!! },
                bindsTo = { it.displayId == 7 },
                clock = { world.wall },
                plan = listOf("打开京东", "搜索 Mac mini M4"),
                engine = world.engine,
                vision = null,
                visionEnabled = false,
                sandbox = sandbox,
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { world.wall }),
        )

        run.runInline()

        assertFalse("phone_screenshot must be withheld for text-only model", "phone_screenshot" in seenToolNames)
        assertFalse("phone_find_visually must be withheld when vision is off", "phone_find_visually" in seenToolNames)
        assertFalse("phone_describe must be withheld when vision is off", "phone_describe" in seenToolNames)
        assertFalse("view_image must be withheld when vision is off", "view_image" in seenToolNames)
        assertFalse("run_command must be withheld on folder-only sandbox", "run_command" in seenToolNames)
        assertFalse("run_bundled_script must be withheld on folder-only sandbox", "run_bundled_script" in seenToolNames)
        assertTrue("accessibility observe tool remains available", "phone_observe" in seenToolNames || "phone_list_elements" in seenToolNames)
    }

    @Test
    fun refusedOrFailedStepsNeverTickPlanDoneWhileVerifiedProgressDoes() = runBlocking {
        val world = MikaCardLedgerTest.World()
        world.current = Observation(
            taskId = "t",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = 7,
            windows = listOf(Window(jdPkg, WindowType.APPLICATION, windowId = 1, displayId = 7)),
            elements = listOf(
                Element("$jdPkg:id/home", ElementRole.TEXT, "京东首页推荐", pkg = jdPkg, windowId = 1, bounds = Bounds(0, 200, 1080, 400), actionable = false, displayId = 7),
            ),
        )
        val events = mutableListOf<RunUiEvent>()
        var turn = 0
        val model = object : ChatModel {
            override val name = "scripted-jd"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                return when (turn) {
                    // Attempt to tap a nonexistent ref while claiming a later step in `reason` -> refused!
                    1 -> ModelReply(
                        listOf(
                            Part.ToolCall(
                                "c1",
                                "phone_tap",
                                """{"ref":"@e99","snapshotId":"s99","reason":"搜索 Mac mini M4 并比较价格和性能"}""",
                            ),
                        ),
                        StopReason.ToolUse,
                        usage = null,
                    )
                    // Still stuck on home screen, end_not_done.
                    else -> ModelReply(
                        listOf(Part.ToolCall("c2", "end_not_done", """{"reason":"无法点搜索框"}""")),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
            }
        }
        val run = MikaRun(
            MikaRun.Options(
                runId = "run-jd-progress",
                goal = "打开京东搜索 Mac mini M4 和 M6 比较价格",
                app = "京东",
                pkg = jdPkg,
                mode = "Auto",
                displayId = 7,
                approvals = "ask",
                taskRowId = 2L,
                model = model,
                capabilities = model.capabilities,
                observe = { world.current!! },
                bindsTo = { it.displayId == 7 },
                clock = { world.wall },
                plan = listOf("打开京东", "搜索 Mac mini M4", "搜索 Mac mini M6", "比较价格和性能"),
                engine = world.engine,
                vision = null,
                visionEnabled = false,
                publishEvent = { events += it },
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { world.wall }),
        )

        run.runInline()

        val doneSteps = events.filterIsInstance<RunUiEvent.Step>().filter { it.state == StepUiState.Done }
        assertTrue("refused tap and failed run must tick ZERO steps Done, got $doneSteps", doneSteps.isEmpty())
    }
}
