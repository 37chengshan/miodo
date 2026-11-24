package dev.pocketagent.appui.ui

import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The parts of B8/C7/C8 that are pure functions or intent construction, on the JVM. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiBehaviourTest {

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    // ---- C7: a shortcut never silently replaces a draft ----

    @Test
    fun aShortcutOnAnEmptyDraftBecomesTheDraft() {
        assertEquals("给妈妈发消息", mergeDraft("", "给妈妈发消息"))
        assertEquals("给妈妈发消息", mergeDraft("   ", "给妈妈发消息"))
    }

    @Test
    fun aShortcutAppendsToAnExistingDraft() {
        val merged = mergeDraft("先打个电话", "给妈妈发消息")
        assertTrue("the typed text is still there: $merged", merged.startsWith("先打个电话"))
        assertTrue(merged.contains("给妈妈发消息"))
        assertEquals("先打个电话 给妈妈发消息", merged)
    }

    @Test
    fun tappingTheSameShortcutTwiceDoesNotDuplicateIt() {
        val once = mergeDraft("x", "打开微信")
        assertEquals(once, mergeDraft(once, "打开微信"))
    }

    @Test
    fun anEnglishDraftJoinsWithASpace() {
        assertEquals("Call Mom first. Open WeChat", mergeDraft("Call Mom first.", "Open WeChat"))
    }

    // ---- notices: two at most, and an unknown result is never the one left out ----

    @Test
    fun anUnknownResultIsAlwaysAmongTheNoticesShown() {
        fun n(id: Long, kind: dev.pocketagent.agent.SessionNoticeKind) = dev.pocketagent.agent.SessionNotice(id, kind, "x")
        val shown = noticesToShow(listOf(n(1, dev.pocketagent.agent.SessionNoticeKind.RESULT_UNKNOWN), n(2, dev.pocketagent.agent.SessionNoticeKind.TRIGGER_QUEUED),
            n(3, dev.pocketagent.agent.SessionNoticeKind.TERMINAL_FAILED), n(4, dev.pocketagent.agent.SessionNoticeKind.MEMORY_RESULT)))
        assertEquals(listOf(1L, 4L), shown.map { it.id })
    }

    // ---- B8: the notification fallback lands on the app's own page ----

    @Test
    fun theNotificationFallbackIsTheAppNotificationPage() {
        val intent = notificationSettings(context)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    fun theDialogIsOnlyTriedWhileItCanStillDoSomething() {
        NotificationAsk.resetForTest(context)
        // No activity: there is nothing to show the dialog on, so the settings page is the answer.
        assertFalse(canAskNotifications(null, context))
        // Never asked and a live activity: ask the system first.
        assertTrue(canAskNotifications(android.app.Activity(), context))
        // Asked once and still denied: the system may refuse silently, so go to settings (B8).
        NotificationAsk.rememberAsked(context)
        assertFalse(canAskNotifications(android.app.Activity(), context))
        val fallback = notificationFallback(android.app.Activity(), context)
        assertEquals("a denied tap must open the app's notification page", Settings.ACTION_APP_NOTIFICATION_SETTINGS, fallback?.action)
        assertEquals(context.packageName, fallback?.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        NotificationAsk.resetForTest(context)
        // First run: ask the system, no navigation.
        assertEquals(null, notificationFallback(android.app.Activity(), context))
    }


    @Test
    fun everyDestructiveActionHasWords() {
        // The dialog reads these; a missing translation would surface an id in the dialog.
        for (id in listOf(
            R.string.confirm_new_title, R.string.confirm_new_body,
            R.string.confirm_open_title, R.string.confirm_open_body,
            R.string.confirm_delete_title, R.string.confirm_delete_body,
            R.string.confirm_stop_and_go, R.string.new_chat_needs_input,
        )) {
            assertTrue("string $id has text", context.getString(id).isNotBlank())
        }
    }
}
