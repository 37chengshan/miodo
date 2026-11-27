package dev.pocketagent.appui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.ModelSuggestion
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
 *
 * F6a/NOT01 tightens three things:
 *  - **A terminal notification says why, and where to go.** A failed run leads with `task.reason` rather than with
 *    whatever the model last said, and a failure the owner can fix (a rejected key, an unreachable service) opens the
 *    page that fixes it instead of the chat — tap for tap, that is the difference between a report and an entry point.
 *  - **One result per task, once.** [told] remembers what was already announced, so a re-projection of the same
 *    finished task (a chat reload, a second collector) cannot ring it again.
 *  - **The lock screen sees an app name and nothing else.** The public version no longer says *that a step needs
 *    you* — that is still information about the work, and a phone on a table is not the owner.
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

    /**
     * Task ids this notifier watched run, and the ones whose ending it already announced.
     *
     * A finished task's row is projected more than once (the chat re-reads the conversation, the overlay collects the
     * same state, a second Activity attaches to the same session), and a notification that rings each time is the
     * "it keeps telling me it failed" bug. Ids are unique per run, so neither set ever needs clearing.
     *
     * [watched] is what makes an ending *news*: a task that was already over when this notifier first saw it (a
     * restored conversation, a page that attached late) never ran here, and announcing it would be a notification
     * about something the owner did not watch.
     */
    private val watched = HashSet<Long>()
    private val told = HashSet<Long>()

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
            // Watched, not yet told, and the owner is elsewhere: that is the one moment an ending is news. A task that
            // was already over when this notifier first saw it was never watched; one already told is not news twice.
            val announce = task.id in watched && task.id !in told && !foreground
            cancel()
            if (announce) {
                told += task.id
                notifyResult(task, ui.rows)
            }
            shownTask = null
            return
        }
        watched += task.id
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
        // NOT01: nothing about the work is on the lock screen — not the recipient, not the step, and not the fact
        // that something needs the owner. An app's name is the most a phone lying on a table may say.
        val public = publicFor(task.app)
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

    /** What the lock screen may show: the app the task is working in, and nothing about the work itself. */
    private fun publicFor(app: String): Notification = base(PROGRESS)
        .setContentTitle(ctx.getString(R.string.app_name)).setContentText(app).build()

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

    /**
     * The ending, once: what happened, why it happened, and the one page that fixes it when the reason has one.
     *
     * [answer] wins for a run that finished or was stopped by the owner; a **failure** leads with the reason instead,
     * because "the key was rejected" is what they have to act on and the model's last sentence is usually about the
     * screen it was looking at when it gave up.
     */
    private fun notifyResult(task: Row.Task, rows: List<Row>) {
        val title = ctx.getString(when (task.state) { TaskState.Done -> R.string.notif_done; TaskState.Stopped -> R.string.notif_stopped; else -> R.string.notif_failed })
        // The lock screen: the app name, never the reason or the answer.
        val public = base(RESULT).setContentTitle(title).setContentText(task.app).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).build()
        val spoken = rows.takeLastWhile { it !== task }.filterIsInstance<Row.Assistant>().lastOrNull()?.text
        val said = (if (task.state == TaskState.Failed) task.reason ?: spoken else spoken ?: task.reason)
            ?.takeIf { it.isNotBlank() }
        val body = base(RESULT)
            .setContentTitle(title)
            // With nothing to say, the app's name is still the honest body: the title already says the outcome, and an
            // empty second line reads as a notification that failed to load.
            .setContentText(task.app)
            .setContentIntent(openFor(task))
            .setAutoCancel(true)
        if (said == null) return post(ID_RESULT, body.setPublicVersion(public).build())
        // Markdown marks mean nothing in a notification.
        val text = said.replace("**", "").replace("`", "").trim()
        post(ID_RESULT, body.setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).build())
    }

    /**
     * Where tapping a finished task lands.
     *
     * A failure with a page (`ModelSuggestion.ModelAndKey`) opens that page: the owner taps "didn't finish" and is
     * looking at the field that fixes it, instead of at a chat card that repeats the message. Everything else opens
     * the app, as before.
     *
     * The intent carries the task id as its data so two endings never share one PendingIntent's extras; the activity
     * is `singleTask` with `CLEAR_TOP`, so a second tap on a notification that is still in the shade arrives at the
     * same screen instead of stacking a second one.
     */
    private fun openFor(task: Row.Task): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java)
            .setData(android.net.Uri.parse("pocketagent://task/${task.id}"))
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        (task.suggestion as? ModelSuggestion)?.let { intent.putExtra("page", "model") }
        return PendingIntent.getActivity(
            ctx, task.id.toInt(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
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
