package dev.pocketagent.appui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.WaitingForOwner

/*
 * The one notification a task keeps while it runs (merged spec S34/S36, Android M1 cut):
 * - running: "Using <app>" + "Step n of m · <step>", with a timer; step changes never alert;
 * - approval: text changes, stays silent (M0-C is already asking); handoff: "needs you" channel, alerts once;
 *   no actions on an approval — the M0-C approval page stays the only place that can allow a send (it authenticates);
 * - W2b: a running task has Stop; a run waiting on the owner (W2a) has the actions its card offers that need no
 *   screen — Handled / Skip, or a reply field for a question — so after a take-over the owner can carry on from
 *   wherever they are. Every action carries the wait's key, and a stale one does nothing (NotificationActions).
 * - over: if the app is in the background, one silent banner with the model's answer; in the foreground it just goes away.
 * The lock screen sees only the app and the state, never the recipient or the message.
 */
class TaskNotifier(context: Context) {
    /**
     * The notification's own strings come from the **app's** language, not the system's (b8-4).
     *
     * With the app set to zh-CN on an en-US phone, every notification was English while the rest of the UI was
     * Chinese: the application context's resources follow the system locale, and per-app locales (Android 13+) are
     * a separate setting. Same rule as `ResourcesTexts`.
     *
     * Resolved on **every read** (b10 item 4): the owner can change the app language while a task runs, and a
     * context captured in the constructor kept the old one for the life of the process. The cache is keyed by the
     * language tag, so a change costs one `createConfigurationContext` and every other read is free.
     */
    private val baseContext = context.applicationContext
    @Volatile private var localizedCache: Pair<String, Context>? = null

    private val ctx: Context
        get() {
            val locales = runCatching {
                baseContext.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            if (locales == null || locales.isEmpty) return baseContext
            val tag = locales.toLanguageTags()
            localizedCache?.let { (cachedTag, cached) -> if (cachedTag == tag) return cached }
            val config = android.content.res.Configuration(baseContext.resources.configuration).apply { setLocales(locales) }
            return baseContext.createConfigurationContext(config).also { localizedCache = tag to it }
        }

    private val nm = baseContext.getSystemService(NotificationManager::class.java)
    private var shownTask: Long? = null
    private var lastKey: String? = null
    /** The current main notification; the run service shows it when it goes foreground (same id, so updates replace it). */
    @Volatile private var lastMain: Notification? = null

    /** For AgentRunService.notificationFactory: the id and what to show the moment the task starts. */
    fun foreground(): Pair<Int, Notification> = ID_PROGRESS to (lastMain ?: base(PROGRESS)
        .setContentTitle(ctx.getString(R.string.app_name)).setContentText(ctx.getString(R.string.notif_channel_progress))
        .setOngoing(true).setOnlyAlertOnce(true).build())

    /** The language the channels were last named in; a change re-creates them so their names follow too. */
    private var channelsTag: String? = null

    /**
     * Names the two channels, re-creating them when the app language changed (b10 item 4).
     *
     * The platform keeps the importance the owner chose and takes the new name, so this is how a channel follows a
     * language change; creating them once at construction left "任务进行中" behind for a process that lived on.
     */
    private fun ensureChannels() {
        val tag = ctx.resources.configuration.locales.toLanguageTags()
        if (tag == channelsTag) return
        channelsTag = tag
        nm.createNotificationChannels(listOf(
            NotificationChannel(PROGRESS, ctx.getString(R.string.notif_channel_progress), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ATTENTION, ctx.getString(R.string.notif_channel_attention), NotificationManager.IMPORTANCE_HIGH),
            // Seen where the owner is, never heard: a task that ran on their own screen ends in another app.
            NotificationChannel(RESULT, ctx.getString(R.string.notif_channel_result), NotificationManager.IMPORTANCE_HIGH)
                .apply { setSound(null, null); enableVibration(false) },
        ))
    }

    init {
        ensureChannels()
    }

    fun update(ui: AgentUiState, foreground: Boolean, owner: WaitingForOwner? = null) {
        // The channels' names follow the app language, and every update is a cheap chance to notice a change.
        ensureChannels()
        if (foreground) nm.cancel(ID_RESULT) // they are reading it in the app
        val scope = ui.crossApp?.takeIf { it.state == CrossAppPrompt.State.AwaitingOwner }
        if (scope != null) {
            val key = "cross-app:${scope.requestId}:$foreground"
            if (lastKey != key) {
                lastKey = key
                if (foreground) nm.cancel(ID_ATTENTION)
                else post(ID_ATTENTION, base(ATTENTION)
                    .setContentTitle(ctx.getString(R.string.cross_app_scope_title))
                    .setContentText(ctx.getString(R.string.cross_app_scope_notification))
                    .setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build())
            }
            return
        }
        if (lastKey?.startsWith("cross-app:") == true) {
            nm.cancel(ID_ATTENTION)
            lastKey = null
        }
        val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (task == null) { cancel(); return }
        if (task.state == TaskState.NeedsYou && ui.waiting == null) { if (shownTask == task.id) { cancel(); shownTask = null }; return }  // handoff read
        val over = task.state == TaskState.Done || task.state == TaskState.Failed || task.state == TaskState.Stopped
        if (over) {
            if (shownTask != task.id) return          // ended before we ever showed it (or already resolved)
            cancel()
            if (!foreground) notifyResult(task, ui.rows.takeLastWhile { it !== task }.filterIsInstance<Row.Assistant>().lastOrNull()?.text ?: task.reason)
            shownTask = null
            return
        }
        val step = task.steps.indexOfLast { it.state != dev.pocketagent.agent.StepState.Done }.let { if (it < 0) task.steps.size - 1 else it }
        val needsYou = ui.waiting != null || owner != null || task.state == TaskState.NeedsYou || task.state == TaskState.YourTurn
        // Approval is already being asked by M0-C's ball and approval page (S36: alert only when nothing else asks),
        // so it only changes the text; a handoff is the one state nothing else announces.
        // A run frozen on the owner rings too: after a take-over they are in another app, and this is how they hear.
        val alert = ui.waiting == Waiting.Handoff || task.state == TaskState.YourTurn || owner != null
        val key = "${task.id}|$needsYou|$step|${ui.waiting?.javaClass?.simpleName}|${owner?.waitKey}|${owner?.problem}"
        if (key == lastKey) return
        lastKey = key
        shownTask = task.id
        val (title, text) = if (owner != null) ownerLines(owner) else when (val w = ui.waiting) {
            is Waiting.Approve -> ctx.getString(R.string.notif_approve) to
                if (w.send) ctx.getString(R.string.notif_approve_text, w.to)
                else ctx.getString(R.string.notif_approve_action_text, w.action.ifBlank { w.app })
            Waiting.Handoff -> ctx.getString(R.string.notif_handoff) to ctx.getString(R.string.notif_handoff_text)
            null -> ctx.getString(R.string.notif_working, task.app) to
                task.steps.getOrNull(step)?.text.orEmpty()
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
            .also { b -> actionsFor(ui, owner).forEach(b::addAction) }
            .build()
        lastMain = n
        post(ID_PROGRESS, n)
        // The owner looking at our own card does not need a heads-up on top of it (walkthrough 11-20); after a
        // take-over they are in another app, foreground is false, and this is how they hear.
        if (alert && !foreground) post(ID_ATTENTION, base(ATTENTION).setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setTimeoutAfter(10_000).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).build())
        else nm.cancel(ID_ATTENTION)
    }

    /** What the owner reads when a run waits on them: why, and the detail (the question, the captcha's words). */
    private fun ownerLines(w: WaitingForOwner): Pair<String, String> {
        val title = ctx.getString(when (w.kind) {
            WaitingForOwner.Kind.Captcha -> R.string.owner_title_captcha
            WaitingForOwner.Kind.Login -> R.string.owner_title_login
            WaitingForOwner.Kind.Payment -> R.string.owner_title_payment
            WaitingForOwner.Kind.Question -> R.string.owner_title_question
            WaitingForOwner.Kind.Blocked -> R.string.owner_title_blocked
        })
        val text = when {
            w.problem == WaitingForOwner.Problem.MoveToMainFailed -> ctx.getString(R.string.owner_move_failed)
            !w.detail.isNullOrBlank() -> w.detail!!
            else -> ctx.getString(R.string.notif_owner_text)
        }
        return title to text
    }

    /**
     * The buttons: at most three, and none on an approval (that page authenticates; a notification cannot).
     * A waiting run gets what its card offers without needing a screen; a running one gets Stop.
     */
    private fun actionsFor(ui: AgentUiState, owner: WaitingForOwner?): List<Notification.Action> {
        if (ui.waiting is Waiting.Approve) return emptyList()
        val out = ArrayList<Notification.Action>()
        if (owner != null) {
            val a = owner.actions
            if (WaitingForOwner.Action.Answer in a) {
                val input = android.app.RemoteInput.Builder(NotificationActions.EXTRA_REPLY)
                    .setLabel(ctx.getString(R.string.owner_answer_hint)).build()
                out += Notification.Action.Builder(null, ctx.getString(R.string.notif_reply),
                    NotificationActions.pending(ctx, NotificationActions.ANSWER, owner.waitKey, mutable = true))
                    .addRemoteInput(input).build()
            }
            if (WaitingForOwner.Action.Handled in a) out += action(R.string.owner_handled, NotificationActions.HANDLED, owner.waitKey)
            if (WaitingForOwner.Action.Skip in a && out.size < 2) out += action(R.string.owner_skip, NotificationActions.SKIP, owner.waitKey)
        }
        out += action(R.string.notif_stop, NotificationActions.STOP, owner?.waitKey ?: -1)
        return out.take(3)
    }

    private fun action(label: Int, what: String, key: Int) =
        Notification.Action.Builder(null, ctx.getString(label), NotificationActions.pending(ctx, what, key, mutable = false)).build()

    fun cancel() { nm.cancel(ID_PROGRESS); nm.cancel(ID_ATTENTION); lastKey = null; lastMain = null }

    /** [answer]: what the model said, or why it ended, for the owner alone; a locked screen sees the app and that it is over. */
    private fun notifyResult(task: Row.Task, answer: String?) {
        val title = ctx.getString(when (task.state) { TaskState.Done -> R.string.notif_done; TaskState.Stopped -> R.string.notif_stopped; else -> R.string.notif_failed })
        val public = base(RESULT).setContentTitle(title).setContentText(task.app).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).build()
        val said = answer?.takeIf { it.isNotBlank() } ?: return post(ID_RESULT, public)
        // Markdown marks mean nothing in a notification.
        val text = said.replace("**", "").replace("`", "").trim()
        post(ID_RESULT, base(RESULT).setContentTitle(title).setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).build())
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
        const val RESULT = "task_result"
        const val ID_PROGRESS = 1
        const val ID_ATTENTION = 2
        const val ID_RESULT = 3
    }
}
