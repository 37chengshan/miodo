package dev.pocketagent.appui.gate

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppAnswer
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.trigger.ScheduledTasks
import dev.pocketagent.trigger.PlanDraft
import dev.pocketagent.trigger.PlanRepeat
import dev.pocketagent.trigger.ScheduleEditor
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerSnapshot
import dev.pocketagent.trigger.TriggerWindow
import dev.pocketagent.trigger.TriggerWindowState
import dev.pocketagent.trigger.formatPlanEditorTime
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ApprovalCard
import dev.pocketagent.appui.ui.BarPhase
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.Chats
import dev.pocketagent.appui.ui.Composer
import dev.pocketagent.appui.ui.DrawerHost
import dev.pocketagent.appui.ui.DrawerPanel
import dev.pocketagent.appui.ui.IosType
import dev.pocketagent.appui.ui.LiveCapsule
import dev.pocketagent.appui.ui.LiveMiniWindow
import dev.pocketagent.appui.ui.LiveStatus
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalSimulatedImeBottom
import dev.pocketagent.appui.ui.MiodoTheme
import dev.pocketagent.appui.ui.RecordingBar
import dev.pocketagent.appui.ui.SavedChat
import dev.pocketagent.appui.ui.SettingsScreen
import dev.pocketagent.appui.ui.Space
import dev.pocketagent.appui.ui.PlanEditorPage
import dev.pocketagent.appui.ui.VoiceCallContent
import dev.pocketagent.appui.ui.Welcome
import dev.pocketagent.appui.ui.SchedulesPage
import dev.pocketagent.appui.ui.formatPlanPreview
import dev.pocketagent.appui.ui.rememberNames
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.scheduleAppLabel
import dev.pocketagent.appui.ui.shortcuts
import dev.pocketagent.appui.ui.stepBadgeColors
import dev.pocketagent.appui.ui.taskCardSubtitle
import dev.pocketagent.appui.ui.tint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F9 UI Direction verification screenshots & dark-mode theme/contrast regression gate:
 * Shares [MiodoTheme] with `MainActivity` so LocalTint + LocalGlassPalette + PressIndication never drift.
 *
 * Writes PNGs into `build/gate-shots/direction-*.png` at 411dp small-screen width.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class DirectionGateShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setup() {
        Shaders.enabled = false
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        ctx.getSharedPreferences("names", 0)
            .edit()
            .putString("user", "tt")
            .putBoolean("asked", true)
            .commit()
        // Ensure model key starts unset so Settings honesty gates always test incomplete state.
        ctx.getSharedPreferences("llm", 0).edit().clear().commit()
    }

    private class StaticSession(rows: List<Row> = emptyList(), waiting: Waiting? = null) : AgentSession {
        override val state: StateFlow<AgentUiState> = MutableStateFlow(AgentUiState(rows = rows, waiting = waiting))
        override fun send(text: String) {}
        override fun approveCrossApp(requestId: String) = CrossAppAnswer.Stale
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}
        override fun reset() {}
        override fun restore(rows: List<Row>) = false
        override fun close() {}
        override fun quoteLast(quote: Quote) {}
    }

    private fun capture(name: String): Bitmap {
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$name.png").outputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return bmp
    }

    private data class RegionStats(val mean: Double, val min: Double, val max: Double)

    private fun sampleRegion(bmp: Bitmap, x0Frac: Float, y0Frac: Float, x1Frac: Float, y1Frac: Float): RegionStats {
        val x0 = (bmp.width * x0Frac).toInt().coerceIn(0, bmp.width - 1)
        val y0 = (bmp.height * y0Frac).toInt().coerceIn(0, bmp.height - 1)
        val x1 = (bmp.width * x1Frac).toInt().coerceIn(x0 + 1, bmp.width)
        val y1 = (bmp.height * y1Frac).toInt().coerceIn(y0 + 1, bmp.height)
        var sum = 0.0
        var minL = 1.0
        var maxL = 0.0
        var count = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val p = bmp.getPixel(x, y)
                val luma = (0.2126 * AndroidColor.red(p) + 0.7152 * AndroidColor.green(p) + 0.0722 * AndroidColor.blue(p)) / 255.0
                sum += luma
                if (luma < minL) minL = luma
                if (luma > maxL) maxL = luma
                count++
            }
        }
        return RegionStats(if (count == 0) 0.0 else sum / count, minL, maxL)
    }

    /**
     * Verifies dark chrome stays dark (no white-block fallback) AND foreground icons inside
     * the top-bar glass buttons maintain clear luminance contrast against their dark surface.
     */
    private fun assertDarkChromeContrast(bmp: Bitmap, scene: String) {
        val topLeft = sampleRegion(bmp, 0.03f, 0.005f, 0.17f, 0.09f)
        val topRight = sampleRegion(bmp, 0.83f, 0.005f, 0.97f, 0.09f)
        val composer = sampleRegion(bmp, 0.18f, 0.88f, 0.78f, 0.96f)

        assertTrue("$scene top-left glass surface is too bright: mean=${topLeft.mean}", topLeft.mean < 0.35)
        assertTrue("$scene top-right glass surface is too bright: mean=${topRight.mean}", topRight.mean < 0.35)
        assertTrue("$scene composer surface is too bright: mean=${composer.mean}", composer.mean < 0.35)

        val leftSpread = topLeft.max - topLeft.min
        val rightSpread = topRight.max - topRight.min
        assertTrue("$scene top-left icon lacks foreground/background contrast: spread=$leftSpread (min=${topLeft.min}, max=${topLeft.max})", leftSpread > 0.45)
        assertTrue("$scene top-right icon lacks foreground/background contrast: spread=$rightSpread (min=${topRight.min}, max=${topRight.max})", rightSpread > 0.45)
    }

    private fun renderHome(dark: Boolean, shot: String, fontScale: Float = 1f): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val baseDensity = LocalDensity.current
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(
                    LocalNames provides rememberNames(),
                    LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                ) {
                    ChatPage(StaticSession(), "zh", null)
                }
            }
        }
        return capture(shot)
    }

    private fun renderChatTask(dark: Boolean, shot: String): Bitmap {
        val now = System.currentTimeMillis()
        val task = Row.Task(
            id = 2L,
            title = "查看当前连接的 Wi-Fi",
            app = "设置",
            pkg = "com.android.settings",
            steps = listOf(
                Step("打开设置", StepState.Done),
                Step("进入网络与互联网", StepState.Current),
            ),
            upcoming = listOf("读取当前 Wi-Fi 名称"),
            state = TaskState.Running,
            startedAt = now - 8_000L,
        )
        val rows = listOf(
            Row.User(1L, "打开设置看看连的是哪个 Wi-Fi", at = now - 10_000L),
            task,
            Row.Assistant(3L, "正在为你查看 **设置** 中的 Wi-Fi 状态。"),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    ChatPage(StaticSession(rows), "zh", null)
                }
            }
        }
        return capture(shot)
    }

    private fun renderSettings(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    SettingsScreen(onClose = {}, onWelcome = {})
                }
            }
        }
        return capture(shot)
    }

    private fun renderApproval(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    Box(
                        Modifier.fillMaxSize().background(tint.page).padding(vertical = Space.xxl),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        ApprovalCard(
                            Waiting.Approve("微信", "小雨", "我今晚七点到家", send = true),
                            deny = {},
                            allow = {},
                        )
                    }
                }
            }
        }
        return capture(shot)
    }

    private fun renderDrawer(dark: Boolean, shot: String): Bitmap {
        val now = System.currentTimeMillis()
        val chats = Chats().apply {
            list.add(SavedChat(1L, "帮我看看当前连的是哪个 Wi-Fi", now - 120_000L, listOf(Row.User(1L, "帮我看看当前连的是哪个 Wi-Fi"))))
            list.add(SavedChat(2L, "用微信告诉小雨我七点到家", now - 86_400_000L, listOf(Row.User(2L, "用微信告诉小雨我七点到家"))))
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    DrawerPanel(chats, onPick = {}, onNew = {}, onDelete = {}, onSettings = {}, onSchedules = {})
                }
            }
        }
        return capture(shot)
    }

    private fun renderLive(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    Column(
                        Modifier.fillMaxSize().background(tint.page).padding(Space.xl),
                        verticalArrangement = Arrangement.spacedBy(Space.xl),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LiveCapsule(LiveStatus(step = "正在查看网络设置", needsYou = false), onExpand = {})
                        LiveCapsule(LiveStatus(step = "需要你确认", needsYou = true), onExpand = {})
                        LiveMiniWindow(
                            frame = null,
                            status = LiveStatus(step = "正在查看网络设置", needsYou = false),
                            onOpen = {},
                            onCollapse = {},
                        )
                    }
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionHomeLight() {
        renderHome(dark = false, shot = "direction-home-light")
    }

    @Test fun directionHomeDark() {
        val bmp = renderHome(dark = true, shot = "direction-home-dark")
        assertDarkChromeContrast(bmp, "direction-home-dark")
    }

    @Test fun directionHome2x() {
        renderHome(dark = false, shot = "direction-home-2x", fontScale = 2f)
    }

    @Test fun directionChatTaskLight() {
        renderChatTask(dark = false, shot = "direction-chat-task-light")
    }

    @Test fun directionChatTaskDark() {
        val bmp = renderChatTask(dark = true, shot = "direction-chat-task-dark")
        assertDarkChromeContrast(bmp, "direction-chat-task-dark")
    }

    private fun renderVoice(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    VoiceCallContent(
                        state = CallUi.Speaking("好的，我这就帮你打开设置看一下当前连接的 Wi-Fi。"),
                        level = { 0.45f },
                        muted = false,
                        onMute = {},
                        onEnd = {},
                        onAllow = {},
                        onDeny = {},
                        onRetry = {},
                    )
                }
            }
        }
        return capture(shot)
    }

    private fun assertSettingsHonestIncomplete(readyLabel: String, missingSub: String) {
        assertTrue(
            "Settings status card must not show '$readyLabel' when model key is unset",
            compose.onAllNodesWithText(readyLabel, substring = true).fetchSemanticsNodes().isEmpty(),
        )
        compose.onNodeWithText(missingSub, substring = true).assertExists()
    }

    private fun renderWelcome(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    Welcome(onDone = {}, openModel = {})
                }
            }
        }
        return capture(shot)
    }

    private fun renderDrawerDrag(dark: Boolean, shot: String): Bitmap {
        val now = System.currentTimeMillis()
        val chats = Chats().apply {
            list.add(SavedChat(1L, "帮我看看当前连的是哪个 Wi-Fi", now - 120_000L, listOf(Row.User(1L, "帮我看看当前连的是哪个 Wi-Fi"))))
            list.add(SavedChat(2L, "用微信告诉小雨我七点到家", now - 86_400_000L, listOf(Row.User(2L, "用微信告诉小雨我七点到家"))))
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    DrawerHost(
                        open = false,
                        onOpen = {},
                        initialProgress = 0.55f,
                        panel = { DrawerPanel(chats, onPick = {}, onNew = {}, onDelete = {}, onSettings = {}, onSchedules = {}) },
                    ) {
                        ChatPage(StaticSession(), "zh", null)
                    }
                }
            }
        }
        return capture(shot)
    }

    private fun renderComposerStates(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    val backdrop = rememberLayerBackdrop()
                    Column(
                        Modifier.fillMaxSize().background(tint.page).padding(vertical = Space.xxl),
                        verticalArrangement = Arrangement.spacedBy(Space.l),
                    ) {
                        // 1. Ready to send (typed draft)
                        Composer(
                            draft = "帮我查一下今天的快递到哪了",
                            onDraft = {},
                            busy = false,
                            backdrop = backdrop,
                            attachments = emptyList(),
                            onAttach = {},
                            onRemove = {},
                            send = {},
                            stop = {},
                            talk = {},
                        )
                        // 2. Busy / sending (stop button + flowing edge)
                        Composer(
                            draft = "",
                            onDraft = {},
                            busy = true,
                            backdrop = backdrop,
                            attachments = emptyList(),
                            onAttach = {},
                            onRemove = {},
                            send = {},
                            stop = {},
                            talk = {},
                        )
                        // 3. Disabled voice-call button (voiceCallBusy)
                        Composer(
                            draft = "",
                            onDraft = {},
                            busy = false,
                            backdrop = backdrop,
                            attachments = emptyList(),
                            onAttach = {},
                            onRemove = {},
                            send = {},
                            stop = {},
                            talk = {},
                            onVoiceCall = {},
                            voiceCallBusy = "录音条正拿着麦克风",
                        )
                        // 4. Recording bar (active capture inside composer capsule)
                        Box(Modifier.padding(horizontal = Space.l).clip(RoundedCornerShape(24.dp)).background(tint.card).padding(horizontal = Space.s, vertical = Space.xs)) {
                            RecordingBar(
                                phase = BarPhase.Recording(elapsedMs = 12_000L, level = 0.65f),
                                onDelete = {},
                                onStop = {},
                                onSend = {},
                                onSettings = {},
                            )
                        }
                        // 5. Recording bar (permission / failure state inside composer capsule)
                        Box(Modifier.padding(horizontal = Space.l).clip(RoundedCornerShape(24.dp)).background(tint.card).padding(horizontal = Space.s, vertical = Space.xs)) {
                            RecordingBar(
                                phase = BarPhase.Failed("没有麦克风权限", needsSettings = true),
                                onDelete = {},
                                onStop = {},
                                onSend = {},
                                onSettings = {},
                            )
                        }
                    }
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionSettingsLight() {
        renderSettings(dark = false, shot = "direction-settings-light")
        assertSettingsHonestIncomplete("已就绪", "还差")
        compose.onNodeWithText("去修复").assertExists()
        compose.onNodeWithText("Momo").assertExists()
    }

    @Test fun directionSettingsDark() {
        renderSettings(dark = true, shot = "direction-settings-dark")
        assertSettingsHonestIncomplete("已就绪", "还差")
        compose.onNodeWithText("去修复").assertExists()
    }

    @Config(qualifiers = "en-w411dp-h891dp-xxhdpi")
    @Test fun directionSettingsEn() {
        renderSettings(dark = false, shot = "direction-settings-en")
        assertSettingsHonestIncomplete("Ready", "to go")
    }

    @Test fun directionApprovalLight() {
        renderApproval(dark = false, shot = "direction-approval-light")
    }

    @Test fun directionApprovalDark() {
        renderApproval(dark = true, shot = "direction-approval-dark")
    }

    @Test fun directionDrawerLight() {
        renderDrawer(dark = false, shot = "direction-drawer-light")
        compose.onNodeWithText("Momo").assertExists()
    }

    @Test fun directionDrawerDark() {
        renderDrawer(dark = true, shot = "direction-drawer-dark")
    }

    private fun assertColorMatches(label: String, expected: Int, actual: Int, tolerance: Int = 8) {
        val dr = kotlin.math.abs(AndroidColor.red(expected) - AndroidColor.red(actual))
        val dg = kotlin.math.abs(AndroidColor.green(expected) - AndroidColor.green(actual))
        val db = kotlin.math.abs(AndroidColor.blue(expected) - AndroidColor.blue(actual))
        assertTrue(
            "$label color mismatch: expected=#${Integer.toHexString(expected)} actual=#${Integer.toHexString(actual)} (diff=$dr,$dg,$db)",
            dr <= tolerance && dg <= tolerance && db <= tolerance,
        )
    }

    @Test fun directionDrawerDragLight() {
        val bmp = renderDrawerDrag(dark = false, shot = "direction-drawer-drag-light")
        val drawerBg = bmp.getPixel(12, bmp.height / 2)
        val topRightOutside = bmp.getPixel((bmp.width * 0.85f).toInt().coerceIn(0, bmp.width - 1), 12)
        val bottomOutside = bmp.getPixel((bmp.width * 0.80f).toInt().coerceIn(0, bmp.width - 1), (bmp.height - 10).coerceAtLeast(0))
        assertColorMatches("drawer-drag top-right outside card", drawerBg, topRightOutside)
        assertColorMatches("drawer-drag bottom outside card", drawerBg, bottomOutside)
    }

    @Test fun directionLiveLight() {
        renderLive(dark = false, shot = "direction-live-light")
    }

    @Test fun directionLiveDark() {
        renderLive(dark = true, shot = "direction-live-dark")
    }

    @Test fun directionVoiceLight() {
        renderVoice(dark = false, shot = "direction-voice-light")
        compose.onNodeWithText("Momo 在说").assertExists()
        assertTrue(
            "Voice status must use companion name, not app name",
            compose.onAllNodesWithText("喵办在说").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test fun directionVoiceDark() {
        renderVoice(dark = true, shot = "direction-voice-dark")
    }

    private fun renderAppearance(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    SettingsScreen(onClose = {}, onWelcome = {}, startAt = "appearance")
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionWelcomeLight() {
        renderWelcome(dark = false, shot = "direction-welcome-light")
        compose.onNodeWithText("你好，我是 Momo").assertExists()
    }

    @Test fun directionWelcomeDark() {
        renderWelcome(dark = true, shot = "direction-welcome-dark")
    }

    @Test fun directionComposerStatesLight() {
        renderComposerStates(dark = false, shot = "direction-composer-states-light")
    }

    @Test fun directionComposerStatesDark() {
        renderComposerStates(dark = true, shot = "direction-composer-states-dark")
    }

    @Test fun directionAppearanceLight() {
        renderAppearance(dark = false, shot = "direction-appearance-light")
        listOf("Momo", "Berry", "Maple", "Cocoa").forEach { name ->
            compose.onNodeWithText(name).assertExists()
        }
    }

    private fun renderChatLong(dark: Boolean, shot: String): Bitmap {
        val now = System.currentTimeMillis()
        val doneTask = Row.Task(
            id = 2L,
            title = "查看微信消息",
            app = "微信",
            pkg = "com.tencent.mm",
            steps = listOf(
                Step("打开微信", StepState.Done),
                Step("进入和小雨的对话", StepState.Done),
                Step("读取最新三条消息", StepState.Done),
            ),
            upcoming = emptyList(),
            state = TaskState.Done,
            startedAt = now - 180_000L,
            endedAt = now - 168_000L,
        )
        val failedTask = Row.Task(
            id = 5L,
            title = "查看淘宝订单物流",
            app = "淘宝",
            pkg = "com.taobao.taobao",
            steps = listOf(
                Step("打开淘宝", StepState.Done),
                Step("加载物流详情", StepState.Failed),
            ),
            upcoming = emptyList(),
            state = TaskState.Failed,
            startedAt = now - 95_000L,
            endedAt = now - 82_000L,
            reason = "网络连接超时，未能打开页面",
        )
        val pausedTask = Row.Task(
            id = 8L,
            title = "在美团外卖下单热美式",
            app = "美团外卖",
            pkg = "com.sankuai.meituan.takeoutnew",
            steps = listOf(
                Step("打开美团外卖", StepState.Done),
                Step("搜索热美式", StepState.Done),
                Step("确认收货地址", StepState.Waiting),
            ),
            upcoming = listOf("提交订单"),
            state = TaskState.YourTurn,
            startedAt = now - 35_000L,
            reason = "需要确认收货地址",
        )
        val rows = listOf(
            Row.User(1L, "帮我看看微信里小雨发了什么消息", at = now - 185_000L),
            doneTask,
            Row.Assistant(3L, "小雨说她晚上七点到家，问你顺路能不能带一杯热美式。"),
            Row.User(4L, "顺便帮我查一下淘宝最近一单物流", at = now - 100_000L),
            failedTask,
            Row.Assistant(6L, "淘宝页面加载超时了，稍后网络稳定了我再帮你查。"),
            Row.User(7L, "那先在美团外卖点一杯热美式送到家", at = now - 40_000L),
            pausedTask,
            Row.Assistant(9L, "下单前需要确认收货地址，我先停在这里，选好地址后再叫我继续。"),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    ChatPage(StaticSession(rows), "zh", null)
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionAppearanceDark() {
        val bmp = renderAppearance(dark = true, shot = "direction-appearance-dark")
        val preview = sampleRegion(bmp, 0.10f, 0.14f, 0.90f, 0.28f)
        assertTrue("Appearance preview card must stay dark in dark mode: mean=${preview.mean}", preview.mean < 0.30)
    }

    @Test fun directionChatLongLight() {
        renderChatLong(dark = false, shot = "direction-chat-long-light")
    }

    @Test fun directionChatLongDark() {
        val bmp = renderChatLong(dark = true, shot = "direction-chat-long-dark")
        assertDarkChromeContrast(bmp, "direction-chat-long-dark")
    }

    private fun renderSchedules(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    SchedulesPage(tasks = null, onBack = {})
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionSchedulesLight() {
        renderSchedules(dark = false, shot = "direction-schedules-light")
    }

    @Test fun directionSchedulesDark() {
        renderSchedules(dark = true, shot = "direction-schedules-dark")
    }

    private class FakeScheduledTasks(snapshot: TriggerSnapshot) : ScheduledTasks {
        override val plans: StateFlow<TriggerSnapshot> = MutableStateFlow(snapshot)
        override fun upcomingTimes(id: String, count: Int): List<Long> = emptyList()
        override fun setEnabled(id: String, enabled: Boolean): Boolean = true
        override fun remove(id: String): Boolean = true
        override fun reschedule(id: String, atMs: Long): Boolean = true
        override fun runNow(id: String): Boolean = true
        override fun exactAlarmsGranted(): Boolean = true
        override fun exactAlarmSettings(): Intent = Intent()
    }

    private fun renderSchedulesList(dark: Boolean, shot: String): Bitmap {
        val zone = java.time.ZoneId.systemDefault()
        val nowZdt = java.time.ZonedDateTime.now(zone)
        val today0830 = nowZdt.toLocalDate().atTime(8, 30).atZone(zone)
        val dailyNext = if (today0830.isAfter(nowZdt)) today0830 else today0830.plusDays(1)
        val dailyLast = dailyNext.minusDays(1)
        val onceNext = nowZdt.toLocalDate().plusDays(1).atTime(14, 0).atZone(zone)
        val pausedNext = nowZdt.toLocalDate().plusDays(1).atTime(18, 30).atZone(zone)
        val daily = TriggerDefinition(
            id = "p-daily",
            threadId = "t1",
            goal = "每天早上帮我看看今天天气和通勤路况",
            nextAtMs = dailyNext.toInstant().toEpochMilli(),
            enabled = true,
            calendarTime = "08:30",
            calendarZone = zone.id,
            calendarDays = listOf(1, 2, 3, 4, 5, 6, 7),
            targetPkg = null,
        )
        val oneShot = TriggerDefinition(
            id = "p-once",
            threadId = "t1",
            goal = "查一下淘宝双十二包裹的物流进度",
            nextAtMs = onceNext.toInstant().toEpochMilli(),
            enabled = true,
            targetPkg = "com.taobao.taobao",
        )
        val paused = TriggerDefinition(
            id = "p-paused",
            threadId = "t1",
            goal = "提醒我点晚饭外卖",
            reminderText = "提醒我点晚饭外卖",
            nextAtMs = pausedNext.toInstant().toEpochMilli(),
            enabled = false,
            calendarTime = "18:30",
            calendarZone = zone.id,
            calendarDays = listOf(1, 2, 3, 4, 5),
            targetPkg = "com.sankuai.meituan.takeoutnew",
        )
        val lastMs = dailyLast.toInstant().toEpochMilli()
        val windows = listOf(
            TriggerWindow("p-daily", lastMs, lastMs, state = TriggerWindowState.Delivered),
        )
        val fake = FakeScheduledTasks(TriggerSnapshot(listOf(daily, oneShot, paused), windows))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    SchedulesPage(tasks = fake, onBack = {})
                }
            }
        }
        return capture(shot)
    }

    private fun renderImeApproval(dark: Boolean, shot: String): Bitmap {
        val now = System.currentTimeMillis()
        val approve = Waiting.Approve("微信", "小雨", "我今晚七点到家，顺路给你带热美式", send = true)
        val rows = listOf(
            Row.User(1L, "用微信告诉小雨我七点到家", at = now - 15_000L),
            Row.Task(
                id = 2L,
                title = "给小雨发微信消息",
                app = "微信",
                pkg = "com.tencent.mm",
                steps = listOf(Step("打开微信", StepState.Done), Step("输入消息内容", StepState.Done), Step("等待确认发送", StepState.Waiting)),
                upcoming = emptyList(),
                state = TaskState.NeedsYou,
                startedAt = now - 12_000L,
            ),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(
                    LocalNames provides rememberNames(),
                    LocalSimulatedImeBottom provides 280.dp,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        ChatPage(StaticSession(rows, waiting = approve), "zh", null, initialDraft = "帮我顺便补一句不用等我吃饭")
                        // Simulated soft keyboard dock occupying the bottom 280dp so IME avoidance is visually verifiable.
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(280.dp)
                                .background(if (dark) androidx.compose.ui.graphics.Color(0xFF1C1C1E) else androidx.compose.ui.graphics.Color(0xFFD5D8DF)),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                "Simulated IME (280dp)",
                                style = TextStyle(color = tint.secondaryLabel, fontSize = IosType.footnote),
                            )
                        }
                    }
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionSchedulesListLight() {
        renderSchedulesList(dark = false, shot = "direction-schedules-list-light")
        compose.onNodeWithText("每天早上帮我看看今天天气和通勤路况").assertExists()
        compose.onNodeWithText("查一下淘宝双十二包裹的物流进度").assertExists()
        compose.onNodeWithText("提醒我点晚饭外卖").assertExists()
        // App icons must resolve via knownApps rather than falling back to package-name initial 'c'.
        assertTrue(
            "Schedule row icon must never fall back to package-name initial 'c'",
            compose.onAllNodesWithText("c").fetchSemanticsNodes().isEmpty(),
        )
        compose.onNodeWithText("淘").assertExists()
        compose.onNodeWithText("美").assertExists()
        // One-shot schedule uses concise '仅一次 · <time>' without redundant '下次'.
        compose.onNodeWithText("仅一次 ·", substring = true).assertExists()
        assertTrue(
            "One-shot schedule must not show redundant '一次 · 下次'",
            compose.onAllNodesWithText("一次 · 下次", substring = true).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test fun scheduleAppLabelNeverFallsBackToPackageName() {
        val installed = listOf(dev.pocketagent.trigger.PlanApps.App("com.example.custom", "自定义应用"))
        assertTrue(scheduleAppLabel("com.taobao.taobao", emptyList()) == "淘宝")
        assertTrue(scheduleAppLabel("com.sankuai.meituan.takeoutnew", emptyList()) == "美团外卖")
        assertTrue(scheduleAppLabel("com.example.custom", installed) == "自定义应用")
        assertTrue(scheduleAppLabel("com.example.unknown", emptyList()) == null)
        assertTrue(scheduleAppLabel(null, emptyList()) == null)
    }

    @Test fun directionSchedulesListDark() {
        renderSchedulesList(dark = true, shot = "direction-schedules-list-dark")
    }

    @Test fun directionImeApprovalLight() {
        renderImeApproval(dark = false, shot = "direction-ime-approval-light")
        compose.onNodeWithText("发送前确认").assertExists()
        compose.onNodeWithText("按住允许").assertExists()
    }

    @Test fun directionImeApprovalDark() {
        renderImeApproval(dark = true, shot = "direction-ime-approval-dark")
        compose.onNodeWithText("发送前确认").assertExists()
    }

    private fun renderSettingsSubpage(startAt: String, dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    SettingsScreen(onClose = {}, onWelcome = {}, startAt = startAt)
                }
            }
        }
        return capture(shot)
    }

    private fun renderPlanEditor(dark: Boolean, shot: String): Bitmap {
        val zone = java.time.ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()
        val tomorrow0830 = java.time.ZonedDateTime.now(zone).toLocalDate().plusDays(1).atTime(8, 30)
        val draft = PlanDraft(
            content = "每天早上帮我查一下淘宝待收货快递",
            repeat = PlanRepeat.Daily,
            firstAt = formatPlanEditorTime(tomorrow0830),
            clock = "08:30",
            zone = zone.id,
            targetPkg = "com.taobao.taobao",
        )
        val check = ScheduleEditor.check(draft, null, "p-edit", "t1", nowMs, installed = null)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = dark) {
                CompositionLocalProvider(LocalNames provides rememberNames()) {
                    PlanEditorPage(
                        draft = draft,
                        editing = false,
                        check = check,
                        problem = null,
                        apps = emptyList(),
                        saving = false,
                        onDraft = {},
                        onPickApp = {},
                        onSave = {},
                        onBack = {},
                    )
                }
            }
        }
        return capture(shot)
    }

    @Test fun directionModelLight() {
        renderSettingsSubpage("model", dark = false, shot = "direction-model-light")
        compose.onNodeWithText("模型与密钥").assertExists()
        compose.onNodeWithText("测试连接").assertExists()
        compose.onNodeWithText("未填写服务地址，请求会发到 DeepSeek 默认地址：", substring = true).assertExists()
        compose.onNodeWithText("api.deepseek.com/v1/chat/completions", substring = true).assertExists()
    }

    @Test fun directionModelDark() {
        val bmp = renderSettingsSubpage("model", dark = true, shot = "direction-model-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("Model page cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
        compose.onNodeWithText("未填写服务地址，请求会发到 DeepSeek 默认地址：", substring = true).assertExists()
    }

    @Test fun directionShortcutsLight() {
        renderSettingsSubpage("shortcuts", dark = false, shot = "direction-shortcuts-light")
        compose.onNodeWithText("快捷句").assertExists()
        compose.onNodeWithText("自动推荐填充").assertExists()
        // Verify shortcut pill text stays strictly inside the pill with symmetric breathing room (never clipped/touching right edge).
        shortcuts("zh").take(3).forEach { s ->
            val pillBounds = compose.onNodeWithTag("shortcut_pill_${s.key}").getUnclippedBoundsInRoot()
            val textBounds = compose.onNodeWithTag("shortcut_pill_text_${s.key}", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("Pill text '${s.app}' left must stay inside pill", textBounds.left >= pillBounds.left + 8.dp)
            assertTrue(
                "Pill text '${s.app} ${s.action}' right (${textBounds.right}) must leave >= 8dp padding before pill right (${pillBounds.right})",
                textBounds.right <= pillBounds.right - 8.dp,
            )
        }
    }

    @Test fun directionShortcutsDark() {
        val bmp = renderSettingsSubpage("shortcuts", dark = true, shot = "direction-shortcuts-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("Shortcuts page cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
    }

    @Test fun directionPlanEditorLight() {
        renderPlanEditor(dark = false, shot = "direction-plan-editor-light")
        compose.onNodeWithText("新建定时任务").assertExists()
        compose.onNodeWithText("淘宝").assertExists()
        compose.onNodeWithText("淘").assertExists()
        compose.onNodeWithText("接下来：", substring = true).assertExists()
        assertTrue(
            "PlanEditorPage icon must never fall back to package-name initial 'c'",
            compose.onAllNodesWithText("c").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test fun planPreviewNeverSplitsTimeAcrossLines() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val zone = java.time.ZoneId.systemDefault()
        val base = java.time.ZonedDateTime.now(zone).toLocalDate().plusDays(1).atTime(8, 30).atZone(zone)
        val runs = listOf(0L, 1L, 2L).map { base.plusDays(it).toInstant().toEpochMilli() }
        val formatted = formatPlanPreview(ctx, runs)
        val lines = formatted.lines()
        assertTrue("Multi-run preview should render header + one run per line, got: $formatted", lines.size == 4)
        assertTrue("Each run line should be bulleted", lines.drop(1).all { it.startsWith("· ") })
    }

    @Test fun directionPlanEditorDark() {
        val bmp = renderPlanEditor(dark = true, shot = "direction-plan-editor-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("PlanEditorPage cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
    }

    @Test fun directionSetupLight() {
        renderSettingsSubpage("setup", dark = false, shot = "direction-setup-light")
        compose.onNodeWithText("连接与权限").assertExists()
        compose.onNodeWithText("还差", substring = true).assertExists()
        compose.onNodeWithText("可选").assertExists()
        compose.onNodeWithText("检查一次").assertExists()
    }

    @Test fun directionSetupDark() {
        val bmp = renderSettingsSubpage("setup", dark = true, shot = "direction-setup-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("Setup page cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
    }

    @Test fun directionPairingLight() {
        renderSettingsSubpage("pairing", dark = false, shot = "direction-pairing-light")
        assertTrue(
            "Pairing page must render 无线调试 heading/status",
            compose.onAllNodesWithText("无线调试").fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test fun directionPairingDark() {
        val bmp = renderSettingsSubpage("pairing", dark = true, shot = "direction-pairing-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("Pairing page cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
    }

    @Test fun pairingStepBadgeMeetsWcagAA() {
        fun lin(c: Float): Double = if (c <= 0.03928f) c / 12.92 else Math.pow(((c + 0.055) / 1.055), 2.4)
        fun luma(c: androidx.compose.ui.graphics.Color): Double = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
        fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
            val la = luma(a); val lb = luma(b)
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }
        listOf(false, true).forEach { dark ->
            val (bg, ink) = stepBadgeColors(Tint(dark))
            val ratio = contrast(bg, ink)
            assertTrue("Step badge contrast (dark=$dark) must be >= 4.5:1, got $ratio", ratio >= 4.5)
        }
    }

    @Test fun directionApprovalSettingsLight() {
        renderSettingsSubpage("approval", dark = false, shot = "direction-approval-settings-light")
        compose.onNodeWithText("每次确认").assertExists()
        compose.onNodeWithText("完全放手").assertExists()
        compose.onNodeWithText("指纹或锁屏密码", substring = true).assertExists()
        assertTrue(
            "Non-interactive '确认方式' row should be folded into '每次确认' subtitle",
            compose.onAllNodesWithText("确认方式").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test fun directionApprovalSettingsDark() {
        val bmp = renderSettingsSubpage("approval", dark = true, shot = "direction-approval-settings-dark")
        val card = sampleRegion(bmp, 0.10f, 0.16f, 0.90f, 0.34f)
        assertTrue("Approval settings cards must stay dark in dark mode: mean=${card.mean}", card.mean < 0.30)
    }

    @Test fun taskCardSubtitleCentralizedMapping() {
        assertTrue(taskCardSubtitle(TaskState.Failed, "网络连接超时", "0:13", null, "用时 0:13", "淘宝，没完成", "淘宝，已停止") == "网络连接超时")
        assertTrue(taskCardSubtitle(TaskState.Failed, null, "0:13", null, "用时 0:13", "淘宝，没完成", "淘宝，已停止") == "淘宝，没完成")
        assertTrue(taskCardSubtitle(TaskState.YourTurn, "需要确认收货地址", "0:20", null, "用时 0:20", "美团，没完成", "美团，已停止") == "需要确认收货地址")
        assertTrue(taskCardSubtitle(TaskState.Done, null, "0:12", null, "用时 0:12", "微信，没完成", "微信，已停止") == "用时 0:12")
        assertTrue(taskCardSubtitle(TaskState.Running, null, "0:08", "正在打开设置", "用时 0:08", "设置，没完成", "设置，已停止") == "正在打开设置 · 0:08")
    }
}
