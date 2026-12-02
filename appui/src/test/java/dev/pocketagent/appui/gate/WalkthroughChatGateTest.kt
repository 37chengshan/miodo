package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppAnswer
import dev.pocketagent.agent.CrossAppApp
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.display.RunPhase
import dev.pocketagent.agent.display.RunProgress
import dev.pocketagent.agent.display.WaitReason
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Need
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Walkthrough 11-20: two behaviours of the first conversation that had no test. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class WalkthroughChatGateTest {
    @get:Rule val compose = androidx.compose.ui.test.junit4.createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Before fun noShaders() { Shaders.enabled = false }

    private class Rec(rows: List<Row> = emptyList()) : AgentSession {
        val flow = MutableStateFlow(AgentUiState(rows = rows))
        override val state: StateFlow<AgentUiState> = flow
        val sent = mutableListOf<String>()
        private var next = 100L
        override fun send(text: String) {
            sent += text
            flow.update { it.copy(rows = it.rows + Row.User(next++, text) + Row.Thought(next++, "", System.currentTimeMillis()), thinking = true) }
        }
        fun answer(text: String) = flow.update { ui ->
            ui.copy(rows = ui.rows.map { if (it is Row.Thought) it.copy(endedAt = System.currentTimeMillis()) else it } + Row.Assistant(next++, text), thinking = false)
        }
        fun owner(text: String) = flow.update { it.copy(rows = it.rows + Row.User(next++, text)) }
        var stops = 0
        val appScopeApprovals = mutableListOf<String>()
        override fun approveCrossApp(requestId: String): CrossAppAnswer {
            val prompt = flow.value.crossApp ?: return CrossAppAnswer.Stale
            if (prompt.requestId != requestId || prompt.state != CrossAppPrompt.State.AwaitingOwner) return CrossAppAnswer.Stale
            appScopeApprovals += requestId
            flow.update { it.copy(crossApp = prompt.copy(state = CrossAppPrompt.State.Approved(prompt.apps.map { app -> app.pkg }.toSet()))) }
            return CrossAppAnswer.Approved
        }
        override fun stop() { stops++ }
        override fun allow() {}; override fun deny() {}; override fun dismissHandoff() {}; override fun reset() {}
        override fun restore(rows: List<Row>) = false; override fun close() {}
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
    }

    private fun show(s: AgentSession, missing: List<Need> = emptyList()) = compose.setContent {
        CompositionLocalProvider(LocalTint provides Tint(false), dev.pocketagent.appui.ui.LocalNames provides dev.pocketagent.appui.ui.rememberNames()) {
            ChatPage(s, "zh", null, missing = missing)
        }
    }

    /** Asking for a name is the app's own: a strip, never a message. The first line sent is a task and ends the asking. */
    @Test fun theNameIsAskedByTheAppAndNeverInTheConversation() {
        val s = Rec()
        compose.mainClock.autoAdvance = false
        show(s)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("怎么称呼你？").assertExists()
        assertTrue("nothing written into the conversation", s.flow.value.rows.isEmpty())
        compose.onNode(hasSetTextAction()).performTextInput("打开设置看看连的是哪个 Wi-Fi")
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithContentDescription("发送").performClick()
        compose.mainClock.advanceTimeBy(800)
        assertEquals(listOf("打开设置看看连的是哪个 Wi-Fi"), s.sent)
        s.answer("当前连接 AndroidWifi。")
        compose.mainClock.advanceTimeBy(800)
        // The reply above was published by the test as the model's; the app itself added no second line.
        assertEquals("the app said nothing of its own", 1, s.flow.value.rows.count { it is Row.Assistant })
        compose.onNodeWithText("怎么称呼你？").assertDoesNotExist()
    }

    /** Auto never takes the owner's screen on its own: the question is on the page and its answer is the owner's. */
    @Test fun aTaskThatNeedsTheOwnersScreenAsksFirst() {
        val answers = mutableListOf<Boolean>()
        val asking = MutableStateFlow<dev.pocketagent.agent.DegradeNotice?>(
            dev.pocketagent.agent.DegradeNotice("r1", dev.pocketagent.agent.DegradeCause.DISCONNECTED, "淘宝", asksMain = true))
        val s = object : AgentSession by Rec(listOf(Row.User(1, "查物流"))) {
            override val degrade: StateFlow<dev.pocketagent.agent.DegradeNotice?> = asking
            override fun answerDegrade(allowMain: Boolean) { answers += allowMain; asking.value = null }
        }
        compose.mainClock.autoAdvance = false
        show(s)
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("虚拟屏断开了").assertExists()
        compose.onNodeWithText("淘宝", substring = true).assertExists()
        compose.onNodeWithText("不继续").performClick()
        compose.mainClock.advanceTimeBy(800)
        assertEquals(listOf(false), answers)
        compose.onNodeWithText("不继续").assertDoesNotExist()
    }

    @Test fun anUnrefreshableScreenWaitsForTheOwnersMainScreenAnswer() {
        val answers = mutableListOf<Boolean>()
        val asking = MutableStateFlow<dev.pocketagent.agent.DegradeNotice?>(
            dev.pocketagent.agent.DegradeNotice("r1", dev.pocketagent.agent.DegradeCause.NO_PICTURE, "微信", asksMain = true),
        )
        val session = object : AgentSession by Rec(listOf(Row.User(1, "查看消息"))) {
            override val degrade: StateFlow<dev.pocketagent.agent.DegradeNotice?> = asking
            override fun answerDegrade(allowMain: Boolean) { answers += allowMain; asking.value = null }
        }
        compose.mainClock.autoAdvance = false
        show(session)
        compose.mainClock.advanceTimeBy(800)

        compose.onNodeWithText("虚拟屏画面无法刷新").assertExists()
        compose.onNodeWithText("微信 会打开到前面", substring = true).assertExists()
        assertTrue(answers.isEmpty())
        compose.onNodeWithText("用我的屏幕").performClick()
        compose.mainClock.advanceTimeBy(800)
        assertEquals(listOf(true), answers)
        compose.onNodeWithText("用我的屏幕").assertDoesNotExist()
    }

    @Test fun stoppingDuringTransitionKeepsStopActionReachable() {
        val task = Row.Task(2, "检查连接", "设置", "com.android.settings", emptyList(), emptyList(),
            TaskState.Running, System.currentTimeMillis())
        val session = Rec(listOf(Row.User(1, "检查连接"), task))
        compose.mainClock.autoAdvance = false
        show(session)
        compose.mainClock.advanceTimeBy(500)
        session.flow.update {
            it.copy(progress = RunProgress("test", RunPhase.WaitingForContent, WaitReason.ElementsMissing))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("停止").performClick()
        assertEquals(1, session.stops)
    }

    @Test fun crossAppApprovalShowsBothPackagesAndAnswersOnlyThatRequest() {
        val s = Rec(listOf(Row.User(1, "检查连接并填草稿")))
        val scope = CrossAppPrompt("scope-1", "run-1", 1L, listOf(
            CrossAppApp("设置", "com.android.settings"),
            CrossAppApp("测试收件箱", "dev.pocketagent.m0target"),
        ))
        s.flow.update { it.copy(crossApp = scope) }
        compose.mainClock.autoAdvance = false
        show(s)
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("允许使用这些应用？").assertExists()
        compose.onNodeWithText("com.android.settings").assertExists()
        compose.onNodeWithText("dev.pocketagent.m0target").assertExists()
        compose.onNodeWithText("允许使用").performClick()
        compose.mainClock.advanceTimeBy(300)
        assertEquals(listOf("scope-1"), s.appScopeApprovals)
        compose.onNodeWithText("允许使用这些应用？").assertDoesNotExist()
    }

    /**
     * F6a / SET01: "with a connection error you can still just chat".
     *
     * The ready card is up (the link is down), and the composer still sends: the model can answer, plan, or ask a
     * question with no shell at all, and a page that disabled the field would be charging the owner for a feature
     * they are not using. The card is the *notice*, the field is not the casualty.
     */
    @Test fun aBrokenLinkStillLetsTheOwnerChat() {
        val s = Rec()
        compose.mainClock.autoAdvance = false
        show(s, missing = listOf(Need.Pairing))
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("准备好就能开始", useUnmergedTree = true).assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("用一句话说说今天该干嘛")
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithContentDescription("发送").performClick()
        compose.mainClock.advanceTimeBy(600)
        assertEquals(listOf("用一句话说说今天该干嘛"), s.sent)
    }

    /** A stored pairing is not a connection: no tick, and the way to reconnect (tt 11-23, the false "paired"). */
    @Test fun aPairingThatIsNotConnectedHasNoTick() {
        val port = dev.pocketagent.m0c.display.FakeWirelessDebugging()
        port.show(dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.LINK_FAILED))
        dev.pocketagent.appui.ui.VdLink.port = port
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals(false, dev.pocketagent.appui.ui.Readiness.ok(ctx, Need.Pairing))
        compose.mainClock.autoAdvance = false
        show(Rec(), missing = listOf(Need.Pairing))
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("无线调试断开了", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("去连接", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("虚拟屏断开了", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription(ctx.getString(dev.pocketagent.appui.R.string.cd_add)).performClick()
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("虚拟屏断开了", useUnmergedTree = true).assertExists()
        port.show(dev.pocketagent.m0c.display.DebugConnectionState.Ready(dev.pocketagent.m0c.display.DebugConnectionId("t")))
        assertEquals(true, dev.pocketagent.appui.ui.Readiness.ok(ctx, Need.Pairing))
        dev.pocketagent.appui.ui.VdLink.port = null
    }

    /** A permission granted while the card is up (crashed 8 of 8 on the emulator, 11-24: a conditional composable call). */
    @Test fun grantingAPermissionWhileTheReadyCardIsUpKeepsThePage() {
        dev.pocketagent.appui.ui.VdLink.port = dev.pocketagent.m0c.display.FakeWirelessDebugging()
            .also { it.show(dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.LINK_FAILED)) }
        val missing = MutableStateFlow(dev.pocketagent.appui.ui.vdNeeds)
        compose.mainClock.autoAdvance = false
        val s = Rec()
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), dev.pocketagent.appui.ui.LocalNames provides dev.pocketagent.appui.ui.rememberNames()) {
                ChatPage(s, "zh", null, missing = missing.collectAsState().value)
            }
        }
        compose.mainClock.advanceTimeBy(500)
        for (left in listOf(listOf(Need.Pairing, Need.Battery), listOf(Need.Battery), listOf(Need.Accessibility, Need.Pairing), listOf(Need.Pairing))) {
            missing.value = left
            compose.mainClock.advanceTimeBy(800)
            compose.onNodeWithText("准备好就能开始", useUnmergedTree = true).assertExists()
        }
        dev.pocketagent.appui.ui.VdLink.port = null
    }

    /** The ready card is the empty page's; once the owner has written anything it gives way to the notice. */
    @Test fun theReadyCardGoesOnceTheOwnerHasSpoken() {
        val s = Rec(rows = listOf(Row.Assistant(1, "嗨")))
        compose.mainClock.autoAdvance = false
        show(s, missing = listOf(Need.Accessibility))
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("准备好就能开始", useUnmergedTree = true).assertExists()
        s.owner("每天 8 点提醒我看天气")
        // With autoAdvance = false, collectAsState() on MutableStateFlow needs frame ticks to apply and recompose under load.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithText("准备好就能开始", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("准备好就能开始", useUnmergedTree = true).assertDoesNotExist()
    }

    /**
     * Walkthrough 11-21 (screen recording, 24 fps): sending the first line swaps the home ready card for the one-line
     * notice, and the greeting (with the picture's start point) jumped up by the difference in the first frames of
     * the flight, the picture blinking out for a frame. The greeting keeps the seat it had on home while it leaves.
     */
    @Test fun theGreetingDoesNotJumpWhenTheReadyCardGivesWayToTheNotice() {
        // A named owner: no first-launch ask, so the page opens on home (a row would already start the chat).
        androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("names", 0)
            .edit().putString("user", "tt").putBoolean("asked", true).commit()
        val s = Rec()
        compose.mainClock.autoAdvance = false
        show(s, missing = dev.pocketagent.appui.ui.vdNeeds)
        compose.mainClock.advanceTimeBy(800)
        fun greetingTop() = compose.onNode(androidx.compose.ui.test.hasText("做什么", substring = true)).fetchSemanticsNode().boundsInRoot.top
        val before = greetingTop()
        compose.onNode(hasSetTextAction()).performTextInput("打开设置看看连的是哪个 Wi-Fi")
        compose.mainClock.advanceTimeBy(300)
        val typed = greetingTop()
        compose.onNodeWithContentDescription("发送").performClick()
        compose.mainClock.advanceTimeBy(48)
        val after = greetingTop()
        // 48 ms of flight moves it ~40 px (measured); the card swap added a whole card height (~460 px, measured red).
        assertTrue("greeting moved from $typed to $after (home $before)", kotlin.math.abs(after - typed) < 150f)
    }

    /** Walkthrough 11-21: coming back from a task brought the keyboard up over its result. */
    @Test fun leavingTheAppWithNothingTypedLetsTheFieldGo() {
        androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("names", 0)
            .edit().putString("user", "tt").putBoolean("asked", true).commit()
        val s = Rec()
        compose.mainClock.autoAdvance = false
        show(s)
        compose.mainClock.advanceTimeBy(500)
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("打开设置")
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithContentDescription("发送").performClick()
        compose.mainClock.advanceTimeBy(500)
        field.assert(androidx.compose.ui.test.isFocused())
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(500)
        field.assert(androidx.compose.ui.test.isNotFocused())

        // A half-typed line keeps its place.
        field.performTextInput("再看看")
        compose.mainClock.advanceTimeBy(300)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(500)
        field.assert(androidx.compose.ui.test.isFocused())
    }
}
