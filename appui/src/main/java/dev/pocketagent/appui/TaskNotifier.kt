package dev.pocketagent.appui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting

/*
 * The one notification a task keeps while it runs (merged spec S34/S36, Android M1 cut):
 * - running: "Using <app>" + "Step n of m · <step>", with a timer; step changes never alert;
 * - approval: text changes, stays silent (M0-C is already asking); handoff: "needs you" channel, alerts once;
 *   no actions on either — the M0-C approval page stays the only place that can allow a send;
 * - over: if the app is in the background, one quiet result line; in the foreground it just goes away.
 * The lock screen sees only the app and the state, never the recipient or the message.
 */
class TaskNotifier(context: Context) {
    private val ctx = context.applicationContext
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private var shownTask: Long? = null
    private var lastKey: String? = null
    /** The current main notification; the run service shows it when it goes foreground (same id, so updates replace it). */
    @Volatile private var lastMain: Notification? = null

    /** For AgentRunService.notificationFactory: the id and what to show the moment the task starts. */
    fun foreground(): Pair<Int, Notification> = ID_PROGRESS to (lastMain ?: base(PROGRESS)
        .setContentTitle(ctx.getString(R.string.app_name)).setContentText(ctx.getString(R.string.notif_channel_progress))
        .setOngoing(true).setOnlyAlertOnce(true).build())

    init {
        nm.createNotificationChannels(listOf(
            NotificationChannel(PROGRESS, ctx.getString(R.string.notif_channel_progress), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ATTENTION, ctx.getString(R.string.notif_channel_attention), NotificationManager.IMPORTANCE_HIGH),
        ))
    }

    fun update(ui: AgentUiState, foreground: Boolean) {
        val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (task == null) { cancel(); return }
        if (task.state == TaskState.NeedsYou && ui.waiting == null) { if (shownTask == task.id) { cancel(); shownTask = null }; return }  // handoff read
        val over = task.state == TaskState.Done || task.state == TaskState.Failed || task.state == TaskState.Stopped
        if (over) {
            if (shownTask != task.id) return          // ended before we ever showed it (or already resolved)
            cancel()
            if (!foreground) notifyResult(task)
            shownTask = null
            return
        }
        val step = task.steps.indexOfLast { it.state != dev.pocketagent.agent.StepState.Done }.let { if (it < 0) task.steps.size - 1 else it }
        val total = task.steps.size + task.upcoming.size
        val needsYou = ui.waiting != null || task.state == TaskState.NeedsYou || task.state == TaskState.YourTurn
        // Approval is already being asked by M0-C's ball and approval page (S36: alert only when nothing else asks),
        // so it only changes the text; a handoff is the one state nothing else announces.
        val alert = ui.waiting == Waiting.Handoff || task.state == TaskState.YourTurn
        val key = "${task.id}|$needsYou|$step|${ui.waiting?.javaClass?.simpleName}"
        if (key == lastKey) return
        lastKey = key
        shownTask = task.id
        val (title, text) = when (val w = ui.waiting) {
            is Waiting.Approve -> ctx.getString(R.string.notif_approve) to ctx.getString(R.string.notif_approve_text, w.to)
            Waiting.Handoff -> ctx.getString(R.string.notif_handoff) to ctx.getString(R.string.notif_handoff_text)
            null -> ctx.getString(R.string.notif_working, task.app) to
                ctx.getString(R.string.notif_step, step + 1, total, task.steps.getOrNull(step)?.text.orEmpty())
        }
        val publicText = if (needsYou) ctx.getString(R.string.notif_public_needs, task.app) else ctx.getString(R.string.notif_working, task.app)
        val public = base(PROGRESS).setContentTitle(ctx.getString(R.string.app_name)).setContentText(publicText).build()
        // One main notification on one id (the run service holds it in the foreground, so it cannot be swapped out);
        // a handoff also rings once through a short-lived heads-up on the "needs you" channel.
        val n = base(PROGRESS)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setWhen(task.startedAt).setUsesChronometer(!needsYou).setShowWhen(true)
            .setCategory(if (alert) Notification.CATEGORY_REMINDER else Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
            .build()
        lastMain = n
        post(ID_PROGRESS, n)
        if (alert) post(ID_ATTENTION, base(ATTENTION).setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setTimeoutAfter(10_000).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).build())
        else nm.cancel(ID_ATTENTION)
    }

    fun cancel() { nm.cancel(ID_PROGRESS); nm.cancel(ID_ATTENTION); lastKey = null; lastMain = null }

    private fun notifyResult(task: Row.Task) {
        val title = ctx.getString(when (task.state) { TaskState.Done -> R.string.notif_done; TaskState.Stopped -> R.string.notif_stopped; else -> R.string.notif_failed })
        val n = base(PROGRESS).setContentTitle(title).setContentText(task.app).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).build()
        post(ID_RESULT, n)
    }

    private fun base(channel: String) = Notification.Builder(ctx, channel)
        .setSmallIcon(R.drawable.ic_notify)
        .setContentIntent(PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))

    /** Without the permission Android drops it; the readiness checklist already asks for it. */
    private fun post(id: Int, n: Notification) { if (nm.areNotificationsEnabled()) nm.notify(id, n) }

    companion object {
        const val PROGRESS = "task_progress"
        const val ATTENTION = "task_needs_you"
        const val ID_PROGRESS = 1
        const val ID_ATTENTION = 2
        const val ID_RESULT = 3
    }
}
