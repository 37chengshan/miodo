package dev.pocketagent.m0c

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import dev.pocketagent.sysintent.IntentHandler
import dev.pocketagent.sysintent.IntentHandlerAnswer
import dev.pocketagent.sysintent.IntentHandlerResolver
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent

/**
 * M11: the one place that turns a [SystemIntent] into a platform `Intent`, and the one place that answers who would
 * receive it.
 *
 * Both questions used to live inside the input backend, which is why the engine could only find out that a phone
 * had no clock app *after* the owner had approved the alarm. They are here, next to each other, so the resolver the
 * engine asks and the check the input layer repeats cannot drift.
 *
 * The handler check itself is policy and lives in `SystemIntents.handlerRefusal`; this file only supplies the facts
 * it judges — the package, whether it is a preinstalled app, and which profile it belongs to.
 */
internal object SystemIntentsAndroid {

    /**
     * The platform intent for [intent], or null when this kind has no `startActivity` form at all.
     *
     * `FLAG_ACTIVITY_NEW_TASK` is always set: these are started from a service context, where the platform throws
     * without it.
     */
    fun build(context: Context, intent: SystemIntent): Intent? {
        val base = Intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return when (intent) {
            is SystemIntent.SetAlarm -> base.apply {
                action = android.provider.AlarmClock.ACTION_SET_ALARM
                putExtra(android.provider.AlarmClock.EXTRA_HOUR, intent.hour)
                putExtra(android.provider.AlarmClock.EXTRA_MINUTES, intent.minute)
                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, intent.skipUi)
                putExtra(android.provider.AlarmClock.EXTRA_VIBRATE, intent.vibrate)
                intent.label?.let { putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, it) }
                if (intent.days.isNotEmpty()) {
                    putExtra(android.provider.AlarmClock.EXTRA_DAYS, ArrayList(intent.days))
                }
            }
            is SystemIntent.SetTimer -> base.apply {
                action = android.provider.AlarmClock.ACTION_SET_TIMER
                putExtra(android.provider.AlarmClock.EXTRA_LENGTH, intent.seconds)
                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, intent.skipUi)
                intent.label?.let { putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, it) }
            }
            is SystemIntent.ShowAlarms -> base.apply {
                action = android.provider.AlarmClock.ACTION_SHOW_ALARMS
            }
            is SystemIntent.AddEvent -> base.apply {
                // The insert form opens the calendar's own composer, which is the confirmation this action relies on.
                action = Intent.ACTION_INSERT
                type = "vnd.android.cursor.dir/event"
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, intent.beginMs)
                intent.endMs?.let { putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, it) }
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, intent.allDay)
                putExtra(android.provider.CalendarContract.Events.TITLE, intent.title)
                intent.location?.let { putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, it) }
                intent.description?.let { putExtra(android.provider.CalendarContract.Events.DESCRIPTION, it) }
            }
            // http/https only, and the checks upstream made it so: a URI that reached here with another scheme would
            // be a caller that skipped SystemIntents.invalid, and one is checked again rather than trusted.
            is SystemIntent.OpenLink -> {
                if (dev.pocketagent.sysintent.SystemIntents.linkScheme(intent.url) == null) {
                    return null
                }
                base.apply {
                    action = Intent.ACTION_VIEW
                    data = android.net.Uri.parse(intent.url.trim())
                    // A browser, not "whatever registered http on this phone": the owner's card named a web page, and
                    // a third-party app that answered with its own scheme would be a different thing entirely.
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
            }
            // The named app's own share sheet. Nothing is sent by this intent: the recipient and the send are the
            // target app's act, on the owner's screen, after they approved this hand-off.
            is SystemIntent.ShareText -> base.apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, intent.text)
                setPackage(intent.packageName)
            }
            // A clipboard write has no `startActivity` form at all: it is one platform call, made by the layer that
            // received the approval. Null here means "no intent to build", not "refused".
            is SystemIntent.WriteClipboard -> null
            is SystemIntent.OpenSettings -> base.apply {
                when (intent.page) {
                    SettingsPage.WIFI -> action = android.provider.Settings.ACTION_WIFI_SETTINGS
                    SettingsPage.BLUETOOTH -> action = android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                    SettingsPage.LOCATION -> action = android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                    SettingsPage.NOTIFICATIONS -> action = "android.settings.NOTIFICATION_SETTINGS"
                    SettingsPage.BATTERY -> action = android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                    SettingsPage.DISPLAY -> action = android.provider.Settings.ACTION_DISPLAY_SETTINGS
                    SettingsPage.SOUND -> action = android.provider.Settings.ACTION_SOUND_SETTINGS
                    SettingsPage.DATE -> action = android.provider.Settings.ACTION_DATE_SETTINGS
                    // The one page that needs a data URI: the settings app reads the package from it, and without
                    // one it opens its own list instead of our page.
                    SettingsPage.APP_DETAILS -> {
                        action = android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                        data = android.net.Uri.fromParts("package", context.packageName, null)
                    }
                }
            }
        }
    }

    /**
     * Who would receive [built] on this phone, after preferring the system handler among duplicates (V-28).
     *
     * [SystemIntents.chooseHandler] is the rule; this supplies the platform facts and **pins** [built] to the chosen
     * package, so neither a chooser nor a vivo duplicate can take the owner's intent. The pre-flight and the commit
     * both call this, so the package the engine approved is the package that opens.
     */
    fun handlerOf(context: Context, built: Intent): IntentHandlerAnswer {
        val pm = context.packageManager
        val default: ResolveInfo? = runCatching {
            pm.resolveActivity(built, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val infos = runCatching {
            pm.queryIntentActivities(built, PackageManager.MATCH_ALL)
        }.getOrNull().orEmpty()
        val candidates = (infos + listOfNotNull(default))
            .mapNotNull(::handlerFor)
            .distinctBy { it.packageName to it.className }
        if (candidates.isEmpty()) return IntentHandlerAnswer.Nobody
        val defaultPackage = default?.activityInfo?.packageName
        val chosen = dev.pocketagent.sysintent.SystemIntents.chooseHandler(candidates, defaultPackage)
            ?: return IntentHandlerAnswer.Nobody
        // Pin: the one package the owner's intent goes to. `setPackage` also removes the chooser.
        runCatching { built.setPackage(chosen.packageName) }
        android.util.Log.i(
            "MiodoIntent",
            "resolve action=${built.action} pkg=${chosen.packageName} class=${chosen.className} " +
                "system=${chosen.system} default=${defaultPackage ?: "none"} candidates=${candidates.size}",
        )
        return IntentHandlerAnswer.Found(chosen)
    }

    /** One resolve result as the policy's facts: package, component, preinstalled-ness and profile. */
    private fun handlerFor(info: ResolveInfo): IntentHandler? {
        val app: ApplicationInfo = runCatching { info.activityInfo?.applicationInfo }.getOrNull() ?: return null
        // Preinstalled or an update of a preinstalled app: the clock, calendar or settings the system image ships.
        // A `FLAG_SYSTEM` app installed by the OEM counts; an app the owner installed from the store does not.
        val system = (app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        // Which profile the handler's copy belongs to. App uids encode the user (`user * 100000 + appId`), so the
        // comparison needs no hidden API. A work-profile copy's windows are not the ones this task can see, and
        // sending an alarm into that profile would act on a screen nothing here can observe.
        val handlerUser = app.uid / PER_USER_UID_RANGE
        val currentProfile = runCatching { handlerUser == android.os.Process.myUid() / PER_USER_UID_RANGE }
            .getOrDefault(true)
        return IntentHandler(
            packageName = app.packageName,
            className = info.activityInfo?.name,
            system = system,
            currentProfile = currentProfile,
        )
    }

    /** The facts for one intent, built and resolved in one go. */
    fun answerFor(context: Context, intent: SystemIntent): IntentHandlerAnswer {
        val built = runCatching { build(context, intent) }.getOrNull() ?: return IntentHandlerAnswer.Nobody
        return handlerOf(context, built)
    }

    private const val PER_USER_UID_RANGE = 100_000
}

/**
 * How the engine's pre-flight asks the phone who would receive one intent.
 *
 * The same [SystemIntentsAndroid.handlerOf] the input layer uses at commit time, so the engine's "this phone has
 * no clock app" and the launch's "the handler is not a system app" are the same judgement of the same facts.
 */
class PackageManagerIntentHandlers(private val context: Context) : IntentHandlerResolver {
    override fun resolve(intent: SystemIntent): IntentHandlerAnswer = SystemIntentsAndroid.answerFor(context, intent)
}
