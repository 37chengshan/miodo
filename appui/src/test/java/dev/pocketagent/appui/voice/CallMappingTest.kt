package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.voice.ConfirmAnswer
import dev.pocketagent.voice.ConvState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mapping between the two machines, as pure functions: no coroutine, no clock, no Android type.
 *
 * This is where the panel's promises live — "history is not read aloud", "an unanswered send outranks
 * anything being said", "the microphone is closed while the unlock is up" — so they can be reviewed
 * without running a session.
 */
class CallMappingTest {

    /** A request id is process-unique, so a fixture that must be *the same* card passes its own. */
    private fun approve(to: String = "妈妈", body: String = "我今晚七点到家", requestId: Long = 1) =
        Waiting.Approve(app = "M0 Inbox", to = to, body = body, requestId = requestId)

    private fun assistant(id: Long, text: String) = Row.Assistant(id, text)

    private fun task(
        id: Long = 9,
        state: TaskState = TaskState.Running,
        app: String = "M0 Inbox",
    ) = Row.Task(
        id = id,
        title = "发送",
        app = app,
        pkg = "dev.pocketagent.m0target",
        steps = listOf(Step("打开", StepState.Done)),
        upcoming = emptyList(),
        state = state,
        startedAt = 1,
    )

    // ---- new lines are spoken, history is not ------------------------------------------------

    @Test
    fun aTapThatSendsNothingIsReadAsTheControlNotAsAMessage() {
        // 11-22: a cross-app run's non-send sensitive tap has no recipient or body to read out.
        val tap = Waiting.Approve(app = "M0 Inbox", to = "", body = "", requestId = 2, send = false, action = "删除")
        assertEquals("我要在M0 Inbox里点「删除」，这一步不发消息。说「确认」或者点按钮。", CallMapping.approvePrompt(tap))
        assertEquals(ConfirmAnswer.CONFIRMED, dev.pocketagent.voice.ConfirmPhrases().classify("确认"))
    }

    @Test
    fun onlyTheNewestUnspokenAssistantLineIsRead() {
        val rows = listOf(Row.User(1, "发消息"), assistant(2, "好的"), assistant(3, "正在发送"))
        val fresh = CallMapping.newAssistantLine(rows, byId = 2)
        assertEquals(CallMapping.NewLine.Speak("正在发送"), fresh)
    }

    @Test
    fun aRestoredConversationIsHistoryAndSaysNothing() {
        // Every id at or below the watermark: this is a restore, not a new turn.
        val rows = listOf(Row.User(1, "旧消息"), assistant(2, "旧回答"), assistant(3, "另一句旧的"))
        assertEquals(CallMapping.NewLine.None, CallMapping.newAssistantLine(rows, byId = 3))
    }

    @Test
    fun anEmptyOrBlankLineIsNotSpoken() {
        assertEquals(CallMapping.NewLine.None, CallMapping.newAssistantLine(emptyList(), 0))
        assertEquals(CallMapping.NewLine.None, CallMapping.newAssistantLine(listOf(assistant(5, "   ")), 0))
        // User rows and task rows are never read: they are not the cat's words.
        val rows = listOf(Row.User(1, "用户说的"), task(2))
        assertEquals(CallMapping.NewLine.None, CallMapping.newAssistantLine(rows, 0))
    }

    @Test
    fun theWatermarkIsTheHighestIdInTheList() {
        val rows = listOf(Row.User(3, "a"), assistant(7, "b"), task(5))
        assertEquals(7L, CallMapping.highestId(rows))
        assertEquals(0L, CallMapping.highestId(emptyList()))
    }

    @Test
    fun spokenLinesNeverRepeatsALineAcrossCalls() {
        val spoken = SpokenLines()
        spoken.adopt(listOf(assistant(1, "历史")))
        assertNull("an adopted line is history", spoken.next(listOf(assistant(1, "历史"))))

        assertEquals("新的", spoken.next(listOf(assistant(1, "历史"), assistant(2, "新的"))))
        assertNull("the same line is not said twice", spoken.next(listOf(assistant(1, "历史"), assistant(2, "新的"))))

        assertEquals("更新的", spoken.next(listOf(assistant(2, "新的"), assistant(3, "更新的"))))
    }

    @Test
    fun switchingToAnotherConversationDoesNotReadItsHistory() {
        val spoken = SpokenLines()
        spoken.next(listOf(assistant(10, "第一段对话")))
        // Another conversation restores a list whose ids are unrelated: adopting it silences it.
        spoken.adopt(listOf(assistant(1, "别的会话"), assistant(2, "也是历史的")))
        assertNull(spoken.next(listOf(assistant(1, "别的会话"), assistant(2, "也是历史的"))))
    }

    // ---- the approval prompt ------------------------------------------------------------------

    @Test
    fun theApprovalPromptNamesTheRecipientAndReadsTheBodyVerbatim() {
        val prompt = CallMapping.approvePrompt(approve())
        assertTrue(prompt, prompt.contains("妈妈"))
        assertTrue("the body is read as-is, not summarised", prompt.contains("我今晚七点到家"))
        assertTrue("it says how to accept", prompt.contains("确认发送"))
    }

    @Test
    fun aLongBodyIsNotTruncatedInThePrompt() {
        // Truncating the sentence someone is agreeing to is worse than a long sentence.
        val body = "正文".repeat(300)
        assertTrue(CallMapping.approvePrompt(approve(body = body)).contains(body))
    }

    // ---- terminal lines -----------------------------------------------------------------------

    @Test
    fun onlyTerminalTasksHaveALine() {
        assertNull(CallMapping.terminalLine(task(state = TaskState.Running)))
        assertNull(CallMapping.terminalLine(task(state = TaskState.YourTurn)))
        assertTrue(CallMapping.terminalLine(task(state = TaskState.Done)) != null)
        assertTrue(CallMapping.terminalLine(task(state = TaskState.Failed)) != null)
        assertTrue(CallMapping.terminalLine(task(state = TaskState.Stopped)) != null)
        assertTrue(CallMapping.terminalLine(task(state = TaskState.NeedsYou)) != null)
    }

    @Test
    fun theDoneLineNamesTheAppSoTheOwnerCanTellWhatHappened() {
        val line = CallMapping.terminalLine(task(state = TaskState.Done, app = "微信"))
        assertTrue(line, line!!.contains("微信"))
    }

    @Test
    fun theEndLinesDoNotClaimASendTheTaskNeverMade() {
        val done = CallMapping.terminalLine(task(state = TaskState.Done, app = "设置"))!!
        assertFalse(done, done.contains("发"))
        val failed = CallMapping.terminalLine(task(state = TaskState.Failed))!!
        assertFalse(failed, failed.contains("发"))
        assertEquals("模型服务拒绝了密钥", CallMapping.terminalLine(task(state = TaskState.Failed).copy(reason = "模型服务拒绝了密钥")))
    }

    // ---- the panel ----------------------------------------------------------------------------

    @Test
    fun aWaitingApprovalOutranksEverythingTheCatIsDoing() {
        val card = approve()
        val ui = CallMapping.ui(
            conv = ConvState.Speaking("正在说一句很长的话"),
            agent = AgentUiState(rows = listOf(task()), waiting = card),
        )
        assertTrue("an unanswered send owns the screen: $ui", ui is CallUi.Confirm)
        assertEquals("the card shown is the card waiting", card.requestId, (ui as CallUi.Confirm).approve.requestId)
        assertFalse("the window is closed until the prompt finished", ui.windowOpen)
    }

    @Test
    fun aFinishedTaskKeepsTheInterruptControlUntilPlaybackEnds() {
        val agent = AgentUiState(rows = listOf(task(state = TaskState.Done)))
        val speaking = CallMapping.ui(ConvState.Speaking("上一句"), agent)
        assertEquals(CallUi.Speaking("上一句"), speaking)
        assertTrue(CallMapping.listens(speaking, muted = false))
        assertTrue(CallMapping.ui(ConvState.Listening(), agent) is CallUi.Finished)
    }

    @Test
    fun aFailedTaskOffersRetryAndAStoppedOneDoesNot() {
        val failed = CallMapping.ui(ConvState.Listening(), AgentUiState(rows = listOf(task(state = TaskState.Failed))))
        assertTrue((failed as CallUi.Problem).retry)
        val stopped = CallMapping.ui(ConvState.Listening(), AgentUiState(rows = listOf(task(state = TaskState.Stopped))))
        assertFalse((stopped as CallUi.Finished).line.isBlank())
    }

    @Test
    fun theConversationsOwnStatesMapOneToOne() {
        val idle = AgentUiState()
        assertEquals(CallUi.Listening(), CallMapping.ui(ConvState.Listening(0), idle))
        assertEquals(CallUi.Thinking, CallMapping.ui(ConvState.Recognizing, idle))
        assertEquals(CallUi.Thinking, CallMapping.ui(ConvState.Thinking, idle))
        assertEquals(
            CallUi.Speaking("念这一句"),
            CallMapping.ui(ConvState.Speaking("念这一句"), idle),
        )
        assertEquals(
            "a finished conversation says so rather than looking live",
            CallUi.Finished("对话已结束。"),
            CallMapping.ui(ConvState.Ended, idle),
        )
    }

    @Test
    fun anOpenWindowShowsTheConfirmCardWithItsWindowOpen() {
        val ui = CallMapping.ui(
            conv = ConvState.AwaitingConfirm("要发送吗"),
            agent = AgentUiState(waiting = approve()),
            windowOpen = true,
        )
        assertTrue((ui as CallUi.Confirm).windowOpen)
    }

    @Test
    fun mutingShowsListeningRatherThanWhateverWasHappening() {
        val ui = CallMapping.ui(ConvState.Speaking("说到一半"), AgentUiState(), muted = true)
        assertEquals("mute is a state the panel shows plainly", CallUi.Listening(), ui)
    }

    // ---- the microphone gate ------------------------------------------------------------------

    @Test
    fun theMicrophoneIsClosedWhileTheUnlockIsUp() {
        // A human is confirming a send on screen; audio captured then could be taken for a command.
        assertFalse(CallMapping.listens(CallUi.Verifying, muted = false))
        assertFalse(CallMapping.listens(CallUi.Finished("完了"), muted = false))
        assertFalse(CallMapping.listens(CallUi.Problem("失败", retry = true), muted = false))
    }

    @Test
    fun theMicrophoneIsOpenWhileListeningAndWhileTheCatTalks() {
        assertTrue(CallMapping.listens(CallUi.Listening(), muted = false))
        // Speaking must keep capturing: a barge-in is impossible from a closed microphone.
        assertTrue(CallMapping.listens(CallUi.Speaking("在说"), muted = false))
        assertTrue(CallMapping.listens(CallUi.Confirm(approve(), windowOpen = true), muted = false))
    }

    @Test
    fun muteWinsOverEveryOtherState() {
        for (ui in listOf(
            CallUi.Listening(),
            CallUi.Thinking,
            CallUi.Speaking("说"),
            CallUi.Confirm(approve(), windowOpen = true),
        )) {
            assertFalse("$ui must not capture while muted", CallMapping.listens(ui, muted = true))
        }
    }
}

/**
 * The confirm gate on its own: the "exactly once" rule that a button tap and a spoken phrase race for.
 */
class ConfirmGateTest {

    private val approve = Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "到家了", requestId = 1001)
    private val next = Waiting.Approve(app = "M0 Inbox", to = "爸爸", body = "另一条", requestId = 1002)

    @Test
    fun theFirstAnswerForAnApprovalWins() {
        val gate = ConfirmGate()
        assertTrue(gate.consume(approve, ConfirmAnswer.CONFIRMED))
        assertFalse("a second allow must not send again", gate.consume(approve, ConfirmAnswer.CONFIRMED))
        assertFalse("nor may a deny undo it", gate.consume(approve, ConfirmAnswer.DENIED))
        assertEquals(ConfirmAnswer.CONFIRMED, gate.answerFor(approve))
    }

    @Test
    fun aDenyAlsoSealsTheApproval() {
        val gate = ConfirmGate()
        assertTrue(gate.consume(approve, ConfirmAnswer.DENIED))
        assertFalse(gate.consume(approve, ConfirmAnswer.CONFIRMED))
        assertEquals(ConfirmAnswer.DENIED, gate.answerFor(approve))
    }

    @Test
    fun aTimeoutDoesNotSealSoTheButtonsStillWork() {
        val gate = ConfirmGate()
        assertFalse("a timeout is not an answer", gate.consume(approve, ConfirmAnswer.TIMEOUT))
        assertFalse(gate.sealedFor(approve))
        assertTrue("the button still works after it", gate.consume(approve, ConfirmAnswer.CONFIRMED))
    }

    @Test
    fun anAnswerForOneApprovalDoesNotApplyToTheNext() {
        val gate = ConfirmGate()
        gate.consume(approve, ConfirmAnswer.CONFIRMED)
        assertFalse("the next card has not been decided", gate.sealedFor(next))
        assertNull(gate.answerFor(next))
        assertTrue("and it can be decided", gate.consume(next, ConfirmAnswer.DENIED))
    }

    @Test
    fun resetStartsAFreshDecision() {
        val gate = ConfirmGate()
        gate.consume(approve, ConfirmAnswer.CONFIRMED)
        gate.reset()
        assertFalse(gate.sealedFor(approve))
        assertTrue(gate.consume(approve, ConfirmAnswer.DENIED))
    }
}
