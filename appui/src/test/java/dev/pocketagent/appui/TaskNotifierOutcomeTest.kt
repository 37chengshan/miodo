package dev.pocketagent.appui

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.ModelSuggestion
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * F6a / NOT01: the task notification's end states, its one-shot ending, and the rule that a leftover notification
 * can approve nothing.
 *
 * The three sentences this pins:
 *  - a failed run says **why** and opens the page that fixes it;
 *  - the ending is announced **once**, however many times the same finished task is projected;
 *  - the lock screen sees the app's name and **nothing about the work**, and a notification built for an earlier wait
 *    cannot answer a later one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskNotifierOutcomeTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    @Before fun reset() { NotificationActions.resetForTest() }

    private fun task(
        state: TaskState,
        id: Long = 1,
        reason: String? = null,
        suggestion: ModelSuggestion? = null,
    ) = Row.Task(id, "t", "Settings", "com.android.settings", emptyList(), emptyList(), state, 0L, reason = reason, suggestion = suggestion)

    private fun running(id: Long = 1) = AgentUiState(rows = listOf(task(TaskState.Running, id)))

    private fun text(id: Int) = shadowOf(nm).getNotification(id).extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()

    // --- the ending says why -----------------------------------------------------------------------------------

    /** A failure leads with its reason; the model's last sentence is usually about the screen it gave up on. */
    @Test
    fun aFailureLeadsWithItsReasonNotTheModelsLastWords() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(
            task(TaskState.Failed, reason = "模型服务拒绝了这把密钥", suggestion = ModelSuggestion.ModelAndKey),
            Row.Assistant(2, "我看到设置页了，但没法继续"),
        )), foreground = false)
        assertEquals("模型服务拒绝了这把密钥", text(TaskNotifier.ID_RESULT))
    }

    @Test
    fun aFinishedRunKeepsTheModelsAnswer() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(
            task(TaskState.Done),
            Row.Assistant(2, "安卓版本是 **14**。"),
        )), foreground = false)
        assertEquals("安卓版本是 14。", text(TaskNotifier.ID_RESULT))
    }

    /** The tap lands on the fixing page, not on the chat: that is the "entry point" half of NOT01. */
    @Test
    fun aFailureTheOwnerCanFixOpensThePageThatFixesIt() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Failed, reason = "密钥被拒", suggestion = ModelSuggestion.ModelAndKey))), foreground = false)
        val intent = shadowOf(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT).contentIntent).savedIntent
        assertEquals("model", intent.getStringExtra("page"))
        assertEquals(MainActivity::class.java.name, intent.component?.className)
    }

    @Test
    fun aPlainEndingOpensTheApp() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Done))), foreground = false)
        val intent = shadowOf(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT).contentIntent).savedIntent
        assertNull(intent.getStringExtra("page"))
    }

    // --- the ending happens once -------------------------------------------------------------------------------

    /** A conversation reload re-projects the same finished task; it must not ring a second time. */
    @Test
    fun theSameEndingIsAnnouncedOnce() {
        val n = TaskNotifier(ctx)
        val over = AgentUiState(rows = listOf(task(TaskState.Failed, reason = "没网")))
        n.update(running(), foreground = false)
        n.update(over, foreground = false)
        assertTrue(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT) != null)
        nm.cancel(TaskNotifier.ID_RESULT)
        // The same run, read again by a collector that attaches late (a new Activity, the overlay).
        n.update(over, foreground = false)
        assertNull("the same ending must not be announced twice", shadowOf(nm).getNotification(TaskNotifier.ID_RESULT))
    }

    @Test
    fun twoDifferentRunsEachGetTheirOwnEnding() {
        val n = TaskNotifier(ctx)
        n.update(running(1), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Done, id = 1))), foreground = false)
        nm.cancel(TaskNotifier.ID_RESULT)
        n.update(running(2), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Failed, id = 2, reason = "第二次"))), foreground = false)
        assertEquals("第二次", text(TaskNotifier.ID_RESULT))
    }

    @Test
    fun aTaskThatEndsInTheForegroundSaysNothing() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Done))), foreground = true)
        assertNull(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT))
    }

    @Test
    fun aTaskResolvedBeforeItWasEverShownSaysNothing() {
        val n = TaskNotifier(ctx)
        n.update(AgentUiState(rows = listOf(task(TaskState.Done))), foreground = false)
        assertNull(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT))
    }

    // --- the lock screen --------------------------------------------------------------------------------------

    /** NOT01: the lock screen shows the app's name. Not the recipient, not the step, not "needs you". */
    @Test
    fun theLockScreenSeesTheAppsNameAndNothingAboutTheWork() {
        val n = TaskNotifier(ctx)
        val ui = running().copy(waiting = Waiting.Handoff)
        n.update(ui, foreground = false)
        val shown = shadowOf(nm).getNotification(TaskNotifier.ID_PROGRESS)
        assertEquals(ctx.getString(R.string.app_name), shown.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
        assertEquals("Settings", shown.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
        assertTrue(shown.publicVersion.actions.isNullOrEmpty())
    }

    @Test
    fun aQuestionIsNeverOnTheLockScreen() {
        val n = TaskNotifier(ctx)
        val ask = WaitingForOwner(5, WaitingForOwner.Kind.Question, "用哪个账号？", WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question), 0L)
        n.update(running(), foreground = false, owner = ask)
        val publicText = shadowOf(nm).getNotification(TaskNotifier.ID_PROGRESS).publicVersion
            .extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        assertFalse("the question must not leak: $publicText", publicText.orEmpty().contains("账号"))
        assertEquals("Settings", publicText)
    }

    @Test
    fun anEndingIsNeverOnTheLockScreen() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(task(TaskState.Done), Row.Assistant(2, "验证码是 4821"))), foreground = false)
        val publicText = shadowOf(nm).getNotification(TaskNotifier.ID_RESULT).publicVersion
            .extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        assertFalse("the answer must not leak: $publicText", publicText.orEmpty().contains("4821"))
        assertEquals("Settings", publicText)
    }

    // --- a leftover notification approves nothing --------------------------------------------------------------

    /** The old bug: one PendingIntent per action meant a later wait rewrote an earlier notification's key. */
    @Test
    fun twoWaitsGetTwoDistinctPendingIntents() {
        val first = NotificationActions.pending(ctx, NotificationActions.ANSWER, 7, mutable = true)
        val second = NotificationActions.pending(ctx, NotificationActions.ANSWER, 8, mutable = true)
        assertNotEquals(first, second)
        // Their extras name their own waits: the very thing that used to be rewritten under an on-screen notification.
        assertEquals(7, shadowOf(first).savedIntent.getIntExtra(NotificationActions.EXTRA_KEY, -1))
        assertEquals(8, shadowOf(second).savedIntent.getIntExtra(NotificationActions.EXTRA_KEY, -1))
        assertNotEquals(
            shadowOf(first).savedIntent.data,
            shadowOf(second).savedIntent.data,
        )
    }

    @Test
    fun aPendingIntentForAnEarlierWaitKeepsItsOwnKey() {
        // Build for wait 1, then a new wait 2 arrives and a *fresh* intent is built for it; the first one must still
        // say 1, or the notification in the shade would answer the new question.
        val forOne = NotificationActions.pending(ctx, NotificationActions.ANSWER, 1, mutable = false)
        NotificationActions.pending(ctx, NotificationActions.ANSWER, 2, mutable = false)
        assertEquals(1, shadowOf(forOne).savedIntent.getIntExtra(NotificationActions.EXTRA_KEY, -1))
    }

    @Test
    fun aStaleWaitCannotAnswer() {
        assertFalse(NotificationActionRules.mayAct(NotificationActions.HANDLED, 3, currentKey = 4, consumed = emptySet()))
        assertFalse(NotificationActionRules.mayAct(NotificationActions.SKIP, 3, currentKey = 4, consumed = emptySet()))
        assertFalse(NotificationActionRules.mayAct(NotificationActions.ANSWER, 3, currentKey = 4, consumed = emptySet()))
    }

    @Test
    fun aWaitThatEndedCannotBeAnswered() {
        assertFalse(NotificationActionRules.mayAct(NotificationActions.ANSWER, 4, currentKey = null, consumed = emptySet()))
    }

    @Test
    fun oneActionPerWait() {
        // The first tap on a heads-up is honoured; the second finds its key consumed and does nothing.
        assertTrue(NotificationActionRules.mayAct(NotificationActions.HANDLED, 4, currentKey = 4, consumed = emptySet()))
        assertFalse(NotificationActionRules.mayAct(NotificationActions.SKIP, 4, currentKey = 4, consumed = setOf(4)))
    }

    /** Stop is not an approval: a Stop that does nothing because its wait ended is worse than a redundant one. */
    @Test
    fun stopIsAlwaysAllowed() {
        assertTrue(NotificationActionRules.mayAct(NotificationActions.STOP, -1, currentKey = null, consumed = emptySet()))
        assertTrue(NotificationActionRules.mayAct(NotificationActions.STOP, 4, currentKey = 9, consumed = setOf(4)))
    }

    /** An approval has no buttons at all — the page authenticates, a notification cannot. */
    @Test
    fun anApprovalStillHasNoButtons() {
        val n = TaskNotifier(ctx)
        n.update(running().copy(waiting = Waiting.Approve("M0 Inbox", "妈妈", "hi", 1)), foreground = false)
        assertTrue(shadowOf(nm).getNotification(TaskNotifier.ID_PROGRESS).actions.isNullOrEmpty())
    }

    /** The real receiver path: a stale intent, delivered, must leave the session alone. */
    @Test
    fun aDeliveredStaleIntentChangesNothing() {
        val session = RecordingSession()
        SessionHolder.installForTest(session)
        try {
            val answered = WaitingForOwner(11, WaitingForOwner.Kind.Question, "q", WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question), 0L)
            session.owner.value = answered
            // An intent built for wait 3, delivered while wait 11 is current.
            val stale = Intent(ctx, NotificationActions::class.java)
                .setAction(NotificationActions.ANSWER)
                .putExtra(NotificationActions.EXTRA_KEY, 3)
            NotificationActions().onReceive(ctx, stale)
            assertEquals(emptyList<String>(), session.sent)
        } finally {
            SessionHolder.resetForTest()
        }
    }

    @Test
    fun aDeliveredCurrentIntentIsHonouredOnce() {
        val session = RecordingSession()
        SessionHolder.installForTest(session)
        try {
            session.owner.value = WaitingForOwner(12, WaitingForOwner.Kind.Captcha, null, WaitingForOwner.actionsFor(WaitingForOwner.Kind.Captcha), 0L)
            val handled = Intent(ctx, NotificationActions::class.java)
                .setAction(NotificationActions.HANDLED)
                .putExtra(NotificationActions.EXTRA_KEY, 12)
            NotificationActions().onReceive(ctx, handled)
            // The receiver hands the work to an IO coroutine under goAsync; wait for it rather than assume a thread.
            awaitUntil { session.handled == 1 }
            // The same notification tapped again: the key was consumed, so nothing happens.
            NotificationActions().onReceive(ctx, handled)
            Thread.sleep(200)
            assertEquals(1, session.handled)
        } finally {
            SessionHolder.resetForTest()
        }
    }

    /** Polls a condition for a bounded moment: the receiver's work runs off the main thread. */
    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("condition never held", condition())
    }

    private class RecordingSession : dev.pocketagent.agent.AgentSession {
        val owner = kotlinx.coroutines.flow.MutableStateFlow<WaitingForOwner?>(null)
        val sent = mutableListOf<String>()
        var handled = 0
        override val state = kotlinx.coroutines.flow.MutableStateFlow(AgentUiState())
        override val waitingForOwner: kotlinx.coroutines.flow.StateFlow<WaitingForOwner?> = owner
        override fun send(text: String) { sent += text }
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}
        override fun reset() {}
        override fun restore(rows: List<Row>) = false
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun close() {}
        override fun ownerHandled() { handled++ }
    }

    private companion object {
        val unused = Uri.parse("pocketagent://unused")
    }
}
