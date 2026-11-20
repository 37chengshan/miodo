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
 *   - **only recorded packages are touched**: a value somebody else set is never "restored" to ours.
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

/** `appops` through the shell, one call per operation. Returns false rather than throwing: the caller decides. */
class ShellAudio(
    private val runner: () -> ShellRunner?,
    /**
     * Which user the app runs as. Injected because `PLAY_AUDIO` is per user, and because a unit test has no
     * `android.os.Process` to ask.
     */
    private val currentUser: () -> Int = { ShellAudio.processUser() },
) {

    /** The package's current `PLAY_AUDIO` mode, or null when it was never set / cannot be read. */
    fun mode(key: String): String? = appops("get", key, null)?.let { (code, output) ->
        if (code != 0) null else AudioMuteLedger.parseSetMode(output)
    }

    /** Sets `PLAY_AUDIO` to `deny`. False when it did not take. */
    fun mute(key: String): Boolean = appops("set", key, "deny")?.first == 0

    /** Sets `PLAY_AUDIO` back to [mode]. False when it did not take. */
    fun setMode(key: String, mode: String): Boolean = appops("set", key, mode)?.first == 0

    private fun appops(verb: String, key: String, mode: String?): Pair<Int, String>? {
        // A key that does not parse is not a package: refuse rather than send a command built from garbage.
        val (pkg, user) = AppAudioKey.parse(key) ?: return null
        val shell = runner() ?: return null
        val userArg = "--user ${user ?: currentUser()}"
        val command = if (mode == null) {
            "appops $verb $userArg $pkg PLAY_AUDIO"
        } else {
            // The mode is one of our own words, never caller input: nothing here can become a second command.
            require(mode.matches(Regex("[a-z_]+"))) { "not a mode: $mode" }
            "appops $verb $userArg $pkg PLAY_AUDIO $mode"
        }
        val output = runCatching { shell.exec(ShellCommands.checked(command)) }.getOrNull() ?: return null
        return (ShellCommands.exitCode(output) ?: return null) to output
    }

    companion object {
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
 */
class AppMuter(
    private val audio: ShellAudio,
    private val ledger: AudioMuteLedger,
    private val enabled: () -> Boolean,
    /** Whether [packageName] is visible on the owner's own screen right now. */
    private val onOwnerScreen: (String) -> Boolean = { false },
    /** Called once per package whose mute was wanted and did not take. */
    private val failed: (String) -> Unit = {},
) {

    /** Keys muted by this task and not yet restored. */
    private val muted = LinkedHashSet<String>()

    /** Keys muted before their app was confirmed on screen; a refused launch restores these. */
    private val early = LinkedHashSet<String>()

    /** Keys the owner explicitly unmuted during this task: never re-muted by the automatic path. */
    private val userUnmuted = HashSet<String>()

    /** Called before the target is launched, so the app's first seconds are already silent. */
    @Synchronized
    fun beforeOpen(packageName: String, user: Int? = null) {
        val key = keyFor(packageName, user) ?: return
        if (key in muted || key in userUnmuted || !wanted(packageName)) return
        if (onOwnerScreen(packageName)) return
        if (muteNow(key)) early += key
    }

    /** Called when an app of this task appears on the agent's screen. */
    @Synchronized
    fun opened(packageName: String, user: Int? = null) {
        val key = keyFor(packageName, user) ?: return
        early -= key
        if (key in muted || key in userUnmuted || !wanted(packageName)) return
        if (onOwnerScreen(packageName)) {
            // Muting would silence the owner's own copy: say so instead of doing it.
            failed(packageName)
            return
        }
        if (!muteNow(key)) failed(packageName)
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

    /** Keys this task currently holds muted. For the report and for the UI's "N apps are quiet". */
    @Synchronized
    fun held(): Set<String> = muted.toSet()

    private fun muteNow(key: String): Boolean {
        // Record *before* writing: a kill between these two lines still leaves a restorable entry.
        val prior = audio.mode(key) ?: return false
        ledger.put(key, prior)
        if (!audio.mute(key)) {
            // The write did not take, so the recorded prior is not something to restore later: the app was never
            // muted, and restoring would overwrite a mode somebody set in the meantime.
            ledger.remove(key)
            return false
        }
        muted += key
        return true
    }

    private fun restoreNow(key: String): Boolean {
        // The ledger is the source of truth, not memory: a mute made by an earlier process is restored by key.
        val prior = ledger[key] ?: return true
        if (!audio.setMode(key, AudioMuteLedger.restoreMode(prior))) return false
        ledger.remove(key)
        return true
    }

    private fun wanted(packageName: String): Boolean = enabled() && packageName.isNotBlank()

    private fun keyFor(packageName: String, user: Int?): String? =
        packageName.takeIf { it.isNotBlank() }?.let { AppAudioKey.of(it, user) }
}

/**
 * Gives back the sound of everything an earlier, killed process muted.
 *
 * Called once when the app starts (and whenever a shell channel is (re)established), before any new task mutes
 * anything. A failure is kept in the ledger deliberately: the next launch tries again, and there is no state in
 * which a recorded mute is silently forgotten.
 */
class MuteRecovery(private val audio: ShellAudio, private val ledger: AudioMuteLedger) {

    /** True when nothing is left to restore. */
    fun recover(): Boolean = ledger.restoreAll { key, mode -> audio.setMode(key, mode) }

    /** What is still recorded, for the settings page's "these apps may still be silent" line. */
    fun pending(): List<String> = ledger.keys()
}

/** Where the ledger file lives, so every process agrees on one path. */
object MuteLedgerFile {
    fun of(context: Context): File = File(context.applicationContext.filesDir, "audio-mute-ledger.txt")
}
