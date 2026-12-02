package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.crossapp.*
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.contracts.*
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.PrefsKeyValueStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalSendReviewTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val crypto = AesGcmCrypto()
    private var calls = 0
    private val draft = ApprovedSend("old-run", "old-card", 1, "test.chat", null, "Test peer", "private review body",
        conversation = ConversationRef("test.chat", null, "chat-42"))
    private fun ledger() = SendLedger(
        PrefsKeyValueStore(context.getSharedPreferences(EngineSession.SEND_LEDGER_PREFS, Context.MODE_PRIVATE)),
        recoveryCodec = SendRecoveryCodec(crypto),
    )
    @Before fun prepare() {
        context.getSharedPreferences(EngineSession.SEND_LEDGER_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val elements = listOf(
            Element("conv:chat-42", ElementRole.TEXT, "Test peer", pkg = "test.chat", windowId = 1, bounds = Bounds(0, 0, 200, 100)),
            Element("box", ElementRole.EDIT_TEXT, value = draft.body, pkg = "test.chat", windowId = 1, bounds = Bounds(0, 100, 200, 200)),
        )
        val before = Observation("old-run", 1, 1_000, 1, windows = listOf(Window("test.chat", WindowType.APPLICATION)), elements = elements)
        assertTrue(ledger().beginDispatch(draft, before = before) is SendLedger.DispatchBegin.Recorded)
    }
    private fun session() = EngineSession(
        context, object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                calls++
                error("local review must never call a model")
            }
        },
        engineProbe = { null }, memory = null, queue = FollowUpQueue(), texts = FixedTexts,
        apps = { error("local review must never open an app") },
        launcher = { error("local review must never launch") }, sendRecoveryCrypto = crypto,
    )
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("condition was not reached", condition())
    }

    @Test fun theExistingInputCanReviewASendAfterRestartWithoutModelOrDeviceWork() {
        val session = session()
        try {
            session.send("Review unconfirmed sends")
            await { session.waitingForOwner.value != null }
            val waiting = session.waitingForOwner.value!!
            assertFalse("framework question is not model speech", waiting.modelQuestion)
            assertTrue(waiting.detail!!.contains(draft.body))
            assertTrue(session.state.value.rows.none { it is Row.Assistant })
            session.send("not sent")
            await { ledger().outcome(draft.ledgerKey) == DeliveryResult.NotSent }
            assertTrue(session.state.value.rows.none { it is Row.Task || it is Row.Assistant })
            assertEquals(0, calls)
            assertNull(ledger().recoverySnapshot(draft.ledgerKey))
        } finally { session.close() }
    }

    @Test fun cancellingTheReviewLeavesTheUnknownSendProtected() {
        val session = session()
        try {
            session.reviewUnconfirmedSends()
            await { session.waitingForOwner.value != null }
            session.stop()
            await { session.waitingForOwner.value == null }
            assertTrue(ledger().conflicts(draft.copy(runId = "later")))
            assertEquals(0, calls)
        } finally { session.close() }
    }

    /**
     * U14 (12-02): 核对 used to answer "no record" with a second unknown-result warning and leave the first strip up,
     * so the button led nowhere the owner could clear. With nothing left in the ledger the review now closes that strip
     * and states the outcome once; the anti-replay ledger is untouched.
     */
    @Test fun aReviewWithNothingToReadClosesTheCheckStripAndSaysSoOnce() {
        val session = session()
        try {
            context.getSharedPreferences(EngineSession.SEND_LEDGER_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            session.reviewUnconfirmedSends()
            await { session.notices.value.any { it.kind == SessionNoticeKind.SEND_RECOVERED } }
            assertTrue(session.notices.value.none { it.kind == SessionNoticeKind.RESULT_UNKNOWN })
            assertEquals(0, calls)
        } finally { session.close() }
    }
}
