package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.crossapp.ApprovedSend
import dev.pocketagent.agent.crossapp.ConversationRef
import dev.pocketagent.agent.crossapp.SendLedger
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.secrets.PrefsKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * B4 at session start: a send the previous process reserved is a card the owner must read, and it offers no retry.
 *
 * The ledger is the real durable one over the session's own prefs file; the session is the real one. The assertion
 * that matters is the absent action: `RETRY_COMMAND` re-asks the engine, and for a send that may already have gone
 * that is the duplicate this card exists to prevent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SendRecoveryCardTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun draft() = ApprovedSend(
        runId = "run-1", approvalId = "ap-1", epoch = 1L, pkg = "com.tencent.mm",
        recipientRef = null, recipient = "妈妈", body = "你好",
        conversation = ConversationRef("com.tencent.mm", null, "chat-42"),
    )

    private fun session() = EngineSession(
        context = context,
        planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan =
                AgentPlan("t", "A", "pkg.a", "", "", emptyList())
        },
        clock = { 1_000L },
        texts = FixedTexts,
        runModePreference = { RunMode.Foreground },
        engineProbe = { null },
        memory = null,
        queue = FollowUpQueue(),
        apps = { pkg -> InstalledApps.Result.Refused(LaunchTarget.Refusal.NOT_INSTALLED) },
        launcher = {},
    )

    @Test
    fun aReservedSendFromAnEarlierRunBecomesAnUnconfirmedCardWithNoRetry() {
        val prefs = context.getSharedPreferences(EngineSession.SEND_LEDGER_PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val send = draft()
        assertTrue(SendLedger(PrefsKeyValueStore(prefs), { 1_000L }).beginDispatch(send) is SendLedger.DispatchBegin.Recorded)

        val session = session()
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && session.notices.value.isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()
            val notice = session.notices.value.single()
            assertEquals(SessionNoticeKind.RESULT_UNKNOWN, notice.kind)
            assertEquals(FixedTexts.text(TextKey.SendRecoveryPending), notice.text)
            assertEquals("the only action is looking at the app", SessionNoticeAction.OPEN_APP, notice.action)
            assertEquals("one card for all unknown sends", "recovery", notice.dedupeKey)
            assertFalse(
                "a send that may have gone is never re-asked",
                session.notices.value.any { it.action == SessionNoticeAction.RETRY_COMMAND },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun aCleanLedgerShowsNoRecoveryCard() {
        val prefs = context.getSharedPreferences(EngineSession.SEND_LEDGER_PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val session = session()
        try {
            repeat(30) { shadowOf(Looper.getMainLooper()).idle() }
            assertTrue(session.notices.value.isEmpty())
        } finally {
            session.close()
        }
    }
}
