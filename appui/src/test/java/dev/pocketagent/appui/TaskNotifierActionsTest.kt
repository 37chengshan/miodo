package dev.pocketagent.appui

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** W2b: which buttons the task notification carries, by state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskNotifierActionsTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    private fun running() = AgentUiState(rows = listOf(Row.Task(1, "t", "Settings", "com.android.settings", emptyList(), emptyList(), TaskState.Running, 0L)))

    private fun labels(): List<String> =
        shadowOf(nm).getNotification(TaskNotifier.ID_PROGRESS).actions.orEmpty().map { it.title.toString() }

    @Test
    fun aRunningTaskCanBeStopped() {
        TaskNotifier(ctx).update(running(), foreground = false)
        assertEquals(listOf(ctx.getString(R.string.notif_stop)), labels())
    }

    @Test
    fun aQuestionCanBeAnsweredFromTheNotification() {
        val ask = WaitingForOwner(7, WaitingForOwner.Kind.Question, "哪个账号？", WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question), 0L)
        TaskNotifier(ctx).update(running(), foreground = false, owner = ask)
        val actions = shadowOf(nm).getNotification(TaskNotifier.ID_PROGRESS).actions.orEmpty()
        assertEquals(ctx.getString(R.string.notif_reply), actions.first().title.toString())
        assertTrue("the reply button has a text field", actions.first().remoteInputs?.isNotEmpty() == true)
        assertTrue(ctx.getString(R.string.notif_stop) in actions.map { it.title.toString() })
    }

    @Test
    fun afterATakeOverHandledIsOneTapAway() {
        val captcha = WaitingForOwner(8, WaitingForOwner.Kind.Captcha, null, WaitingForOwner.actionsFor(WaitingForOwner.Kind.Captcha), 0L)
        TaskNotifier(ctx).update(running(), foreground = false, owner = captcha)
        assertEquals(
            listOf(ctx.getString(R.string.owner_handled), ctx.getString(R.string.owner_skip), ctx.getString(R.string.notif_stop)),
            labels(),
        )
    }

    @Test
    fun aPaymentIsNeverSkippedFromTheNotification() {
        val pay = WaitingForOwner(9, WaitingForOwner.Kind.Payment, null, WaitingForOwner.actionsFor(WaitingForOwner.Kind.Payment), 0L)
        TaskNotifier(ctx).update(running(), foreground = false, owner = pay)
        assertTrue(ctx.getString(R.string.owner_skip) !in labels())
    }

    /** Walkthrough 11-20: a handoff rang a heads-up over the card the owner was already reading. */
    @Test
    fun aHandoffRingsOnlyWhenTheOwnerIsElsewhere() {
        val ui = running().copy(waiting = Waiting.Handoff)
        TaskNotifier(ctx).update(ui, foreground = true)
        assertEquals(null, shadowOf(nm).getNotification(TaskNotifier.ID_ATTENTION))
        TaskNotifier(ctx).update(ui.copy(rows = ui.rows), foreground = false)
        assertTrue(shadowOf(nm).getNotification(TaskNotifier.ID_ATTENTION) != null)
    }

    @Test
    fun anApprovalHasNoButtons() {
        // The approval page authenticates; a notification button cannot, so it offers none — not even Stop, which
        // would sit next to the request it does not answer.
        val ui = running().copy(waiting = Waiting.Approve("M0 Inbox", "妈妈", "hi", 1))
        TaskNotifier(ctx).update(ui, foreground = false)
        assertEquals(emptyList<String>(), labels())
    }

    /** 5560, 11-24: a task on the owner's own screen ended in another app and its answer was nowhere to be seen. */
    @Test
    fun aTaskThatEndsElsewhereShowsItsAnswerButNotOnTheLockScreen() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        val task = running().rows.single() as Row.Task
        n.update(AgentUiState(rows = listOf(Row.Assistant(9, "以前的回答"), task.copy(state = TaskState.Done), Row.Assistant(2, "安卓版本是 **14**。"))), foreground = false)
        val shown = shadowOf(nm).getNotification(TaskNotifier.ID_RESULT)
        assertEquals("安卓版本是 14。", shown.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, shown.visibility)
        assertEquals("Settings", shown.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        val channel = nm.getNotificationChannel(shown.channelId)
        assertEquals("seen", NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals("not heard", null, channel.sound)
    }

    @Test
    fun theResultGoesOnceTheOwnerIsBackInTheApp() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        val over = AgentUiState(rows = listOf((running().rows.single() as Row.Task).copy(state = TaskState.Done)))
        n.update(over, foreground = false)
        assertTrue(shadowOf(nm).getNotification(TaskNotifier.ID_RESULT) != null)
        n.update(over, foreground = true)
        assertEquals(null, shadowOf(nm).getNotification(TaskNotifier.ID_RESULT))
    }

    @Test
    fun aTaskThatEndsWithNothingSaidNamesTheAppOnly() {
        val n = TaskNotifier(ctx)
        n.update(running(), foreground = false)
        n.update(AgentUiState(rows = listOf(Row.Assistant(9, "以前的回答"), (running().rows.single() as Row.Task).copy(state = TaskState.Failed))), foreground = false)
        assertEquals("Settings", shadowOf(nm).getNotification(TaskNotifier.ID_RESULT).extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun theLocalisedContextIsResolvedPerReadNotAtConstruction() {
        // b10 item 4. Rendering both languages needs a locale switch Robolectric does not replay through
        // createConfigurationContext, so the rule is pinned where it is decidable: `ctx` has no backing field (it is
        // a getter, re-reading the locale on every use) and the cache is keyed by the language tag.
        //
        // A captured context is caught by the same check: Kotlin gives an `val ctx = …` a backing field named `ctx`.
        val fields = TaskNotifier::class.java.declaredFields.map { it.name }
        assertFalse("a captured localised context: $fields", "ctx" in fields)
        assertTrue("the base context is what is captured", "baseContext" in fields)
        assertTrue("the cache is keyed by a language tag", "localizedCache" in fields)
    }

    /** Applies a per-app locale the way the system does, and restores it after the test. */
    private fun setAppLocales(locale: java.util.Locale) {
        val lm = ctx.getSystemService(android.app.LocaleManager::class.java)
        lm.applicationLocales = android.os.LocaleList(locale)
    }
}
