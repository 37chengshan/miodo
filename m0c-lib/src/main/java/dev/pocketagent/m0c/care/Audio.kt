/*
 * Portions derived from wangzan101/mika (Apache-2.0) — the mute ledger and the muter's rules.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/cap/phone/shell/AudioMuteLedger.kt
 *             (AudioMuteLedger, AppAudioKey)
 *             app/src/main/java/com/wangzan101/mika/task/AppMuter.kt
 *             app/src/main/java/com/wangzan101/mika/task/TaskRecovery.kt (AudioMute)
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * Rewritten onto this repository's `ShellRunner`. The rules kept, each of which was a real bug upstream:
 *   - **the prior mode is recorded before it is changed, and never guessed**: an unreadable mode means the app
 *     is not muted at all, because there is nothing safe to restore to;
 *   - **`deny`, not `ignore`**: `ignore` only mutes, so the app keeps playing and holding audio focus and steals
 *     the sound from whatever the owner is listening to;
 *   - **the record lives on disk**, because the process that mutes can be the process that dies;
 *   - **a recorded `default` restores as `allow`**: the audio system treats an explicit `default` as "no sound"
 *     while the platform's own default is `allow`, and after writing `allow` `appops get` reads back unset;
 *   - **only recorded packages are touched**: a value somebody else set is never "restored" to ours;
 *   - **a write is verified, not trusted**: exit 0 is not proof — an OEM can print success and leave the op
 *     alone — so the mode is read back after the mute and after the restore;
 *   - **the result is a value**: what became of an attempt is a [MuteOutcome], because "there is no channel",
 *     "the platform refused" and "the read-back disagrees" are three different things to say about the phone.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.m0c.care

import android.content.Context
import java.io.File

/**
 * One mute key: a package, plus which user's copy of it.
 *
 * `PLAY_AUDIO` is per user, so an app installed in a work profile or a second copy (`pkg@10`) is restored
 * separately from the owner's own copy. Null user means "this user".
 */
object AppAudioKey {
    private val KEY = Regex("""([A-Za-z0-9_.]+)(?:@([0-9]+))?""")

    fun of(packageName: String, user: Int?): String = if (user == null) packageName else "$packageName@$user"

    /** Splits a stored key back; null when it is not one (an old or corrupted line). */
    fun parse(key: String): Pair<String, Int?>? = KEY.matchEntire(key)?.destructured?.let { (pkg, user) ->
        pkg to user.takeIf { it.isNotEmpty() }?.toIntOrNull()
    }
}

/**
 * Muted app → the mode it had before, and the same table on disk.
 *
 * The file is the contract with a future process: the run that muted may be killed by the system, and the next
 * launch is the only chance to give the sound back. Writes go to a temp file and are renamed over the old one,
 * so a kill mid-write leaves the previous table intact rather than a half line.
 *
 * An absent file (or an unreadable one) means "nothing to restore" — never "restore everything to allow", which
 * would make every app audible that somebody had deliberately silenced.
 */
class AudioMuteLedger(private val file: File?) {

    private val modes = LinkedHashMap<String, String>()

    init {
        val text = runCatching { file?.takeIf { it.isFile }?.readText() }.getOrNull().orEmpty()
        modes.putAll(parse(text))
    }

    fun isEmpty(): Boolean = modes.isEmpty()

    fun contains(key: String): Boolean = key in modes

    operator fun get(key: String): String? = modes[key]

    fun keys(): List<String> = modes.keys.toList()

    /** Records [key] with [mode]. Called *before* the mute, so a crash between the two still restores. */
    fun put(key: String, mode: String) {
        modes[key] = mode
        save()
    }

    fun remove(key: String) {
        if (modes.remove(key) != null) save()
    }

    /**
     * Restores everything recorded, through [write] (which returns true when the write took).
     *
     * A failed write keeps its record, so the next launch tries again; a successful one drops it. Returns true
     * only when the table is empty afterwards, i.e. the phone is fully restored.
     */
    fun restoreAll(write: (key: String, mode: String) -> Boolean): Boolean {
        for (key in keys()) {
            if (write(key, restoreMode(modes.getValue(key)))) remove(key)
        }
        return modes.isEmpty()
    }

    private fun save() {
        val target = file ?: return
        runCatching {
            if (modes.isEmpty()) {
                target.delete()
                return@runCatching
            }
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.writeText(format(modes))
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }
    }

    companion object {
        private val LINE = Regex("""([A-Za-z0-9_.]+(?:@[0-9]+)?) ([a-z_]+)""")

        /**
         * What to write back for a recorded [prior].
         *
         * `default` and "nothing recorded" both become `allow`: see the header. Anything the platform actually
         * reported (`allow`, `ignore`, `deny`, `foreground`, …) goes back verbatim.
         */
        fun restoreMode(prior: String?): String = if (prior.isNullOrEmpty() || prior == "default") "allow" else prior

        /** `appops get <pkg> PLAY_AUDIO` → "ignore"; "No operations." (never set) → null. */
        fun parseSetMode(output: String): String? =
            Regex("""PLAY_AUDIO:\s*([a-z_]+)""").find(output)?.groupValues?.get(1)

        internal fun format(modes: Map<String, String>): String =
            modes.entries.joinToString("") { "${it.key} ${it.value}\n" }

        internal fun parse(text: String): Map<String, String> = text.lineSequence()
            .mapNotNull { LINE.matchEntire(it.trim())?.destructured }
            .associate { (key, mode) -> key to mode }
    }
}

/**
 * Why a mode could not be read or written.
 *
 * "We could not ask", "the platform said no" and "the platform answered something we cannot use" are three
 * different facts. The owner's sentence and the run's journal need them apart: a channel that is gone is this
 * phone's pairing, a non-zero exit is the platform (or the OEM) refusing, and a reply without an exit status
 * means the question was not understood — none of which is "the app would not be muted".
 */
enum class FailKind {
    /** No shell channel: nothing was run. */
    NoTransport,

    /** The command ran and exited non-zero. */
    ExitCode,

    /** The command's reply has no exit marker, so its answer cannot be trusted. */
    Unparsable,

    /** The input is not something we would put on a command line (a package name or mode that is not one). */
    Invalid,
}

/**
 * What `appops get … PLAY_AUDIO` said.
 *
 * [Unset] is a *successful* read that says the op was never set: the platform's default applies, and a restore
 * writes `allow` for it. [Failed] is a read we could not make at all, and the muter must not write on top of
 * one — there is nothing safe to restore to.
 */
sealed interface AudioModeRead {
    /** The platform holds an explicit mode (`allow`, `ignore`, `deny`, `foreground`, …). */
    data class Explicit(val mode: String) : AudioModeRead

    /** The op was never set. */
    data object Unset : AudioModeRead

    data class Failed(val kind: FailKind) : AudioModeRead
}

/** What a write said. [exitCode] is null when no command ran; it is always kept for the journal. */
data class AudioWrite(val exitCode: Int?, val failure: FailKind? = null) {
    val ok: Boolean get() = failure == null
}

/**
 * Whether [read] proves the op now holds [mode].
 *
 * `allow` is the exception the ledger's header documents: an explicit `allow` reads back as **unset** on this
 * platform, so a write of `allow` is proven by [AudioModeRead.Unset]. Every other mode must be read back as
 * itself — exit 0 alone has been seen to leave the op untouched.
 */
internal fun AudioModeRead.proves(mode: String): Boolean = when (this) {
    is AudioModeRead.Explicit -> this.mode == mode
    AudioModeRead.Unset -> mode == "allow"
    is AudioModeRead.Failed -> false
}

/** What became of one attempt to silence an app; the owner's copy and the journal are built from it. */
enum class MuteOutcome {
    /** `PLAY_AUDIO` is `deny` and the read-back says so. */
    Muted,

    /** The owner has the same package on their own screen: it is left alone and nothing is said. */
    SkippedOwnerUsing,

    /** There is no shell channel to run `appops` through. */
    NoTransport,

    /** The platform (or the OEM) refused the write. */
    Refused,

    /** The write exited 0 but the read-back does not show the mode: the app may still be audible. */
    Unverified,

    /** The prior mode could not be read, so nothing was written: there is nothing safe to restore to. */
    OriginalUnknown,
}

/** `appops` through the shell, one call per operation. Results rather than exceptions: the caller decides. */
class ShellAudio(
    private val runner: () -> ShellRunner?,
    /**
     * Which user the app runs as. Injected because `PLAY_AUDIO` is per user, and because a unit test has no
     * `android.os.Process` to ask.
     */
    private val currentUser: () -> Int = { ShellAudio.processUser() },
) {

    /**
     * The package's `PLAY_AUDIO` mode for [user] (null = this user), with *why* it could not be read.
     *
     * The three answers matter: [AudioModeRead.Unset] means "never set, so `allow` is what a restore writes",
     * while [AudioModeRead.Failed] means "we do not know" — and writing over an unknown prior mode is how an
     * app stays silent forever.
     */
    fun readMode(packageName: String, user: Int? = null): AudioModeRead {
        val first = readModeOnce(packageName, user)
        // One question, one bounded second try. A reply without an exit marker or a channel that did not
        // answer belongs to the moment (adbd can close the service while a display is starting), not to
        // what the app's mode is. A non-zero exit and an invalid input are answers already: asking again
        // would ask the same thing, and a failed read never becomes a write (AppMuter writes nothing on it).
        if (!first.retryable()) return first
        return readModeOnce(packageName, user)
    }

    /** True when asking the same question again can produce an answer rather than the same failure again. */
    private fun AudioModeRead.retryable(): Boolean =
        this is AudioModeRead.Failed && (kind == FailKind.Unparsable || kind == FailKind.NoTransport)

    private fun readModeOnce(packageName: String, user: Int?): AudioModeRead {
        val command = command("get", packageName, user, null)
            ?: return AudioModeRead.Failed(FailKind.Invalid)
        val result = execResult(command) ?: return AudioModeRead.Failed(FailKind.NoTransport)
        // The status comes from the shell protocol, not from a `; echo __pa_exit=$?` trailer. The trailer was the
        // vivo bug (G4): `appops get` printed its answer and exited 0, and the read still failed because the
        // marker did not survive the trip. Null here means the transport has no status channel at all, which is
        // the only case that is genuinely unparsable.
        val code = result.exitCode ?: return AudioModeRead.Failed(FailKind.Unparsable)
        if (code != 0) return AudioModeRead.Failed(FailKind.ExitCode)
        // `appops get` has three answers after a successful exit: an explicit mode, "No operations." (never set),
        // and the same plus "Default mode: …". The last two are *not* a mode we may write back over; they are the
        // platform saying nothing is set, which the ledger restores as `allow`.
        val mode = AudioMuteLedger.parseSetMode(result.text) ?: return AudioModeRead.Unset
        return AudioModeRead.Explicit(mode)
    }

    /** Writes [mode]; [AudioWrite.failure] says whether it took and, when it did not, roughly why. */
    fun writeMode(packageName: String, user: Int?, mode: String): AudioWrite {
        val command = command("set", packageName, user, mode)
            ?: return AudioWrite(exitCode = null, failure = FailKind.Invalid)
        val result = execResult(command) ?: return AudioWrite(exitCode = null, failure = FailKind.NoTransport)
        val code = result.exitCode ?: return AudioWrite(exitCode = null, failure = FailKind.Unparsable)
        return if (code == 0) AudioWrite(code) else AudioWrite(code, FailKind.ExitCode)
    }

    /**
     * Writes [mode] and reads it back: true only when the platform reports what we wrote.
     *
     * This is what the restore uses. Exit 0 is not enough — an OEM can print success and leave the op alone, and
     * a "restored" app that is still silent is worse than a record kept for the next launch.
     */
    fun writeVerified(packageName: String, user: Int?, mode: String): Boolean =
        writeMode(packageName, user, mode).ok && readMode(packageName, user).proves(mode)

    private fun command(verb: String, packageName: String, user: Int?, mode: String?): String? {
        // A package that is not a package must never shape a command; a mode is one of our own words.
        if (!packageName.matches(PACKAGE)) return null
        if (mode != null && !mode.matches(MODE)) return null
        val userArg = "--user ${user ?: currentUser()}"
        return if (mode == null) {
            "appops $verb $userArg $packageName PLAY_AUDIO"
        } else {
            "appops $verb $userArg $packageName PLAY_AUDIO $mode"
        }
    }

    /** The command's text and status, or null when there is no channel to run it on. */
    private fun execResult(command: String): ShellOutput? {
        val shell = runner() ?: return null
        return runCatching { shell.run(command) }.getOrNull()
    }

    companion object {
        private val PACKAGE = Regex("[A-Za-z0-9_.]+")
        private val MODE = Regex("[a-z_]+")

        /**
         * The user this process runs as.
         *
         * Reflective on purpose: `Process.myUserHandle()` is the call that works on every API this app supports,
         * but it is part of `android.os` and a plain JVM unit test has no implementation for it — so a missing
         * method degrades to user 0 (the owner's own copy) instead of throwing on a device where the call shape
         * changed.
         */
        fun processUser(): Int = runCatching {
            android.os.Process::class.java.getMethod("myUserHandle").invoke(null)?.let { handle ->
                android.os.UserHandle::class.java.getMethod("getIdentifier").invoke(handle) as Int
            }
        }.getOrNull() ?: 0
    }
}

/**
 * Mutes the app a task is driving, and remembers how to unmute it.
 *
 * The muter is deliberately pessimistic about *when* muting is acceptable:
 *  - never our own package (the voice call is ours);
 *  - never an app the owner has open on their own screen: `PLAY_AUDIO` is per package, so muting it there would
 *    silence the app in the owner's hands. The caller supplies that check, because only the window backend knows;
 *  - never when the setting is off, read live so turning it off mid-task applies to the next app.
 *
 * Every successful mute is in [ledger] before it happens, and [releaseAll] is what the end of a run calls.
 *
 * **A mute is a verified fact, not a command that exited 0**: the prior mode is read before the write (and the
 * write does not happen if it could not be read), the mode is read back after the write, and both the restore
 * and the read-back decide whether the ledger keeps its entry. What became of each attempt is reported as a
 * [MuteOutcome] — including the two that need no sentence — because the owner's copy is built from the phone's
 * state rather than from an exit code.
 */
class AppMuter(
    private val audio: ShellAudio,
    private val ledger: AudioMuteLedger,
    private val enabled: () -> Boolean,
    /** Whether [packageName] is visible on the owner's own screen right now. */
    private val onOwnerScreen: (String) -> Boolean = { false },
    /** Called once per attempt: what became of it, and the package it was about. */
    private val onOutcome: (MuteOutcome, String) -> Unit = { _, _ -> },
    /** One line per attempt for the device log: the outcome and the command's exit code, never a screen. */
    private val log: (String) -> Unit = {},
) {

    /** Keys muted (or possibly muted) by this task and not yet restored. */
    private val muted = LinkedHashSet<String>()

    /** Keys muted before their app was confirmed on screen; a refused launch restores these. */
    private val early = LinkedHashSet<String>()

    /** Keys the owner explicitly unmuted during this task: never re-muted by the automatic path. */
    private val userUnmuted = HashSet<String>()

    /** One attempt's result, with the exit code and the failure kind the journal keeps. */
    private data class Attempt(val outcome: MuteOutcome, val exitCode: Int? = null, val failure: FailKind? = null)

    /** Called before the target is launched, so the app's first seconds are already silent. */
    @Synchronized
    fun beforeOpen(packageName: String, user: Int? = null) {
        val key = keyFor(packageName, user) ?: return
        if (key in muted || key in userUnmuted || !wanted(packageName)) return
        if (onOwnerScreen(packageName)) {
            report(Attempt(MuteOutcome.SkippedOwnerUsing), key, packageName)
            return
        }
        val attempt = muteNow(key)
        if (attempt.outcome == MuteOutcome.Muted) early += key
        report(attempt, key, packageName)
    }

    /** Called when an app of this task appears on the agent's screen. */
    @Synchronized
    fun opened(packageName: String, user: Int? = null) {
        val key = keyFor(packageName, user) ?: return
        early -= key
        if (key in muted || key in userUnmuted || !wanted(packageName)) return
        if (onOwnerScreen(packageName)) {
            // Muting would silence the owner's own copy, so it is not done — and nothing is said: they are
            // looking at the app, and "it may make sound" describes what they can hear for themselves.
            report(Attempt(MuteOutcome.SkippedOwnerUsing), key, packageName)
            return
        }
        report(muteNow(key), key, packageName)
    }

    /** The launch was refused: give back what [beforeOpen] took. */
    @Synchronized
    fun notOpened(packageName: String, user: Int? = null) {
        val key = keyFor(packageName, user) ?: return
        if (!early.remove(key)) return
        if (restoreNow(key)) muted -= key
    }

    /** The owner took over: give this app its sound back. False when it did not take (the ledger keeps it). */
    @Synchronized
    fun release(packageName: String, user: Int? = null): Boolean {
        val key = keyFor(packageName, user) ?: return true
        early -= key
        if (!restoreNow(key)) return false
        muted -= key
        return true
    }

    /** The owner asked for sound back; this task will not mute this app again. */
    @Synchronized
    fun unmute(packageName: String, user: Int? = null): Boolean {
        val key = keyFor(packageName, user) ?: return true
        if (!restoreNow(key)) return false
        early -= key
        muted -= key
        userUnmuted += key
        return true
    }

    /** Gives every app this task muted its sound back. Returns true when nothing is left in the ledger. */
    @Synchronized
    fun releaseAll(): Boolean {
        for (key in muted.toList()) {
            if (restoreNow(key)) muted -= key
        }
        early.clear()
        return ledger.isEmpty()
    }

    /** Keys this task holds muted (or may hold: a write whose read-back failed stays here until it is restored). */
    @Synchronized
    fun held(): Set<String> = muted.toSet()

    private fun muteNow(key: String): Attempt {
        val (pkg, user) = AppAudioKey.parse(key) ?: return Attempt(MuteOutcome.OriginalUnknown)
        val prior = when (val read = audio.readMode(pkg, user)) {
            is AudioModeRead.Explicit -> read.mode
            // Never set: the platform's default is "may play", which is what a restore writes back (the same
            // rule as a recorded `default`).
            AudioModeRead.Unset -> AudioMuteLedger.restoreMode(null)
            is AudioModeRead.Failed -> return Attempt(
                if (read.kind == FailKind.NoTransport) MuteOutcome.NoTransport else MuteOutcome.OriginalUnknown,
                failure = read.kind,
            )
        }
        // Record *before* writing: a kill between these two lines still leaves a restorable entry.
        ledger.put(key, prior)
        val write = audio.writeMode(pkg, user, MUTE_MODE)
        write.failure?.let { kind ->
            // Nothing was written, so there is nothing to give back — and restoring later would overwrite a
            // mode somebody sets in the meantime.
            ledger.remove(key)
            return Attempt(
                if (kind == FailKind.NoTransport) MuteOutcome.NoTransport else MuteOutcome.Refused,
                write.exitCode,
                failure = kind,
            )
        }
        // Exit 0 is not proof. The read-back is what decides between "the app is quiet" and "the app may play
        // while the card says it will not".
        return when (val back = audio.readMode(pkg, user)) {
            is AudioModeRead.Explicit -> {
                if (back.proves(MUTE_MODE)) {
                    muted += key
                    Attempt(MuteOutcome.Muted, write.exitCode)
                } else {
                    // The op still holds its old (or somebody else's) mode: the app was never muted.
                    ledger.remove(key)
                    Attempt(MuteOutcome.Unverified, write.exitCode)
                }
            }
            AudioModeRead.Unset -> {
                // A successful read that says "not set" after a write of `deny`: the write was lost. The same
                // reasoning as above — the app is audible, so there is no state to restore.
                ledger.remove(key)
                Attempt(MuteOutcome.Unverified, write.exitCode)
            }
            is AudioModeRead.Failed -> {
                // The write said 0 and the read-back could not be made, so the app may well be silent: the
                // record stays (and this run's release retries it), because dropping it would leave the sound
                // off for good.
                muted += key
                Attempt(MuteOutcome.Unverified, write.exitCode)
            }
        }
    }

    private fun restoreNow(key: String): Boolean {
        // The ledger is the source of truth, not memory: a mute made by an earlier process is restored by key.
        val prior = ledger[key] ?: return true
        val parsed = AppAudioKey.parse(key)
        if (parsed == null) {
            // A corrupted line cannot become a command; drop it rather than retry it forever.
            ledger.remove(key)
            return true
        }
        val (pkg, user) = parsed
        // Verified: a restore that exits 0 without changing the op leaves the app silent, and the ledger must
        // keep trying rather than forget.
        if (!audio.writeVerified(pkg, user, AudioMuteLedger.restoreMode(prior))) return false
        ledger.remove(key)
        return true
    }

    private fun report(attempt: Attempt, key: String, packageName: String) {
        // The kind, never the command's output: the line is for whoever reads the device log at 20:15.
        log("mute outcome=${attempt.outcome.name} pkg=$key exit=${attempt.exitCode ?: "-"} why=${attempt.failure ?: "-"}")
        onOutcome(attempt.outcome, packageName)
    }

    private fun wanted(packageName: String): Boolean = enabled() && packageName.isNotBlank()

    private fun keyFor(packageName: String, user: Int?): String? =
        packageName.takeIf { it.isNotBlank() }?.let { AppAudioKey.of(it, user) }

    companion object {
        /**
         * What `PLAY_AUDIO` is set to.
         *
         * `deny`, not `ignore`: `ignore` only turns the sound down while the app keeps playing and holding audio
         * focus, and it takes the sound from whatever the owner is listening to (the upstream bug this port
         * keeps, see the header).
         */
        const val MUTE_MODE = "deny"
    }
}

/**
 * Gives back the sound of everything an earlier, killed process muted.
 *
 * Called once when the app starts (and whenever a shell channel is (re)established), before any new task mutes
 * anything. A failure is kept in the ledger deliberately: the next launch tries again, and there is no state in
 * which a recorded mute is silently forgotten.
 */
class MuteRecovery(private val audio: ShellAudio, private val ledger: AudioMuteLedger) {

    /**
     * True when nothing is left to restore.
     *
     * Each entry is written through its own user and package — the ledger key already says which profile it was
     * muted in — and read back: a write the platform did not take keeps its record for the next launch.
     */
    fun recover(): Boolean = ledger.restoreAll { key, mode ->
        val (pkg, user) = AppAudioKey.parse(key) ?: return@restoreAll true
        audio.writeVerified(pkg, user, mode)
    }

    /** What is still recorded, for the settings page's "these apps may still be silent" line. */
    fun pending(): List<String> = ledger.keys()
}

/** Where the ledger file lives, so every process agrees on one path. */
object MuteLedgerFile {
    fun of(context: Context): File = File(context.applicationContext.filesDir, "audio-mute-ledger.txt")
}
