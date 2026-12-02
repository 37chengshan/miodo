package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for t4-vision (12-02): the final user-facing reply leaked
 * 「用来调用工具的步骤已经结束，桌面和壁纸都没有改动。」 at the end of a wallpaper description.
 *
 * Verifies both layers of the fix:
 * 1. Prompt guidance forbids mentioning internal tool calls / execution steps in final answers.
 * 2. [FinalAnswerSanitizer] and [MikaRun] strip leaked tool/step meta-chatter without losing
 *    factual user-facing confirmation or harming legitimate mentions of "工具"/"步骤" and Markdown.
 */
class FinalAnswerSanitizerTest {

    @Test
    fun stripsExactT4VisionLeakedClauseWhileKeepingNoModificationConfirmation() {
        val raw = """
            已经打开了设置中的「壁纸与样式」页面，并查看了锁屏和主屏幕两边的壁纸预览（只查看，没有做任何修改）。
            现在的壁纸是同一张深色抽象风格的图：主体为接近黑色、带一点深蓝调的深色背景，左上方有一道柔和的浅蓝色到白色的流云状渐变弧形，从左上角斜向下延伸。深色区域里还能隐约看到淡淡的浅蓝色曲线或波纹纹理，整体像是夜色天空被微光照亮的抽象画面。
            用来调用工具的步骤已经结束，桌面和壁纸都没有改动。
        """.trimIndent()

        val cleaned = FinalAnswerSanitizer.sanitize(raw)

        assertFalse("must strip leaked tool/step clause: $cleaned", cleaned.contains("用来调用工具"))
        assertFalse("must not mention 调用工具: $cleaned", cleaned.contains("调用工具"))
        assertFalse("must not mention 步骤已经结束: $cleaned", cleaned.contains("步骤已经结束"))
        assertTrue("must preserve wallpaper description: $cleaned", cleaned.contains("主体为接近黑色、带一点深蓝调的深色背景"))
        assertTrue("must preserve user-facing confirmation: $cleaned", cleaned.contains("桌面和壁纸都没有改动。"))
        assertEquals(
            """
            已经打开了设置中的「壁纸与样式」页面，并查看了锁屏和主屏幕两边的壁纸预览（只查看，没有做任何修改）。
            现在的壁纸是同一张深色抽象风格的图：主体为接近黑色、带一点深蓝调的深色背景，左上方有一道柔和的浅蓝色到白色的流云状渐变弧形，从左上角斜向下延伸。深色区域里还能隐约看到淡淡的浅蓝色曲线或波纹纹理，整体像是夜色天空被微光照亮的抽象画面。
            桌面和壁纸都没有改动。
            """.trimIndent(),
            cleaned,
        )
    }

    @Test
    fun stripsChineseAndEnglishToolStepMetaVariantsAndInlineToolNames() {
        val cases = listOf(
            "壁纸为深蓝渐变抽象风。\n用来调用工具的步骤已经结束。" to "壁纸为深蓝渐变抽象风。",
            "桌面和壁纸都没有改动，用来调用工具的步骤已经结束。" to "桌面和壁纸都没有改动。",
            "已查看壁纸页面，本次工具调用已完成，桌面没有改动。" to "已查看壁纸页面，桌面没有改动。",
            "现在不再调用任何工具，当前字体大小为 100%。" to "当前字体大小为 100%。",
            "壁纸为深蓝色（工具调用已结束）。" to "壁纸为深蓝色。",
            "工具调用已完成：壁纸为深蓝抽象风格。" to "壁纸为深蓝抽象风格。",
            "已执行 phone_screenshot。壁纸左上方有浅蓝色流云渐变。" to "壁纸左上方有浅蓝色流云渐变。",
            "我通过 phone_describe 工具确认壁纸为深蓝底色。" to "我确认壁纸为深蓝底色。",
            "The wallpaper is dark blue. Tool calling steps have ended. Nothing was changed." to "The wallpaper is dark blue. Nothing was changed.",
            "All tools are closed. No more tool calls needed. Font size is 100%." to "Font size is 100%.",
        )

        for ((input, expected) in cases) {
            val actual = FinalAnswerSanitizer.sanitize(input)
            assertEquals("sanitizing: $input", expected, actual)
            assertFalse("no 调用工具 leak in '$actual'", actual.contains("调用工具"))
            assertFalse("no 工具调用 leak in '$actual'", actual.contains("工具调用"))
            assertFalse("no phone_ tool name leak in '$actual'", actual.contains("phone_"))
            assertFalse("no English tool-closed leak in '$actual'", actual.lowercase().contains("tool call"))
        }
    }

    @Test
    fun preservesLegitimateMentionsOfToolsStepsAndMarkdownTables() {
        val userGuide = """
            请按以下步骤手动更换壁纸：
            1. 打开设置中的「壁纸与样式」。
            2. 选择你喜欢的图片并点击应用。
        """.trimIndent()
        assertEquals(userGuide, FinalAnswerSanitizer.sanitize(userGuide))

        val appListAndSetting = "手机已安装清理工具和开发者工具。设置中的「开发者工具」当前已关闭，本次未做修改。"
        assertEquals(appListAndSetting, FinalAnswerSanitizer.sanitize(appListAndSetting))

        val markdownTable = """
            ### 核心结论
            **日常办公选 Mac mini M4（3,899 元）性价比最高**[1]。

            ### 对比一览
            | 型号 | 单核 | 多核 |
            | --- | --- | --- |
            | Mac mini M4 | 3800 [2] | 14900 [2] |

            ### 信息来源
            - [1] 京东 App 内实查
            - [2] [Geekbench 6](https://example.com/gb6)
        """.trimIndent()
        assertEquals(markdownTable, FinalAnswerSanitizer.sanitize(markdownTable))
    }

    @Test
    fun fallsBackSafelyInsteadOfReturningBlankWhenWholeReplyIsMetaChatter() {
        val raw = "用来调用工具的步骤已经结束。"
        assertEquals(raw, FinalAnswerSanitizer.sanitize(raw))
    }

    @Test
    fun structuredSummaryPromptExplicitlyForbidsToolAndStepChatterForAllTasks() {
        val guidance = StructuredSummaryPrompt.forRun(hasWebSearch = false)
        assertTrue("must state universal user-facing baseline", guidance.contains("所有任务均须遵守"))
        assertTrue("must forbid leaked tool/step phrasing", guidance.contains("用来调用工具的步骤已经结束"))
        assertTrue("must forbid tool names like phone_screenshot", guidance.contains("phone_screenshot"))
    }

    @Test
    fun mikaRunSanitizesFinalAnswerInBothFinishedRecordAndUiEndedEvent() = runBlocking {
        val leakedReply = """
            已经查看了锁屏和主屏幕壁纸预览。
            壁纸为深蓝偏黑底色配左上角浅蓝流云渐变。
            用来调用工具的步骤已经结束，桌面和壁纸都没有改动。
        """.trimIndent()

        var capturedSystemPrompt = ""
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 16_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                capturedSystemPrompt = system
                return ModelReply(listOf(Part.Text(leakedReply)), StopReason.EndTurn, null)
            }
        }

        val obs = Observation(
            taskId = "t-vision",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = 13,
            windows = listOf(Window("com.google.android.apps.wallpaper", WindowType.APPLICATION, windowId = 380, displayId = 13)),
            elements = listOf(
                Element(
                    ref = "@e1",
                    role = ElementRole.TEXT,
                    label = "壁纸与样式",
                    pkg = "com.google.android.apps.wallpaper",
                    windowId = 380,
                    bounds = Bounds(40, 100, 600, 180),
                    actionable = false,
                    displayId = 13,
                ),
            ),
        )

        val published = mutableListOf<RunUiEvent>()
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-vision-clean",
                goal = "打开设置里的壁纸页面，描述现在的壁纸画面。只看，不要修改。",
                app = "设置",
                pkg = "com.android.settings",
                mode = "Auto",
                displayId = 13,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = model.capabilities,
                observe = { obs },
                bindsTo = { it.displayId == 13 },
                engine = buildEngine("t-vision", "com.android.settings", obs),
                publishEvent = { published += it },
            ),
            TaskRunLedger(clock = { 1_000L }),
        ).runInline()

        assertTrue("system prompt must forbid tool/step leak", capturedSystemPrompt.contains("never mention internal mechanics"))
        assertTrue("run must succeed: ${finished.status}", finished.status is com.wangzan101.mika.core.agent.TaskState.Succeeded)

        val answer = finished.answer.orEmpty()
        assertFalse("Finished.answer must not contain 工具: $answer", answer.contains("工具"))
        assertFalse("Finished.answer must not contain 步骤: $answer", answer.contains("步骤"))
        assertTrue("Finished.answer must keep wallpaper description: $answer", answer.contains("深蓝偏黑底色"))
        assertTrue("Finished.answer must keep no-change confirmation: $answer", answer.contains("桌面和壁纸都没有改动。"))

        val ended = published.filterIsInstance<RunUiEvent.Ended>().single()
        assertEquals("RunUiEvent.Ended.answer must match sanitized Finished.answer", answer, ended.answer)
    }

    private fun buildEngine(taskId: String, pkg: String, obs: Observation): ApprovalEngine = ApprovalEngine(
        config = EngineConfig(
            taskId = taskId,
            recipientRef = "$pkg:id/recipient",
            ownPackage = "dev.pocketagent.appui.proto",
            targetPackage = pkg,
            epoch = 1L,
            displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
        ),
        observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = obs
        },
        inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
                override val description: String = request.actionId
            })

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "ok")
            }
        },
        authenticator = object : Authenticator {
            override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
        },
        clock = object : Clock {
            override fun now(): Long = 1_000L
            override fun elapsedRealtime(): Long = 1_000L
        },
        store = InMemoryJournalStore(),
    )
}
