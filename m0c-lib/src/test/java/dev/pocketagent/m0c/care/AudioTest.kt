package dev.pocketagent.m0c.care

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * W1d: muting the app a task drives, and the ledger that gives the sound back after a kill.
 *
 * The ledger tests are the important half: a mute that outlives the process that made it is a phone that stays
 * silent until someone finds the setting, and that is the bug this port must not reproduce.
 */
class AudioTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeAudio : ShellRunner {
        /**
         * What the platform holds, keyed the way the platform sees it: one op per package per user.
         *
         * User 0 is the owner's own copy (the default), any other user is a second profile's copy, and the two
         * are separate ops — muting one must never write to the other. [keyOf] is that rule in one place.
         */
        val modes = LinkedHashMap<String, String>()
        val commands = mutableListOf<String>()
        var failWrites = false
        var unreachable = false
        /** A platform that prints success and leaves the op alone: what a read-back exists to catch. */
        var ignoreWrites = false
        /** Some builds read an explicit `allow` back as "never set" (see the ledger's header). */
        var allowReadsBackUnset = false
        /** A read that fails with an exit status: the platform (or an OEM) refusing to answer. */
        var failReads = false
        /** The next N successful read replies lose their exit marker: a reply cut short by the channel. */
        var truncatedReads = 0
        /** A channel that drops right after a successful write, so the read-back cannot be made. */
        var dropAfterSet = false

        /**
         * The status the fake's shell protocol would report: 0 for a command the fake carried out, 1 for one it
         * refused, and "not reported" only when the scenario explicitly says the reply was cut short.
         */
        override fun run(command: String): ShellOutput {
            if (truncatedReads > 0 && command.contains(" PLAY_AUDIO") && command.contains(" get ")) {
                // A reply the channel cut short: no text and no status, so nothing can be read out of it.
                commands += command
                truncatedReads--
                return ShellOutput("", exitCode = null)
            }
            val text = exec(command)
            val status = when {
                command.contains(" get ") && failReads -> 1
                command.contains(" set ") && failWrites -> 1
                command.contains(" set ") -> 0
                command.contains(" get ") -> 0
                else -> 1
            }
            return ShellOutput(text, status)
        }

        override fun exec(command: String): String {
            commands += command
            if (unreachable) throw IllegalStateException("no channel")
            // `appops <verb> --user N pkg PLAY_AUDIO [mode]`
            val parts = command.substringBefore(" 2>&1").split(' ')
            val verb = parts.getOrNull(1)
            val user = parts.getOrNull(parts.indexOf("--user") + 1)?.toIntOrNull() ?: 0
            val pkg = parts.getOrNull(parts.indexOf("PLAY_AUDIO") - 1).orEmpty()
            val mode = parts.lastOrNull().takeIf { parts.indexOf("PLAY_AUDIO") == parts.size - 2 }
            val key = keyOf(pkg, user)
            return when (verb) {
                "get" -> {
                    if (truncatedReads > 0) {
                        // The text arrives but the status does not: `run` reports null above, and `exec` keeps the
                        // old "text without a marker" shape for the callers that only scrape.
                        "No operations.\n"
                    } else if (failReads) "Error: appop not found\n__pa_exit=1"
                    else {
                        val current = modes[key]
                        if (current == null) "No operations.\n__pa_exit=0" else "PLAY_AUDIO: $current; time=+1s\n__pa_exit=0"
                    }
                }
                "set" -> {
                    if (failWrites) "Error: could not set\n__pa_exit=1"
                    else {
                        if (!ignoreWrites) {
                            if (mode == null || (mode == "allow" && allowReadsBackUnset)) modes.remove(key)
                            else modes[key] = mode
                        }
                        // The write landed and then the channel went away: the read-back cannot be made.
                        if (dropAfterSet) unreachable = true
                        "__pa_exit=0"
                    }
                }
                else -> "__pa_exit=1"
            }
        }

        /** The platform's key for one op: the owner's copy has no suffix, any other profile's is `pkg@user`. */
        fun keyOf(pkg: String, user: Int = 0): String = AppAudioKey.of(pkg, user.takeIf { it != 0 })

        fun modeOf(pkg: String, user: Int = 0): String? = modes[keyOf(pkg, user)]

        fun put(pkg: String, mode: String, user: Int = 0) {
            modes[keyOf(pkg, user)] = mode
        }

        /** Whether a command used [user]: the check the two-profile tests need. */
        fun wroteAsUser(pkg: String, user: Int): Boolean = commands.any {
            it.contains("--user $user ") && it.contains(" $pkg PLAY_AUDIO")
        }
    }

    private fun audio(shell: FakeAudio) = ShellAudio(runner = { shell }, currentUser = { 0 })

    private fun ledger(): AudioMuteLedger = AudioMuteLedger(File(tmp.root, "audio-mute-ledger.txt"))

    /** What a muter reported: the outcome per attempt, and the journal line it wrote. */
    private class Recorder {
        val outcomes = mutableListOf<Pair<MuteOutcome, String>>()
        val lines = mutableListOf<String>()
    }

    private fun muter(
        shell: FakeAudio,
        enabled: Boolean = true,
        onOwner: (String) -> Boolean = { false },
        recorded: Recorder = Recorder(),
    ) = AppMuter(
        audio = audio(shell),
        ledger = ledger(),
        enabled = { enabled },
        onOwnerScreen = onOwner,
        onOutcome = { outcome, pkg -> recorded.outcomes += outcome to pkg },
        log = { recorded.lines += it },
    )

    // --- the ledger file --------------------------------------------------------------------------------

    @Test
    fun theLedgerSurvivesTheProcessThatWroteIt() {
        val file = File(tmp.root, "ledger.txt")
        AudioMuteLedger(file).put("com.example.app", "allow")

        // A new instance is what the next launch has: the file is the only memory that survives the kill.
        val next = AudioMuteLedger(file)
        assertTrue(next.contains("com.example.app"))
        assertEquals("allow", next["com.example.app"])
    }

    @Test
    fun aUserCopyIsItsOwnEntry() {
        val file = File(tmp.root, "ledger.txt")
        val first = AudioMuteLedger(file)
        first.put("com.example.app", "allow")
        first.put("com.example.app@10", "ignore")

        val next = AudioMuteLedger(file)
        assertEquals(
            mapOf("com.example.app" to "allow", "com.example.app@10" to "ignore"),
            next.keys().associateWith { next[it] },
        )
        assertEquals("com.example.app" to 10, AppAudioKey.parse("com.example.app@10"))
        assertEquals("com.example.app" to null, AppAudioKey.parse("com.example.app"))
        assertNull(AppAudioKey.parse("not a package"))
    }

    @Test
    fun anEmptyLedgerDeletesItsFileRatherThanLeavingABlankOne() {
        val file = File(tmp.root, "ledger.txt")
        val ledger = AudioMuteLedger(file)
        ledger.put("com.example.app", "allow")
        assertTrue(file.isFile)
        ledger.remove("com.example.app")
        assertFalse("nothing to restore means no file", file.exists())
        assertTrue(AudioMuteLedger(file).isEmpty())
    }

    @Test
    fun aGarbledLineIsIgnoredAndDoesNotLoseTheGoodOnes() {
        val file = File(tmp.root, "ledger.txt")
        file.writeText("com.example.app allow\nthis is not a record\ncom.other.app ignore\n")
        val ledger = AudioMuteLedger(file)
        assertEquals(listOf("com.example.app", "com.other.app"), ledger.keys())
    }

    @Test
    fun aRecordedDefaultComesBackAsAllowNeverAsDefault() {
        // The audio system treats an explicit `default` as "no sound at all", while the platform's own default is
        // `allow`. Writing `default` back would leave the app silent forever.
        assertEquals("allow", AudioMuteLedger.restoreMode("default"))
        assertEquals("allow", AudioMuteLedger.restoreMode(null))
        assertEquals("allow", AudioMuteLedger.restoreMode(""))
        assertEquals("ignore", AudioMuteLedger.restoreMode("ignore"))
        assertEquals("deny", AudioMuteLedger.restoreMode("deny"))
    }

    @Test
    fun aFailedRestoreKeepsItsRecordSoTheNextLaunchTriesAgain() {
        val file = File(tmp.root, "ledger.txt")
        val ledger = AudioMuteLedger(file)
        ledger.put("com.example.app", "allow")
        assertFalse("the write did not take", ledger.restoreAll { _, _ -> false })
        assertTrue("so the record stays", AudioMuteLedger(file).contains("com.example.app"))
        assertTrue("the second attempt succeeds", ledger.restoreAll { _, _ -> true })
        assertFalse(file.exists())
    }

    @Test
    fun onlyRecordedPackagesAreTouched() {
        // Somebody's own `deny` on an unrelated app is not ours to change.
        val file = File(tmp.root, "ledger.txt")
        AudioMuteLedger(file).put("com.example.app", "allow")
        val written = mutableListOf<String>()
        AudioMuteLedger(file).restoreAll { key, _ -> written += key; true }
        assertEquals(listOf("com.example.app"), written)
    }

    // --- the muter --------------------------------------------------------------------------------------

    @Test
    fun thePriorModeIsRecordedBeforeTheMuteAndTheLedgerHoldsIt() {
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "allow"
        val m = muter(shell)

        m.beforeOpen("com.example.app")

        assertEquals("deny", shell.modes["com.example.app"])
        assertEquals(setOf("com.example.app"), m.held())
        assertTrue("the record is on disk, not just in memory", ledger().contains("com.example.app"))
    }

    @Test
    fun unknownOriginalModeNeverIssuesSet() {
        // Nothing safe to restore to, so the only correct action is to leave it alone. Not even the write is
        // attempted: muting an app whose prior mode is unknown is how an app stays silent forever.
        val shell = FakeAudio()
        shell.unreachable = true
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        assertEquals(listOf(MuteOutcome.NoTransport to "com.example.app"), recorded.outcomes)
        // The read was attempted and threw; the point is that no write followed it.
        assertTrue("an unknown prior mode is never written over", shell.commands.none { it.startsWith("appops set") })
        assertTrue(m.held().isEmpty())
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun transientUnparsableReadIsRetriedOnce() {
        // A busier channel can cut the first reply short (no status). The same question a moment later is a
        // different answer, and only reads are retried: the mute still starts from the real prior mode.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        shell.truncatedReads = 1
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.beforeOpen("com.example.app")

        assertEquals(listOf(MuteOutcome.Muted to "com.example.app"), recorded.outcomes)
        assertEquals("the first read, the retry, and the read-back", 3, shell.commands.count { it.startsWith("appops get") })
        assertEquals("the retry is a read, not a write", 1, shell.commands.count { it.startsWith("appops set") })
        assertTrue("two reads before the first write", shell.commands.take(2).all { it.startsWith("appops get") })
        assertTrue("the ledger has the prior mode it read", ledger().contains("com.example.app"))
        assertEquals(setOf("com.example.app"), m.held())
    }

    @Test
    fun anUnreadablePriorModeIsStillMutedAndRecordedAsDefault() {
        // H2, tt 11-23: muting is the app's own job. A prior mode we could not read is recorded as `default` and
        // the mute goes ahead — the old rule (write nothing without a prior) is what left every vivo task noisy
        // while telling the owner muting had failed.
        val shell = FakeAudio()
        shell.truncatedReads = 2
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        assertEquals(listOf(MuteOutcome.Muted to "com.example.app"), recorded.outcomes)
        assertEquals("a write did happen", 1, shell.commands.count { it.startsWith("appops set") })
        assertEquals("the restore value is the platform default", "default", ledger()["com.example.app"])
        assertEquals("and the app is held so the run gives the sound back", setOf("com.example.app"), m.held())
        assertEquals("two cut-short reads, then the read-back", 3, shell.commands.count { it.startsWith("appops get") })
    }

    @Test
    fun theProtocolStatusIsUsedWithoutATrailerInTheText() {
        // G4, vivo 11-23: `appops get` printed "No operations.\nDefault mode: allow" and exited 0, and the aim
        // read still failed because it parsed a `__pa_exit=` marker out of the text. A shell whose status arrives
        // out of band must be read as what it says, and "no operations" is Unset, not a failure.
        val shell = object : ShellRunner {
            val commands = mutableListOf<String>()
            override fun exec(command: String): String {
                commands += command
                return error("the status-carrying half must be used")
            }
            override fun run(command: String): ShellOutput {
                commands += command
                return when {
                    command.contains(" get ") -> ShellOutput("No operations.\nDefault mode: allow\n", exitCode = 0)
                    command.contains(" set ") -> ShellOutput("", exitCode = 0)
                    else -> ShellOutput("", exitCode = 1)
                }
            }
        }
        val audio = ShellAudio(runner = { shell }, currentUser = { 0 })

        assertEquals(AudioModeRead.Unset, audio.readMode("com.tencent.mm"))
        assertEquals(AudioWrite(0), audio.writeMode("com.tencent.mm", null, "deny"))
        assertTrue("no trailer is ever appended", shell.commands.none { it.contains("__pa_exit") })
    }

    @Test
    fun aRefusedReadIsRetriedOnceThenMutedWithADefaultRecord() {
        // A non-zero exit is the platform's answer, so it is not retried as a read — but H2 says the mute still
        // happens, with `default` on record (we did not see a mode, so the restore asks for the platform default).
        val shell = FakeAudio()
        shell.failReads = true
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        // Every read is refused, so the write cannot be confirmed — but it was attempted, and the record says
        // "we did not know the prior mode" rather than silently giving up.
        assertEquals(listOf(MuteOutcome.Unverified to "com.example.app"), recorded.outcomes)
        // One prior read, then two read-back attempts (the retry added by H2 step 3): every one is refused.
        assertEquals("the prior read and two read-backs, no extra", 3, shell.commands.count { it.startsWith("appops get") })
        assertEquals("and the mute still happened", 1, shell.commands.count { it.startsWith("appops set") })
        assertEquals("default", ledger()["com.example.app"])
    }

    @Test
    fun aFailedReadIsLoggedWithItsKindAndNotItsOutput() {
        // The line the 20:15 log was missing: which read failure it was. The command's own sentences stay out
        // of the log — they can quote a screen, and a kind is enough to tell the causes apart.
        val shell = FakeAudio()
        shell.failReads = true
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        val line = recorded.lines.first { it.contains("mute outcome=") }
        assertTrue("the failure kind: $line", line.contains("why=ExitCode"))
        assertFalse("the command's output is not in the log: $line", line.contains("appop not found"))
    }

    @Test
    fun aReadThePlatformRefusesStillMutesAndTheReasonSurvives() {
        // The channel is there and answers with a failure: a different fact from "no channel". The mute happens
        // anyway (H2), and the journal still names why the prior mode was unknown.
        val shell = FakeAudio()
        shell.failReads = true
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        assertEquals(listOf(MuteOutcome.Unverified to "com.example.app"), recorded.outcomes)
        assertTrue("the mute went through", shell.commands.any { it.startsWith("appops set") })
        assertEquals("default", ledger()["com.example.app"])
        assertTrue(
            "the log says the read was refused",
            recorded.lines.any { it.contains("mute outcome=Unverified") && it.contains("why=ExitCode") },
        )
    }

    @Test
    fun aFailedMuteDoesNotLeaveARecordBehind() {
        // The app is still audible, so restoring "the prior mode" later would overwrite a mode set in the meantime.
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "allow"
        shell.failWrites = true
        val m = muter(shell)

        m.opened("com.example.app")

        assertTrue(m.held().isEmpty())
        assertTrue("no orphan record", ledger().isEmpty())
    }

    @Test
    fun ownerUsingSamePackageIsSkippedSilently() {
        // PLAY_AUDIO is per package: muting it would silence the app in the owner's own hands. The skip is a
        // value of its own and carries no sentence — they are looking at the app, so they can hear it.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        val recorded = Recorder()
        val m = muter(shell, onOwner = { it == "com.example.app" }, recorded = recorded)

        m.opened("com.example.app")

        assertEquals("allow", shell.modeOf("com.example.app"))
        assertEquals(listOf(MuteOutcome.SkippedOwnerUsing to "com.example.app"), recorded.outcomes)
        assertFalse("nothing was attempted", shell.commands.any { it.startsWith("appops set") && it.contains(" deny") })
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun aSettingTurnedOffMidRunStopsFurtherMutes() {
        val shell = FakeAudio()
        shell.modes["com.one"] = "allow"
        shell.modes["com.two"] = "allow"
        var enabled = true
        val m = AppMuter(audio(shell), ledger(), enabled = { enabled })

        m.opened("com.one")
        enabled = false
        m.opened("com.two")

        assertEquals("deny", shell.modes["com.one"])
        assertEquals("allow", shell.modes["com.two"])
    }

    @Test
    fun aRefusedLaunchGivesBackWhatWasTakenEarly() {
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "allow"
        val m = muter(shell)

        m.beforeOpen("com.example.app")
        assertEquals("deny", shell.modes["com.example.app"])
        m.notOpened("com.example.app")

        assertEquals("allow", shell.modes["com.example.app"])
        assertTrue(m.held().isEmpty())
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun releaseAllGivesBackEverythingIncludingWhatAnEarlyOpenTook() {
        val shell = FakeAudio()
        shell.modes["com.one"] = "allow"
        shell.modes["com.two"] = "ignore"
        val m = muter(shell)

        m.beforeOpen("com.one")
        m.opened("com.two")
        assertTrue(m.releaseAll())

        assertEquals("allow", shell.modes["com.one"])
        assertEquals("ignore", shell.modes["com.two"])
        assertTrue(m.held().isEmpty())
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun aUserUnmuteSticksForTheRestOfTheRun() {
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "allow"
        val m = muter(shell)

        m.opened("com.example.app")
        assertTrue(m.unmute("com.example.app"))
        // The app appears again (a dialog, a redirect): the owner's explicit choice wins over the automatic path.
        m.opened("com.example.app")

        assertEquals("allow", shell.modes["com.example.app"])
        assertTrue(m.held().isEmpty())
    }

    @Test
    fun aMuteMadeByAKilledProcessIsRestoredByTheNextLaunch() {
        // The bug the ledger exists for: the run muted an app, the process died before its finally block.
        val file = File(tmp.root, "ledger.txt")
        AudioMuteLedger(file).put("com.example.app", "allow")
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "deny"

        val recovery = MuteRecovery(audio(shell), AudioMuteLedger(file))
        assertTrue(recovery.recover())

        assertEquals("allow", shell.modes["com.example.app"])
        assertTrue("and nothing is left to say", recovery.pending().isEmpty())
    }

    @Test
    fun anUnreachableChannelLeavesTheLedgerWaitingInsteadOfForgettingIt() {
        val file = File(tmp.root, "ledger.txt")
        AudioMuteLedger(file).put("com.example.app", "allow")
        val shell = FakeAudio()
        shell.unreachable = true

        val recovery = MuteRecovery(audio(shell), AudioMuteLedger(file))
        assertFalse(recovery.recover())
        assertEquals(listOf("com.example.app"), recovery.pending())
        assertEquals(listOf("com.example.app"), recovery.pending())
    }

    @Test
    fun aKeyThatIsNotAPackageNeverBecomesACommand() {
        // The ledger file is data on disk; a corrupted line must not be able to shape a shell command.
        assertEquals(AudioModeRead.Failed(FailKind.Invalid), audio(FakeAudio()).readMode("; rm -rf /"))
        assertFalse(audio(FakeAudio()).writeMode("com.example.app;id", null, "allow").ok)
        // A mode is one of our own words too, never a caller's string.
        assertFalse(audio(FakeAudio()).writeMode("com.example.app", null, "allow;id").ok)
    }

    @Test
    fun theAppOpsModeIsReadFromThePlatformsOwnOutput() {
        assertEquals(
            "ignore",
            AudioMuteLedger.parseSetMode("PLAY_AUDIO: ignore; time=+1s"),
        )
        assertNull(AudioMuteLedger.parseSetMode("No operations."))
    }

    // --- the read-back is what decides --------------------------------------------------------------------

    @Test
    fun zeroExitWithUnchangedAppOpIsUnverified() {
        // The platform prints success and leaves the op alone: a mute that trusts the exit code would tell the
        // owner the app is quiet while it is still able to play. The read-back is the only thing that can tell
        // the two apart.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        shell.ignoreWrites = true
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")

        assertEquals(listOf(MuteOutcome.Unverified to "com.example.app"), recorded.outcomes)
        assertEquals("allow", shell.modeOf("com.example.app"))
        assertTrue("the app never went quiet, so there is nothing to give back", m.held().isEmpty())
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun aWriteWhoseReadBackCannotBeMadeKeepsItsRecord() {
        // The opposite case: the write landed and the channel dropped before the read-back. The app may well be
        // silent now, so the record has to survive — the next launch is the only thing that can give the sound
        // back, and this run's release retries it too.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        shell.dropAfterSet = true
        val m = muter(shell)

        m.opened("com.example.app")

        assertEquals(setOf("com.example.app"), m.held())
        assertTrue("kept for the next launch", ledger().contains("com.example.app"))
    }

    @Test
    fun aRestoreThatReadsBackAsUnsetStillCounts() {
        // The ledger's header documents this one: the platform reads an explicit `allow` back as unset. A
        // verification that demanded `PLAY_AUDIO: allow` would leave every entry retrying forever on those builds.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        shell.allowReadsBackUnset = true
        val m = muter(shell)

        m.opened("com.example.app")
        assertTrue(m.releaseAll())

        assertNull("the op went back to never set", shell.modeOf("com.example.app"))
        assertTrue(ledger().isEmpty())
    }

    @Test
    fun twoProfilesRestoreTheirOwnModes() {
        // The same package in two profiles: `PLAY_AUDIO` is per user, so each copy is muted and restored in its
        // own profile. A restore that forgets the user either silences the owner's copy or leaves the other one
        // silent — and both are worse than not muting at all.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow", user = 0)
        shell.put("com.example.app", "ignore", user = 10)
        val m = muter(shell)

        m.opened("com.example.app", user = 0)
        m.opened("com.example.app", user = 10)
        assertEquals("deny", shell.modeOf("com.example.app", user = 0))
        assertEquals("deny", shell.modeOf("com.example.app", user = 10))
        assertTrue(m.releaseAll())

        assertEquals("allow", shell.modeOf("com.example.app", user = 0))
        assertEquals("ignore", shell.modeOf("com.example.app", user = 10))
        assertTrue("the owner's copy was written as user 0", shell.wroteAsUser("com.example.app", 0))
        assertTrue("the work copy was written as user 10", shell.wroteAsUser("com.example.app", 10))
    }

    @Test
    fun ledgerSurvivesRestartAndRestores() {
        // The process that muted can die before its release; what survives it is the file. A new process reads
        // it and gives the sound back — through the recorded user, and only when the write is read back as taken.
        val file = File(tmp.root, "audio-mute-ledger.txt")
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        val first = AppMuter(audio(shell), AudioMuteLedger(file), enabled = { true })
        first.opened("com.example.app")
        assertEquals("deny", shell.modeOf("com.example.app"))
        assertTrue("the record is on disk, not in the dead process", AudioMuteLedger(file).contains("com.example.app"))

        val recovery = MuteRecovery(audio(shell), AudioMuteLedger(file))
        assertTrue(recovery.recover())

        assertEquals("allow", shell.modeOf("com.example.app"))
        assertTrue(recovery.pending().isEmpty())
    }

    @Test
    fun everyAttemptIsLoggedWithItsOutcomeAndExitCode() {
        // The journal half of the spec: the outcome enum and the command's exit status, once per attempt. The
        // second open is already muted, so it is not an attempt and writes nothing.
        val shell = FakeAudio()
        shell.put("com.example.app", "allow")
        val recorded = Recorder()
        val m = muter(shell, recorded = recorded)

        m.opened("com.example.app")
        m.opened("com.example.app")

        assertEquals(1, recorded.lines.size)
        val line = recorded.lines.single()
        assertTrue("the outcome, by its enum name: $line", line.contains("outcome=Muted"))
        assertTrue("the exit status: $line", line.contains("exit=0"))
        assertTrue("and the package it was about: $line", line.contains("pkg=com.example.app"))
    }
}
