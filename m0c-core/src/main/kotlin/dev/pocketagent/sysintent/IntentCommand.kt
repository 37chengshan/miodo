/*
 * The `am start` argument forms follow what Mika's system-action layer issues to the shell and what `am` documents.
 * Logic only; re-typed as a pure builder so the quoting can be tested without a device.
 */
package dev.pocketagent.sysintent

/**
 * Builds the `am start` command that sends a system intent **to another display**.
 *
 * This exists because the app cannot do it itself. `ActivityOptions.setLaunchDisplayId` throws `SecurityException`
 * from an ordinary app uid, and `am start` run from the app's own process is refused for the same reason — so a
 * launch onto a virtual display must go through the lease's shell. That is the same channel every other
 * virtual-display launch uses (`LeaseLaunch`), which is why the failure modes here match it: no shell means no
 * launch, never a fallback to the owner's screen.
 *
 * **The injection surface is the point of this file.** A label or a title can come from the model, and a model-produced
 * string spliced into a shell command is arbitrary command execution as the shell user. The rule this enforces:
 *
 *  - **numeric and boolean extras only**. `--ei`, `--el`, `--ez` take a number or `true`/`false`, which cannot carry
 *    a shell metacharacter. Nothing that came from a model as text ever reaches the command.
 *  - a text extra that is genuinely needed would have to be quoted, and quoting correctly for `am`'s own parser on
 *    top of the shell's is two layers deep — so the answer is not "quote carefully", it is "do not send text".
 *
 * The cost is a lost alarm label on the virtual display, which is recorded in the journal rather than hidden.
 */
object IntentCommand {

    /** What to run, and what was deliberately left out. */
    data class Command(
        val command: String,
        /** Extras dropped because they were text; the caller journals this so a missing label is explained. */
        val droppedText: List<String> = emptyList(),
    )

    /**
     * The command for [intent] on [displayId], or null when this intent has no shell-sendable form.
     *
     * [handler] is the phone's resolved receiver, when the caller could resolve one. V-28: the package is pinned
     * with `-n pkg/class` (or `-p pkg` when the class is not known), so OriginOS's chooser or a vivo duplicate
     * clock/settings app cannot answer an intent whose package was left open. The component is platform-resolved
     * and sanitized here anyway, because a shell command is not the place to trust a caller.
     *
     * Null is not "something went wrong": the calendar's editor is meant to open on the owner's display through the
     * app's own `startActivity`, and asking for a shell command for it would be a misunderstanding of the design.
     */
    fun forDisplay(
        intent: SystemIntent,
        displayId: Int,
        ownPackage: String = "",
        handler: IntentHandler? = null,
    ): Command? {
        if (displayId <= 0) return null
        val prefix = "am start --display $displayId" + pinArg(handler)
        return when (intent) {
            is SystemIntent.SetAlarm -> Command(
                buildString {
                    append(prefix)
                    append(" -a android.intent.action.SET_ALARM")
                    // Numeric and boolean only: see the header.
                    append(" --ei android.intent.extra.alarm.HOUR ").append(intent.hour.coerceIn(0, 23))
                    append(" --ei android.intent.extra.alarm.MINUTES ").append(intent.minute.coerceIn(0, 59))
                    append(" --ez android.intent.extra.alarm.SKIP_UI ").append(intent.skipUi)
                    append(" --ez android.intent.extra.alarm.VIBRATE ").append(intent.vibrate)
                    if (intent.days.isNotEmpty()) {
                        append(" --eial android.intent.extra.alarm.DAYS ")
                        append(intent.days.filter { it in 1..7 }.joinToString(","))
                    }
                },
                // Asked for, and deliberately not sent: a label is model text.
                droppedText = listOfNotNull(intent.label?.let { "label" }),
            )
            is SystemIntent.SetTimer -> Command(
                buildString {
                    append(prefix)
                    append(" -a android.intent.action.SET_TIMER")
                    append(" --ei android.intent.extra.alarm.LENGTH ").append(intent.seconds.coerceAtLeast(1))
                    append(" --ez android.intent.extra.alarm.SKIP_UI ").append(intent.skipUi)
                },
                droppedText = listOfNotNull(intent.label?.let { "label" }),
            )
            // Settings pages: the action is a constant from a closed enum, so it cannot be steered by the model at
            // all. Only APP_DETAILS needs data, and that is our own package name — not the model's.
            SystemIntent.ShowAlarms -> Command(buildString {
                append(prefix)
                append(" -a android.intent.action.SHOW_ALARMS")
            })
            is SystemIntent.OpenSettings -> Command(
                buildString {
                    append(prefix)
                    append(" -a ").append(settingsAction(intent.page))
                    if (intent.page == SettingsPage.APP_DETAILS) append(" -d package:").append(safePackage(ownPackage))
                },
            )
            // The calendar is not launched through the shell: its editor belongs to the owner's screen.
            is SystemIntent.AddEvent -> null
            // A URL, a share payload and clipboard text are all *model text*: splicing any of them into a shell
            // command is the arbitrary-execution surface this file exists to close, and quoting for `am`'s parser on
            // top of the shell's is two layers deep. They are sent through startActivity from the app's own uid
            // instead (see SystemIntentsAndroid.build), where no shell is involved.
            is SystemIntent.OpenLink, is SystemIntent.ShareText, is SystemIntent.WriteClipboard -> null
        }
    }

    /**
     * Whether [output] from `am start` means nobody accepts the intent.
     *
     * `am` says `Error: Activity not started, unable to resolve Intent` and exits 0, so the text is the only signal.
     * Distinguishing this from a genuine failure matters: "no clock app" means the loop should do it on the screen,
     * while "the launch failed" means it should not try again.
     */
    /**
     * Our own package, checked before it is spliced into a command.
     *
     * It is not model input, but "not model input" is a property of today's caller, and a command line is the wrong
     * place to rely on that. A package id is letters, digits, dots and underscores; anything else is dropped rather
     * than sent.
     */
    private fun safePackage(pkg: String): String = pkg.filter { it.isLetterOrDigit() || it == '.' || it == '_' }

    /**
     * `-n pkg/class` when both parts are known, else `-p pkg`, else nothing.
     *
     * The class is platform-resolved; a name that would need quoting is dropped rather than quoted, leaving the
     * package pin (which still prevents a chooser) in force.
     */
    private fun pinArg(handler: IntentHandler?): String {
        val pkg = handler?.packageName?.let(::safePackage)?.takeIf { it.isNotBlank() } ?: return ""
        val rawClass = handler.className?.takeIf { it.isNotBlank() }
        if (rawClass == null) return " -p $pkg"
        val full = if (rawClass.startsWith(".")) pkg + rawClass else rawClass
        val safeClass = full.filter { it.isLetterOrDigit() || it == '.' || it == '$' || it == '_' }
        if (safeClass.length != full.length || safeClass.isBlank()) return " -p $pkg"
        return " -n $pkg/$safeClass"
    }

    fun isUnresolved(output: String): Boolean {
        val t = output.lowercase()
        return t.contains("unable to resolve intent") || t.contains("activity not started, unable")
    }

    /** Whether [output] reports a failure of any kind (`am` prints `Error:` and still exits 0). */
    fun isFailure(output: String): Boolean =
        output.contains("Error:") || output.contains("Exception")

    /**
     * The settings actions, as literals.
     *
     * Literals rather than `Settings.ACTION_*` constants because this file is pure JVM and the constants are an
     * Android class; a test can therefore check the command string without a device. The mapping is one-to-one with
     * [SettingsPage], so a new page that forgets this `when` fails to compile.
     */
    private fun settingsAction(page: SettingsPage): String = when (page) {
        SettingsPage.WIFI -> "android.settings.WIFI_SETTINGS"
        SettingsPage.BLUETOOTH -> "android.settings.BLUETOOTH_SETTINGS"
        SettingsPage.LOCATION -> "android.settings.LOCATION_SOURCE_SETTINGS"
        SettingsPage.NOTIFICATIONS -> "android.settings.NOTIFICATION_SETTINGS"
        SettingsPage.BATTERY -> "android.settings.BATTERY_SAVER_SETTINGS"
        SettingsPage.DISPLAY -> "android.settings.DISPLAY_SETTINGS"
        SettingsPage.SOUND -> "android.settings.SOUND_SETTINGS"
        SettingsPage.APP_DETAILS -> "android.settings.APPLICATION_DETAILS_SETTINGS"
        SettingsPage.DATE -> "android.settings.DATE_SETTINGS"
    }
}
