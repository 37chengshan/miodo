/*
 * Portions derived from wangzan101/mika (Apache-2.0) — the accessibility-list commands and the repair loop.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/shell/RecoveryPermissions.kt
 *             (AccessibilityList, PermissionCommands, restartAccessibility)
 *             core/src/main/kotlin/com/wangzan101/mika/core/shell/AccessibilityRepair.kt
 *             core/src/main/kotlin/com/wangzan101/mika/core/shell/RecoveryPolicy.kt (backoff shape)
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * Rewritten onto this repository's seams (`ShellTransport` as the runner, no binder). The rules kept:
 *   - only *our* component is touched; every other service in the list is preserved verbatim;
 *   - a service that is listed but not bound is removed and added back (the platform only rebinds on a change);
 *   - a removal is always followed by an add-back, even if the caller is cancelled, so a failure never leaves
 *     the service missing;
 *   - the list is re-read before the add-back, so a change made in Settings in between is not undone.
 *
 * Deliberate difference, and it is the point of this port (INV-MIKA-CORE #6): **repair is off by default and
 * never silent.** The phone reports what it saw and the UI asks; only when the owner has turned the switch on
 * does anything get written. Reason: vivo's iManager flags apps that re-enable themselves as suspicious, and a
 * silently self-healing accessibility service is exactly the pattern it looks for.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.m0c.care

import android.content.Context
import android.content.SharedPreferences

/**
 * One command's result, with the status the *protocol* reported alongside the text.
 *
 * `AdbShell` reads the exit code out of the `shell,v2` framing (`id=3` packets) — the wire carries it — but the
 * seam the care classes use returned only a string. That is why the audio read used to append
 * `; echo __pa_exit=$?` and parse the marker back out of stdout, and why a reply the channel cut short (empty
 * stdout, no marker) read as Unparsable instead of the status it really had (vivo 11-23, G4).
 *
 * [exitCode] is null when the transport genuinely does not know it (no status channel, or a reply that never
 * reached the exit packet). It is never a guess: null is "unknown", 0 is "the shell said success".
 */
data class ShellOutput(val text: String, val exitCode: Int? = null)

/** Runs one shell command as the shell user (uid 2000) and returns its combined output. */
fun interface ShellRunner {
    /** Throws when the channel itself is gone. The *command's* failure is in the output, see [ShellCommands.exitCode]. */
    fun exec(command: String): String

    /**
     * [command]'s text and status.
     *
     * The default reads the `__pa_exit=` trailer out of the text, so a runner that only knows text — every test
     * fake, and the host bridge — keeps its exact old behaviour; a transport that knows the protocol status
     * overrides it.
     */
    fun run(command: String): ShellOutput {
        val text = exec(command)
        return ShellOutput(text, ShellCommands.exitCode(text))
    }
}

/** Exit-code plumbing, because neither transport hands one back reliably. */
object ShellCommands {
    const val EXIT_MARK = "__pa_exit="

    /**
     * Wraps [command] so its exit status lands in the output.
     *
     * `pm` and `settings` fail with a sentence on stdout rather than a non-zero status through the shell, and
     * `PairingShellTransport` strips the `--\nexit=` trailer entirely, so a command that failed would otherwise
     * read as one that worked.
     */
    fun checked(command: String): String = "$command 2>&1; echo $EXIT_MARK\$?"

    /** The status [checked] appended, or null when the marker is missing (a truncated reply). */
    fun exitCode(output: String): Int? = output.lineSequence()
        .map { it.trim() }
        .lastOrNull { it.startsWith(EXIT_MARK) }
        ?.removePrefix(EXIT_MARK)
        ?.trim()
        ?.toIntOrNull()

    /** Single-quotes [value] for the shell. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

/** `enabled_accessibility_services` is a colon-separated list of `pkg/.Class` or `pkg/full.Class`. */
object AccessibilityList {

    /** The entries in [raw]; `settings get` answers the literal string `null` for a value never written. */
    fun entries(raw: String?): List<String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value == "null") return emptyList()
        return value.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun contains(raw: String?, component: String): Boolean = entries(raw).any { same(it, component) }

    /** [raw] with [component] present exactly once, or unchanged if it was already there. */
    fun with(raw: String?, component: String): String {
        val list = entries(raw)
        return (if (list.any { same(it, component) }) list else list + component).joinToString(":")
    }

    /** [raw] without [component]; every other entry keeps its original spelling. */
    fun without(raw: String?, component: String): String =
        entries(raw).filterNot { same(it, component) }.joinToString(":")

    private fun same(a: String, b: String): Boolean = expand(a) == expand(b)

    /** `pkg/.Svc` and `pkg/pkg.Svc` are the same component written two ways. */
    private fun expand(component: String): String {
        if ('/' !in component) return component
        val pkg = component.substringBefore('/')
        val cls = component.substringAfter('/')
        return if (cls.startsWith('.')) "$pkg/$pkg$cls" else component
    }
}

/** The `settings` commands for one component. Written like the platform's own defaults, not by magic. */
object AccessibilityCommands {
    const val READ = "settings get secure enabled_accessibility_services"

    /** The service's component name for [packageName], in the short form when the class lives in that package. */
    fun component(packageName: String, serviceClass: String): String =
        if (serviceClass.startsWith("$packageName.")) "$packageName/${serviceClass.removePrefix(packageName)}"
        else "$packageName/$serviceClass"

    /**
     * The commands that make the list equal [list].
     *
     * An empty list deletes the key and switches the master toggle off, rather than writing an empty string:
     * an empty value reads back as "enabled" to some ROMs and leaves an accessibility service running that no
     * longer exists.
     */
    fun write(list: String): List<String> = if (list.isEmpty()) {
        listOf("settings delete secure enabled_accessibility_services", "settings put secure accessibility_enabled 0")
    } else {
        listOf(
            "settings put secure enabled_accessibility_services ${ShellCommands.quote(list)}",
            "settings put secure accessibility_enabled 1",
        )
    }
}

/** Why the accessibility service is not running, when it is not. */
enum class AccessibilityLoss {
    /** Taken out of the system list — a force-stop does this, and so does vivo's cleaner. */
    Removed,

    /** Still listed, but not bound: the platform thinks it crashed, and it only rebinds after a change. */
    Unbound,
}

/** What the app knows about its own service. */
data class AccessibilityObservation(
    /** In `enabled_accessibility_services`. */
    val listed: Boolean,
    /** A live instance exists (the service object is connected). */
    val connected: Boolean,
) {
    /**
     * The service is not doing its job. Both cases are repairable the same way, and both are the same thing to
     * the owner: the app cannot see the screen.
     */
    val loss: AccessibilityLoss? get() = when {
        connected -> null
        !listed -> AccessibilityLoss.Removed
        else -> AccessibilityLoss.Unbound
    }
}

/** Whether repair may be attempted at all. Off by default; the owner turns it on. */
enum class RepairConsent {
    /** Detect and report only. The UI asks; nothing is written. **The default.** */
    AskFirst,

    /** The owner allowed it: restart the service when it is found not running. */
    Allowed,
}

/**
 * The consent stored in the app's own preferences, as one switch.
 *
 * Read live (never cached) so flipping it in Settings applies to the very next detection, and so a build that
 * had it on can be turned off without a restart.
 */
class AccessibilityConsentPrefs(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE),
    )

    var consent: RepairConsent
        get() = if (prefs.getBoolean(KEY, false)) RepairConsent.Allowed else RepairConsent.AskFirst
        set(value) = prefs.edit().putBoolean(KEY, value == RepairConsent.Allowed).apply()

    /** Whether the owner has ever answered the question, so the UI can ask once rather than on every launch. */
    var asked: Boolean
        get() = prefs.getBoolean(ASKED_KEY, false)
        set(value) { prefs.edit().putBoolean(ASKED_KEY, value).apply() }

    companion object {
        /** "Repair accessibility for me", default false — see the header for why. */
        const val KEY = "a11y_auto_repair"

        /** "We asked about accessibility repair once", default false. */
        const val ASKED_KEY = "a11y_repair_asked"
    }
}

/** Whether one detection should be acted on. The whole gate is here so it is testable and auditable in one read. */
object AccessibilityRepairPolicy {

    /** How long to leave the service alone after a restart, so a slow bind is not read as another loss. */
    const val GRACE_MS = 3_000L

    /** Restarts per loss before giving up and telling the owner. Two is enough; a third means something else. */
    const val MAX_ATTEMPTS = 2

    /** The pause between removing and adding back, growing per attempt: two writes too close together are lost. */
    fun gapMs(attempt: Int): Long = 1_000L * attempt.coerceAtLeast(1)

    /** The pause before a retry. */
    fun backoffMs(attempt: Int): Long = 5_000L * (attempt - 1).coerceAtLeast(0)

    /**
     * Whether to write to the system list now.
     *
     * Every condition is required, and each one has been a bug somewhere: no connection means the command would
     * fail silently; locked means the secure setting is unreadable to a background component; `AskFirst` means
     * the owner has not agreed yet.
     */
    fun mayRepair(
        consent: RepairConsent,
        loss: AccessibilityLoss?,
        shellAvailable: Boolean,
        userUnlocked: Boolean,
        attemptsSoFar: Int,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): Boolean = consent == RepairConsent.Allowed &&
        loss != null &&
        shellAvailable &&
        userUnlocked &&
        attemptsSoFar < maxAttempts
}

/** The outcome of one repair cycle, for the settings page and the run report. */
data class RepairOutcome(
    val loss: AccessibilityLoss,
    val restarted: Boolean,
    val attempts: Int,
    val atMillis: Long,
)

/** Result of one write sequence. */
sealed interface RepairResult {
    data object Repaired : RepairResult

    /** No shell: nothing was attempted. Not a failure of the phone. */
    data object NoChannel : RepairResult

    /** The phone refused, or the write did not take. [detail] names the command. */
    data class Failed(val detail: String) : RepairResult
}

/**
 * Restarts the app's accessibility service through the shell channel.
 *
 * Stateless on purpose: the state machine lives in the service and in `DeviceCare`, and this class only knows the
 * two sequences (add when missing; remove-then-add when listed but unbound). Its [run] is suspendable because
 * the gap between the two writes is real time.
 */
class AccessibilityRepair(
    /** The channel, or null when there is no pairing. */
    private val runner: () -> ShellRunner?,
    private val component: String,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {

    /**
     * One repair. Never throws: a missing channel is [RepairResult.NoChannel] and a refusal is a [RepairResult.Failed]
     * carrying the command that failed.
     *
     * [gapMs] is the pause between the removal and the add-back. When the service is not in the list there is no
     * removal, so no pause: adding is a single write.
     */
    fun run(gapMs: Long, observation: AccessibilityObservation): RepairResult {
        val shell = runner() ?: return RepairResult.NoChannel
        val current = runCatching { shell.exec(AccessibilityCommands.READ) }.getOrElse {
            return RepairResult.Failed("read: ${it.javaClass.simpleName}")
        }
        return try {
            if (!AccessibilityList.contains(current, component)) {
                // Not listed: it was taken out (force-stop, a cleaner). One write.
                write(shell, AccessibilityList.with(current, component))
            } else {
                // Listed but not bound: the platform only rebinds after the list changes.
                val removed = write(shell, AccessibilityList.without(current, component))
                if (removed != RepairResult.Repaired) return removed
                sleep(gapMs)
                // Re-read: the owner may have toggled another service in Settings during the gap, and writing
                // back the pre-gap list would undo that.
                val now = runCatching { shell.exec(AccessibilityCommands.READ) }.getOrDefault(current)
                val back = write(shell, AccessibilityList.with(now, component))
                if (back != RepairResult.Repaired) {
                    // Never leave the service missing because our second write failed: restore the list we read,
                    // which at least keeps it present (unbound) rather than gone.
                    runCatching { write(shell, AccessibilityList.with(current, component)) }
                }
                back
            }
        } catch (t: Throwable) {
            RepairResult.Failed(t.javaClass.simpleName)
        }
    }

    private fun write(shell: ShellRunner, list: String): RepairResult {
        for (command in AccessibilityCommands.write(list)) {
            // The protocol's status, not a trailer scraped out of the text: a reply cut short has neither, and
            // "no status" must not read as success (G4 — the same shape of bug as the mute read).
            val result = shell.run(command)
            val status = result.exitCode
            if (status == null) return RepairResult.Failed("$command: no status")
            if (status != 0) return RepairResult.Failed("$command: ${result.text.trim().take(120)}")
        }
        return RepairResult.Repaired
    }
}
