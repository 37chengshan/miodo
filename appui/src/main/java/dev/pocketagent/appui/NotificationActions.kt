package dev.pocketagent.appui

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The task notification's buttons (W2b, after Mika's TaskService actions): stop, handled, skip, and a reply field.
 *
 * Every intent names the wait it was built for; an answer for a wait that is no longer current does nothing, so a
 * notification left over from an earlier question cannot answer a later one. Not exported: only our own
 * PendingIntents reach it. "Handled" moves the app back from the owner's screen (a shell round trip), so the work runs
 * off the main thread under goAsync.
 *
 * F6a/NOT01 adds two rules on top, and they are the ones that make a leftover notification harmless:
 *
 *  - **Each wait gets its own PendingIntent.** [pending] used to be keyed by the action alone, so a second wait
 *    reused the same `PendingIntent` object and `FLAG_UPDATE_CURRENT` rewrote its extras: the *old* notification's
 *    "回答" button then carried the *new* wait's key, passed the key check, and answered a question it was never
 *    shown for. The wait key is now part of both the request code and the intent's data, so an old notification
 *    keeps its old key and is refused.
 *  - **One action per wait.** [NotificationActionRules] refuses a second delivery for a key it already answered,
 *    which is what a double tap on a stale heads-up produces.
 */
class NotificationActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = SessionHolder.session ?: return
        val what = intent.action ?: return
        val key = intent.getIntExtra(EXTRA_KEY, -1)
        val current = session.waitingForOwner.value?.waitKey
        if (!NotificationActionRules.mayAct(what, key, current, consumed)) return
        if (what != STOP) consumed += key
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(EXTRA_REPLY)?.toString()
        // Null when the receiver is called directly rather than by the system (a test): there is nothing to finish then,
        // and a finish() on null in the finally leaked into the next coroutine test as an uncaught NPE.
        val done: PendingResult? = goAsync()
        scope.launch {
            try {
                when (what) {
                    STOP -> kotlinx.coroutines.withContext(Dispatchers.Main) { session.stop() }
                    HANDLED -> session.ownerHandled()
                    SKIP -> session.ownerSkipped()
                    ANSWER -> if (!reply.isNullOrBlank()) session.send(reply.trim())
                }
            } finally {
                done?.finish()
            }
        }
    }

    companion object {
        const val STOP = "dev.pocketagent.appui.action.STOP"
        const val HANDLED = "dev.pocketagent.appui.action.HANDLED"
        const val SKIP = "dev.pocketagent.appui.action.SKIP"
        const val ANSWER = "dev.pocketagent.appui.action.ANSWER"
        const val EXTRA_KEY = "wait_key"
        const val EXTRA_REPLY = "reply"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Wait keys this process has already answered from a notification.
         *
         * Process-scoped because the receiver's instances are not (one per delivery): a set on the object is the
         * only place that remembers. Keys are never reused inside a process — `EngineSession` increments `waitKey`
         * for every wait — so a set of them is exactly "already answered".
         */
        internal val consumed: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** Tests only: a fresh process, with nothing answered yet. */
        internal fun resetForTest() = consumed.clear()

        /**
         * A reply needs a mutable PendingIntent (the system writes the typed text into it); the rest stay immutable.
         *
         * The request code and the data URI both name the wait. Two waits therefore get two distinct PendingIntents
         * instead of one whose extras are rewritten under a notification that is still on screen.
         */
        fun pending(ctx: Context, what: String, key: Int, mutable: Boolean): PendingIntent = PendingIntent.getBroadcast(
            ctx, requestCode(what, key),
            Intent(ctx, NotificationActions::class.java).setAction(what)
                .setData(android.net.Uri.parse("pocketagent://notif/$what/$key"))
                .putExtra(EXTRA_KEY, key),
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )

        /** Deterministic and distinct per (action, wait); negative keys (a running task's Stop) stay distinct too. */
        internal fun requestCode(what: String, key: Int): Int = (what.hashCode() * 31) xor key
    }
}

/**
 * Whether a delivered action may act at all.
 *
 * Pure so the rule is one readable line and testable without a receiver: "Stop is always honoured" (stopping is not
 * an approval, and a stop button that does nothing is worse than a redundant one); everything else needs the wait it
 * was built for to be the current one, and must not have been answered already.
 */
object NotificationActionRules {
    fun mayAct(what: String, key: Int, currentKey: Int?, consumed: Set<Int>): Boolean = when {
        what == NotificationActions.STOP -> true
        currentKey == null -> false
        key != currentKey -> false
        key in consumed -> false
        else -> what == NotificationActions.HANDLED || what == NotificationActions.SKIP || what == NotificationActions.ANSWER
    }
}
