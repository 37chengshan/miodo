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

/**
 * The task notification's buttons (W2b, after Mika's TaskService actions): stop, handled, skip, and a reply field.
 *
 * Every intent names the wait it was built for; an answer for a wait that is no longer current does nothing, so a
 * notification left over from an earlier question cannot answer a later one. Not exported: only our own
 * PendingIntents reach it. "Handled" moves the app back from the owner's screen (a shell round trip), so the work runs
 * off the main thread under goAsync.
 */
class NotificationActions : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = SessionHolder.session ?: return
        val key = intent.getIntExtra(EXTRA_KEY, -1)
        val current = session.waitingForOwner.value
        val what = intent.action ?: return
        // Stop is always honoured; everything else only for the wait it was made for.
        if (what != STOP && (current == null || current.waitKey != key)) return
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(EXTRA_REPLY)?.toString()
        val done = goAsync()
        scope.launch {
            try {
                when (what) {
                    STOP -> kotlinx.coroutines.withContext(Dispatchers.Main) { session.stop() }
                    HANDLED -> session.ownerHandled()
                    SKIP -> session.ownerSkipped()
                    ANSWER -> if (!reply.isNullOrBlank()) session.send(reply.trim())
                }
            } finally {
                done.finish()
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

        /** A reply needs a mutable PendingIntent (the system writes the typed text into it); the rest stay immutable. */
        fun pending(ctx: Context, what: String, key: Int, mutable: Boolean): PendingIntent = PendingIntent.getBroadcast(
            ctx, what.hashCode(),
            Intent(ctx, NotificationActions::class.java).setAction(what).putExtra(EXTRA_KEY, key),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
