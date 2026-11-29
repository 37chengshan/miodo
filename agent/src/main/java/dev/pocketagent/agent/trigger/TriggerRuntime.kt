package dev.pocketagent.agent.trigger

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.pocketagent.agent.AgentRunService
import dev.pocketagent.agent.ResourcesTexts
import dev.pocketagent.agent.TextKey
import dev.pocketagent.trigger.ConditionOutcome
import dev.pocketagent.trigger.EditedSchedule
import dev.pocketagent.trigger.FileTriggerStore
import dev.pocketagent.trigger.Scheduled
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerEngine
import dev.pocketagent.trigger.TriggerSnapshot
import dev.pocketagent.trigger.TriggerWindowState
import dev.pocketagent.trigger.afterCheck
import dev.pocketagent.trigger.conditionCheckGoal
import dev.pocketagent.trigger.rescheduledTo
import dev.pocketagent.trigger.revertFire
import dev.pocketagent.trigger.slotTaken
import dev.pocketagent.trigger.upcoming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.time.ZoneId

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the Android side of scheduled tasks.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/TriggerRuntime.kt
 *             app/src/main/java/com/wangzan101/mika/task/LocalScheduleAdmin.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Edits of substance, each stated where it happens:
 *   - the plan store is one file (`:m0c-core`'s [FileTriggerStore]), so there is no sidecar to reconcile;
 *   - a due plan runs through [TriggerHost] — this app's `EngineSession` — instead of Mika's `TaskService`,
 *     and a cold process hands the due plan to the run service through [ColdDispatch] (see [fire]);
 *   - notices use the run service's existing channel, so this module declares no channel or icon of its own;
 *   - Mika's `quitRequested` feature flag does not exist here: an alarm is cancelled only when the owner turns
 *     the plan off, so a scheduled task never silently disappears.
 */

/**
 * What the scheduling layer needs from the session: start a task, and say whether one is running.
 *
 * `EngineSession` installs itself as [TriggerRuntime.host], and a test installs a fake, which is how the
 * claim/queue/dispatch rules are proven without a device.
 */
interface TriggerHost {
    /** Whether no task is in the foreground; a plan marked idle-only waits for this to be true. */
    fun isIdle(): Boolean

    /**
     * Runs [goal] as a task belonging to window [windowKey].
     *
     * A check run ([checkGoal] non-null) is started as the check's own text and reports back through
     * [TriggerRuntime.checked]; an action run reports through [TriggerRuntime.delivered] or
     * [TriggerRuntime.actionFailed]. Returns false when the run cannot be taken at all (nothing is installed to
     * run it); a busy session queues it and returns true, because a queued run is a run that will happen.
     */
    fun startScheduled(goal: String, windowKey: String, checkGoal: String?, targetPkg: String? = null): Boolean

    /**
     * The same run, with the app the plan belongs to (TOOLS-1124 §3).
     *
     * Not defaulted away: the app the owner saved with the plan is the app the run opens. Dropping it here made the
     * plan's app decorative — the run went wherever the model's sentence resolved to when the queue drained.
     */
    fun startScheduledFor(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?): Boolean =
        startScheduled(goal, windowKey, checkGoal, targetPkg)

    /** A fixed reminder: show [text] to the owner. No model call, no task. */
    fun deliverReminder(text: String, windowKey: String)
}

/**
 * The plans page's view of scheduling. `:m0c-core` is coroutine-free on purpose, so the [StateFlow] lives here
 * and the rules underneath it are the ported pure ones.
 */
interface ScheduledTasks {
    /** Every plan and the window ledger (the page reads a plan's last result from the ledger). */
    val plans: StateFlow<TriggerSnapshot>

    /** The next [count] run times of [id], for the editor's preview; empty when the id is unknown. */
    fun upcomingTimes(id: String, count: Int): List<Long>

    /** Pause or resume; false when the plan is gone, or resuming would not run it again (a spent one-shot). */
    fun setEnabled(id: String, enabled: Boolean): Boolean
    fun remove(id: String): Boolean
    fun reschedule(id: String, atMs: Long): Boolean

    /** Run [id] once now, without moving its own next time; false when it is gone or a window is still open. */
    fun runNow(id: String): Boolean

    /**
     * F6c/SCHED01: this plan's attempts, newest first, as the list shows them.
     *
     * Defaulted to empty so a host that does not read the ledger (a preview, an old fake) stays valid; the real one
     * reads [TriggerRuntime.attempts].
     */
    fun attempts(id: String, limit: Int = 10): List<AttemptRecord> = emptyList()

    /**
     * Whether this plan may be replayed at all: false while one of its attempts ended unknown.
     *
     * The one rule a caller must consult before re-offering a plan (see [AttemptLedger.mayReplay]).
     */
    fun mayReplay(id: String): Boolean = true

    /** Whether this device lets the app set exact alarms; false means a plan may start late. */
    fun exactAlarmsGranted(): Boolean

    /** The system's "alarms & reminders" page for this app (Android 12+). */
    fun exactAlarmSettings(): Intent
}

object TriggerRuntime {
    /**
     * The session that runs scheduled goals. Null in a cold process, which is exactly when a due plan must not be
     * claimed (see [fire]).
     */
    @Volatile
    var host: TriggerHost? = null

    private const val PREFS = "triggers"
    private const val PROMPTED = "exact_alarm_prompted"
private const val REMINDER_CHANNEL = "agent_reminder"
    private const val KEY_DEVICE_ZONE = "device_timezone"
    private const val TAG = "Trigger"
    private const val FILE_NAME = "triggers.json"

    /** The attempt ledger's file, beside the plans (see [ScheduleAttempts]). */
    private const val ATTEMPTS_FILE = "trigger-attempts.json"

    /** The one system alarm's action; the receiver checks it, so no other broadcast can claim a plan. */
    const val ALARM_ACTION = "dev.pocketagent.agent.trigger.TRIGGER_ALARM"

    private val _plans = MutableStateFlow(TriggerSnapshot(emptyList(), emptyList()))

    /**
     * F6c/SCHED01: what each due slot's *runs* did — the attempt number, the four endings, and the replay rule.
     *
     * Beside the plan store rather than inside it: the store's format ships on phones (see [ScheduleAttempts]), and a
     * slot ("which window") and a try ("which run of it") are different facts. One ledger per file per process, for
     * the same reason the store is.
     */
    private val ledgers = java.util.concurrent.ConcurrentHashMap<String, AttemptLedger>()

    private fun ledger(context: Context): AttemptLedger {
        val file = File(context.applicationContext.filesDir, ATTEMPTS_FILE)
        ledgers[file.absolutePath]?.let { return it }
        val made = AttemptLedger(FileAttemptStore(file))
        // A new process cannot prove what the last one's in-flight attempt did. Marking it here — before anything can
        // dispatch — is what keeps "unknown" honest and what blocks a replay of the plan.
        made.recover()
        ledgers[file.absolutePath] = made
        return made
    }

    /**
     * The plans page's stream. Reading it is free: the snapshot is republished by every mutation and by
     * [refresh] (on app start and after a fire), not rebuilt from the file on each access — the page recomposes far
     * more often than any plan changes.
     */
    fun plans(context: Context): StateFlow<TriggerSnapshot> {
        if (!loaded) refresh(context)
        return _plans.asStateFlow()
    }

    /** Whether this process has read the store at least once; [refresh] from then on is a deliberate re-read. */
    @Volatile
    private var loaded = false

    /**
     * Stores [definition] and arms the alarm. [replaceExisting] saves it as an edit of the same plan, keeping its
     * id and ledger, which is what the model's edit and the page's save both need.
     */
    @Synchronized
    fun schedule(context: Context, definition: TriggerDefinition, replaceExisting: Boolean = false): Scheduled {
        val store = store(context)
        if (replaceExisting) check(store.edit(definition)) { "plan ${definition.id} no longer exists" } else store.upsert(definition)
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
        val granted = canScheduleExactly(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Only a notice that went out counts as having asked; otherwise the next save asks again.
        val notified = ExactAlarmGuide.shouldPrompt(granted, prefs.getBoolean(PROMPTED, false)) && promptExactAlarm(context)
        if (notified) prefs.edit().putBoolean(PROMPTED, true).apply()
        // The other permission: a plan whose reminder cannot be shown is still saved and still runs — the owner is
        // told it may not *see* it, rather than being refused the plan.
        val notificationsOff = context.getSystemService(NotificationManager::class.java)
            ?.areNotificationsEnabled()?.not() ?: false
        return Scheduled(granted, notified, notificationsOff)
    }

    /**
     * Saves an edit of a plan this device knows, re-reading under the same lock so a plan deleted in between
     * cannot come back. The newest ledger stays with the plan.
     */
    @Synchronized
    fun edit(context: Context, threadId: String, id: String, change: (TriggerDefinition) -> TriggerDefinition): EditedSchedule? {
        val current = store(context).get(id)?.takeIf { it.threadId == threadId } ?: return null
        val plan = change(current)
        if (plan.id != id || plan.threadId != threadId) return null
        return EditedSchedule(plan, schedule(context, plan, replaceExisting = true))
    }

    /** The system's "alarms & reminders" page (Android 12+). */
    fun exactAlarmSettings(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * The first plan saved without the permission: one notice whose tap is the settings page (a task runs in the
     * background, so this must not raise an activity). Returns whether the notice went out.
     */
    private fun promptExactAlarm(context: Context): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!notifications.areNotificationsEnabled()) return false
        AgentRunService.ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, PROMPTED.hashCode(), exactAlarmSettings(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return notice(
            context, PROMPTED.hashCode(),
            ResourcesTexts(context).text(TextKey.TriggerAlarmTitle),
            ResourcesTexts(context).text(TextKey.TriggerAlarmBody), open,
        )
    }

    /** Re-arms from the ledger: on app start, after a boot or clock change, and after every write. */
    @Synchronized
    fun rearm(context: Context) {
        engine(context, store(context)).rearm(System.currentTimeMillis())
        refresh(context)
    }

    /** Removes the system alarm without touching plans or ledger; the next app start re-arms. */
    @Synchronized
    fun suspendAlarms(context: Context) = arm(context, null)

    /**
     * The alarm went off: claim what is due and dispatch it.
     *
     * D2: a cold process (only the alarm receiver is running) no longer claims nothing. The due window goes through
     * [ColdTriggerHost], which records one [ColdDispatchEntry] and starts the run service; the session the service
     * brings up drains the entry and starts the run with that same window key, so the plan's slot and the run's
     * result stay one fact. The cold host is installed only for this dispatch and cleared afterwards — the real
     * session installs its own host on start. A hand-off the session cannot take is reported as needing the person,
     * never as a successful or silently lost run (see [ColdDispatch.drain]).
     */
    @Synchronized
    fun fire(context: Context) {
        val cold = host == null
        if (cold) host = ColdTriggerHost(context.applicationContext)
        try {
            engine(context, store(context)).fire(System.currentTimeMillis())
            refresh(context)
        } finally {
            if (cold) host = null
        }
    }

    /** After a device time-zone change, plans following the old zone move; a plan pinned elsewhere stays. */
    @Synchronized
    fun syncTimeZone(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = ZoneId.systemDefault().id
        val previous = prefs.getString(KEY_DEVICE_ZONE, null)
        prefs.edit().putString(KEY_DEVICE_ZONE, current).apply()
        if (previous == null || previous == current) return
        engine(context, store(context)).rezone(System.currentTimeMillis(), previous, ZoneId.of(current))
        refresh(context)
    }

    /** The run behind [key] finished and its result reached the owner: close the window, retire a one-shot plan. */
    @Synchronized
    fun delivered(context: Context, key: String) {
        val store = store(context)
        ledger(context).finish(key, ScheduledOutcome.Succeeded)
        store.mark(key, TriggerWindowState.Delivered)
        store.retireDeliveredOneShots()
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
    }

    /** The run behind [key] failed: recorded so the plan page shows it and the failure streak counts it. */
    @Synchronized
    fun actionFailed(context: Context, key: String, reason: String) {
        val store = store(context)
        if (store.windows().none { it.key == key }) return
        ledger(context).finish(key, ScheduledOutcome.Failed, reason)
        store.mark(key, TriggerWindowState.Failed, reason.take(160))
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
    }

    /**
     * The run behind [key] stopped and asked the owner: the plan is **not** finished, and nobody may continue it until
     * a person does.
     *
     * F6c/SCHED01's third ending. `:m0c-core` has no `NeedsOwner` window state (its enum is the slot's, not the run's),
     * so the window is left *open* — `ActionDispatched`, which is what it is — and the ledger carries the fact. That
     * keeps the plan's slot from being re-claimed (an open window blocks it) while the list can still say why.
     */
    @Synchronized
    fun needsOwner(context: Context, key: String, reason: String) {
        val store = store(context)
        ledger(context).finish(key, ScheduledOutcome.NeedsPerson, reason)
        // The window stays ActionDispatched on purpose: `claimDue` refuses a plan with an active window, which is
        // exactly "wait for the person".
        runCatching { store.mark(key, TriggerWindowState.ActionDispatched, reason.take(160)) }
        refresh(context)
    }

    /** The run behind [key] was interrupted: its outcome is unknown, which is never "done". */
    @Synchronized
    fun interrupted(context: Context, key: String, reason: String) {
        val store = store(context)
        ledger(context).finish(key, ScheduledOutcome.Unknown, reason)
        if (!store.mark(key, TriggerWindowState.Unknown, reason)) return
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
    }

    /**
     * A condition check came back. Either this window is skipped, or the plan's action is dispatched; a check that
     * failed is a failed window, never "the condition does not hold".
     */
    @Synchronized
    fun checked(context: Context, key: String, outcome: ConditionOutcome) {
        val store = store(context)
        val window = store.windows().firstOrNull { it.key == key && it.state == TriggerWindowState.Dispatched } ?: return
        if (outcome is ConditionOutcome.Error) {
            store.mark(window.key, TriggerWindowState.Failed, outcome.reason)
            engine(context, store).rearm(System.currentTimeMillis())
            refresh(context)
            return
        }
        outcome as ConditionOutcome.Checked
        val trigger = store.get(window.triggerId) ?: return
        val decision = trigger.afterCheck(outcome, System.currentTimeMillis(), slotMs = window.dueAtMs)
        store.upsert(decision.next)
        if (!decision.fire) {
            ledger(context).finish(window.key, ScheduledOutcome.Failed, decision.reason)
            store.mark(window.key, TriggerWindowState.Skipped, decision.reason)
        } else {
            // The check passed and this window is about to act: the attempt is claimed before the dispatch, so a
            // duplicate alarm for one slot cannot produce two runs.
            if (ledger(context).claim(trigger.id, window.dueAtMs) == null) {
                store.mark(window.key, TriggerWindowState.Skipped, "attempt_already_settled")
                engine(context, store).rearm(System.currentTimeMillis())
                refresh(context)
                return
            }
            store.mark(window.key, TriggerWindowState.ActionDispatched)
            val started = runCatching { host?.startPlanned(trigger, window.key, checkGoal = null) ?: false }
                .onFailure { Log.w(TAG, "scheduled action could not start", it) }
                .getOrDefault(false)
            if (!started) {
                store.mark(window.key, TriggerWindowState.Failed, "action_not_started")
                store.get(trigger.id)?.let { store.upsert(it.revertFire(trigger)) }
            }
        }
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
    }

    @Synchronized
    fun list(context: Context): List<TriggerDefinition> = store(context).all()

    /** F6c/SCHED01: this plan's attempts, newest first — the list's own data (no UI here). */
    @Synchronized
    fun attempts(context: Context, id: String, limit: Int = 10): List<AttemptRecord> = ledger(context).forPlan(id, limit)

    /** Whether this plan may run again: false while one of its attempts ended unknown. */
    @Synchronized
    fun mayReplay(context: Context, id: String): Boolean = ledger(context).mayReplay(id)

    /**
     * The owner looked at an unknown attempt and said what it was.
     *
     * The only way an unknown attempt stops blocking a plan's replay: "it did happen" and "it did not" are both facts
     * only a person can supply (see [AttemptLedger.resolve]).
     */
    @Synchronized
    fun resolveUnknown(context: Context, key: String, outcome: ScheduledOutcome, reason: String? = null): Boolean =
        ledger(context).resolve(key, outcome, reason)

    /** How many times this plan failed in a row before [key]; the result notice names that from 3 up. */
    @Synchronized
    fun failureStreakBefore(context: Context, key: String): Int =
        dev.pocketagent.trigger.failureStreakBefore(store(context).windows(), key)

    fun canScheduleExactly(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Pause or resume; false when the plan is gone or resuming would not run it (see [TriggerEngine.setEnabled]). */
    @Synchronized
    fun setEnabled(context: Context, id: String, enabled: Boolean): Boolean {
        val changed = store(context).let { engine(context, it).setEnabled(id, enabled, System.currentTimeMillis()) }
        refresh(context)
        return changed
    }

    @Synchronized
    fun remove(context: Context, id: String): Boolean {
        val store = store(context)
        if (store.get(id) == null) return false
        store.remove(id)
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
        return true
    }

    @Synchronized
    fun reschedule(context: Context, id: String, nextAtMs: Long): Boolean {
        val store = store(context)
        store.get(id)?.let { store.upsert(it.rescheduledTo(nextAtMs)) } ?: return false
        engine(context, store).rearm(System.currentTimeMillis())
        refresh(context)
        return true
    }

    /** Runs [id] once now, without moving its own next time. False when the plan is gone or a window is still open. */
    @Synchronized
    fun runNow(context: Context, id: String): Boolean {
        val store = store(context)
        val trigger = store.get(id) ?: return false
        val window = store.claimNow(id, System.currentTimeMillis()) ?: return false
        // The attempt is claimed before the dispatch: a "run now" the ledger refuses (a settled slot, or an attempt
        // already in flight) must not reach the phone. The window the store just opened is closed again as skipped —
        // leaving it open would block the plan for good, which is a worse lie than "this try did not happen".
        if (ledger(context).claim(id, window.dueAtMs) == null) {
            store.mark(window.key, TriggerWindowState.Skipped, "attempt_already_settled")
            engine(context, store).rearm(System.currentTimeMillis())
            refresh(context)
            return false
        }
        var started = false
        try {
            if (trigger.reminderText != null) {
                deliverReminder(context, store, trigger, window.key)
                ledger(context).finish(window.key, ScheduledOutcome.Succeeded)
                started = true
            } else if (host?.startPlanned(trigger, window.key, trigger.conditionCheckGoal(ZoneId.systemDefault())) == true) {
                store.mark(window.key, TriggerWindowState.Dispatched)
                started = true
            } else {
                ledger(context).finish(window.key, ScheduledOutcome.Failed, "action_not_started")
                store.mark(window.key, TriggerWindowState.Failed, "action_not_started")
            }
        } finally {
            engine(context, store).rearm(System.currentTimeMillis())
            refresh(context)
        }
        return started
    }

    /** When the next run is due, for a page that shows a countdown; null when nothing is armed. */
    @Synchronized
    fun nextRunAt(context: Context): Long? {
        val store = store(context)
        val windows = store.windows()
        return store.all().filter { it.enabled && !it.slotTaken(windows) }.minOfOrNull { it.nextAtMs }
    }

    /**
     * The plan store. A window a dead process left claimed becomes unknown on the first read of this process:
     * the run behind it may or may not have happened, and answering "done" would be a lie.
     */
    @Synchronized
    private fun store(context: Context): FileTriggerStore {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        stores[file.absolutePath]?.let { return it }
        val store = FileTriggerStore(file)
        recoverActive(context, store)
        stores[file.absolutePath] = store
        return store
    }

    /**
     * One store per file per process.
     *
     * Not a convenience: the store holds the committed snapshot it rolls back to when a write fails, so two
     * instances over the same file would each believe a different state after a failed write.
     */
    private val stores = java.util.concurrent.ConcurrentHashMap<String, FileTriggerStore>()

    private fun recoverActive(context: Context, store: FileTriggerStore) {
        store.windows().filter {
            it.state in setOf(
                TriggerWindowState.Claimed, TriggerWindowState.Dispatched, TriggerWindowState.ActionDispatched,
            )
        }.forEach {
            val trigger = store.get(it.triggerId)
            if (trigger?.reminderText != null) {
                runCatching { deliverReminder(context, store, trigger, it.key) }
                    .onFailure { error -> store.mark(it.key, TriggerWindowState.Unknown, error::class.simpleName) }
            } else {
                // A check or an action that never reported back is unknown, not "not met" and not "done".
                store.mark(it.key, TriggerWindowState.Unknown, "process restarted before the result was confirmed")
            }
        }
    }

    private fun engine(context: Context, store: FileTriggerStore) = TriggerEngine(
        store,
        { at -> arm(context, at) },
        isIdle = { host?.isIdle() ?: true },
    ) { trigger, window ->
        // A slot the ledger refuses (already settled, or an attempt still in flight) is not dispatched: the plan store
        // would not re-claim a settled slot either, so this only fires when the two disagree, and refusing is the safe
        // direction.
        if (ledger(context).claim(trigger.id, window.dueAtMs) == null) return@TriggerEngine
        if (trigger.reminderText != null) {
            deliverReminder(context, store, trigger, window.key)
            ledger(context).finish(window.key, ScheduledOutcome.Succeeded)
        } else {
            val started = host?.startPlanned(trigger, window.key, trigger.conditionCheckGoal(ZoneId.systemDefault())) ?: false
            if (!started) {
                // The engine turns this throw into an Unknown window; the plan stays due next time.
                store.mark(window.key, TriggerWindowState.Failed, "action_not_started")
                throw IllegalStateException("scheduled run could not start")
            }
        }
    }

    private fun deliverReminder(context: Context, store: FileTriggerStore, trigger: TriggerDefinition, key: String) {
        val text = trigger.reminderText ?: return
        host?.deliverReminder(text, key)
        val open = PendingIntent.getActivity(
            context, key.hashCode(),
            Intent(Intent.ACTION_MAIN).setPackage(context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notice(context, key.hashCode(), ResourcesTexts(context).text(TextKey.TriggerReminderTitle), text, open, reminder = true)
        store.mark(key, TriggerWindowState.Delivered)
        store.retireDeliveredOneShots()
    }

    /**
     * [reminder]: the owner asked to be reminded, so it rings and peeks on its own high-importance channel. Walkthrough
     * 11-20: it shared the quiet run channel and arrived silently, which for a reminder is not arriving at all.
     */
    private fun notice(context: Context, id: Int, title: String, text: String, open: PendingIntent?, reminder: Boolean = false): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!notifications.areNotificationsEnabled()) return false
        val channel = if (reminder) {
            // Created every time on purpose: the platform keeps the importance the owner chose but takes the new name,
            // so the channel follows a language change.
            notifications.createNotificationChannel(
                android.app.NotificationChannel(
                    REMINDER_CHANNEL, ResourcesTexts(context).text(TextKey.TriggerReminderTitle), NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            REMINDER_CHANNEL
        } else {
            AgentRunService.ensureChannel(context)
            AgentRunService.CHANNEL
        }
        return runCatching {
            notifications.notify(
                id,
                Notification.Builder(context, channel)
                    .setSmallIcon(if (reminder) android.R.drawable.ic_lock_idle_alarm else android.R.drawable.stat_notify_sync)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .apply { if (open != null) setContentIntent(open) }
                    .setAutoCancel(true)
                    .build(),
            )
        }.onFailure { Log.w(TAG, "scheduled notice failed", it) }.isSuccess
    }

    private fun refresh(context: Context) {
        _plans.value = store(context).snapshot()
        loaded = true
    }

    /**
     * One system alarm: the soonest thing to do. The ledger is the truth, so a repeated alarm is harmless, and
     * exactness is best-effort — Mika's trade, with the notice from [promptExactAlarm] telling the owner when the
     * time may slip.
     */
    private fun arm(context: Context, atMs: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, TriggerAlarmReceiver::class.java).setAction(ALARM_ACTION)
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        alarms.cancel(pending)
        val at = atMs ?: return
        if (canScheduleExactly(context)) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        }
    }
}

/** The exact-alarm guidance: asked once when the first plan is saved without it, and named on the plans page after. */
object ExactAlarmGuide {
    /** "Scheduled tasks may be late" */
    fun title(context: Context): String = ResourcesTexts(context).text(TextKey.TriggerAlarmTitle)

    /** "Allow exact alarms in system settings, or a scheduled task may start late." */
    fun body(context: Context): String = ResourcesTexts(context).text(TextKey.TriggerAlarmBody)

    fun shouldPrompt(granted: Boolean, prompted: Boolean): Boolean = !granted && !prompted
}

/** The alarm: the system's only way in. What it decides comes entirely from the persisted ledger. */
class TriggerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TriggerRuntime.ALARM_ACTION) return
        val app = context.applicationContext
        runCatching { TriggerRuntime.fire(app) }
            .onFailure { Log.e("Trigger", "alarm dispatch failed", it) }
    }
}

/**
 * Re-arms after the events that invalidate the single system alarm: a reboot, a clock or time-zone change, or the
 * owner granting the exact-alarm permission.
 *
 * The alarm is only a wake-up signal and the ledger decides what is due, so re-arming can never run anything
 * twice.
 */
class TriggerSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
            runCatching { TriggerRuntime.syncTimeZone(app) }
                .onFailure { Log.w("Trigger", "time-zone reschedule failed", it) }
        }
        runCatching { TriggerRuntime.rearm(app) }
            .onFailure { Log.w("Trigger", "rearm after ${intent.action} failed", it) }
    }
}

/** The plans page's mutations and the model tool's door, both backed by [TriggerRuntime]. */
class LocalScheduleAdmin private constructor(
    private val plans: () -> List<TriggerDefinition>,
    private val changeEnabled: (String, Boolean) -> Boolean,
    private val delete: (String) -> Boolean,
    private val changeTime: (String, Long) -> Boolean,
    private val executeNow: (String) -> Boolean,
    private val editPlan: (String, String, (TriggerDefinition) -> TriggerDefinition) -> EditedSchedule?,
) : dev.pocketagent.trigger.ScheduleAdmin {

    constructor(context: Context) : this(
        { TriggerRuntime.list(context) },
        { id, enabled -> TriggerRuntime.setEnabled(context, id, enabled) },
        { id -> TriggerRuntime.remove(context, id) },
        { id, atMs -> TriggerRuntime.reschedule(context, id, atMs) },
        { id -> TriggerRuntime.runNow(context, id) },
        { thread, id, change -> TriggerRuntime.edit(context, thread, id, change) },
    )

    // Plans are device-wide, not per conversation: a plan made by hand hangs off its own conversation, and
    // filtering by the current one would hide it from a list call made anywhere else (Mika #478).
    override fun list(threadId: String): List<TriggerDefinition> = plans()

    private fun owned(threadId: String, id: String): Boolean = list(threadId).any { it.id == id }

    override fun setEnabled(threadId: String, id: String, enabled: Boolean): Boolean {
        if (!owned(threadId, id)) return false
        return changeEnabled(id, enabled)
    }

    override fun remove(threadId: String, id: String): Boolean {
        if (!owned(threadId, id)) return false
        return delete(id)
    }

    override fun reschedule(threadId: String, id: String, atMs: Long): Boolean {
        if (!owned(threadId, id)) return false
        return changeTime(id, atMs)
    }

    override fun runNow(threadId: String, id: String): Boolean {
        if (!owned(threadId, id)) return false
        return executeNow(id)
    }

    override fun edit(threadId: String, id: String, change: (TriggerDefinition) -> TriggerDefinition): EditedSchedule? {
        // An edit uses the plan's own conversation: after plans became device-wide, matching on the caller's
        // conversation would fail to find the plan it just named.
        val own = plans().firstOrNull { it.id == id }?.threadId ?: return null
        return editPlan(own, id, change)
    }
}

/** [ScheduledTasks] over [TriggerRuntime], for the plans page. */
class LocalScheduledTasks(context: Context) : ScheduledTasks {
    private val app = context.applicationContext

    override val plans: StateFlow<TriggerSnapshot> get() = TriggerRuntime.plans(app)

    override fun upcomingTimes(id: String, count: Int): List<Long> =
        TriggerRuntime.list(app).firstOrNull { it.id == id }
            ?.let { upcoming(it, System.currentTimeMillis(), count) }
            .orEmpty()

    override fun setEnabled(id: String, enabled: Boolean): Boolean = TriggerRuntime.setEnabled(app, id, enabled)
    override fun remove(id: String): Boolean = TriggerRuntime.remove(app, id)
    override fun reschedule(id: String, atMs: Long): Boolean = TriggerRuntime.reschedule(app, id, atMs)
    override fun runNow(id: String): Boolean = TriggerRuntime.runNow(app, id)
    override fun attempts(id: String, limit: Int): List<AttemptRecord> = TriggerRuntime.attempts(app, id, limit)
    override fun mayReplay(id: String): Boolean = TriggerRuntime.mayReplay(app, id)
    override fun exactAlarmsGranted(): Boolean = TriggerRuntime.canScheduleExactly(app)
    override fun exactAlarmSettings(): Intent = TriggerRuntime.exactAlarmSettings(app)
}
