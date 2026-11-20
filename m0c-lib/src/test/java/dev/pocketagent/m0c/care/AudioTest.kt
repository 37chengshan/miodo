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
        /** key → mode as the platform would report it; an absent key means "never set". */
        val modes = LinkedHashMap<String, String>()
        val commands = mutableListOf<String>()
        var failWrites = false
        var unreachable = false

        override fun exec(command: String): String {
            commands += command
            if (unreachable) throw IllegalStateException("no channel")
            // `appops <verb> --user N pkg PLAY_AUDIO [mode]`
            val parts = command.substringBefore(" 2>&1").split(' ')
            val verb = parts.getOrNull(1)
            val pkg = parts.getOrNull(parts.indexOf("PLAY_AUDIO") - 1).orEmpty()
            val mode = parts.lastOrNull().takeIf { parts.indexOf("PLAY_AUDIO") == parts.size - 2 }
            return when (verb) {
                "get" -> {
                    val current = modes[pkg]
                    if (current == null) "No operations.\n__pa_exit=0" else "PLAY_AUDIO: $current; time=+1s\n__pa_exit=0"
                }
                "set" -> {
                    if (failWrites) "Error: could not set\n__pa_exit=1"
                    else {
                        if (mode == null) modes.remove(pkg) else modes[pkg] = mode
                        "__pa_exit=0"
                    }
                }
                else -> "__pa_exit=1"
            }
        }
    }

    private fun audio(shell: FakeAudio) = ShellAudio(runner = { shell }, currentUser = { 0 })

    private fun ledger(): AudioMuteLedger = AudioMuteLedger(File(tmp.root, "audio-mute-ledger.txt"))

    private fun muter(shell: FakeAudio, enabled: Boolean = true, onOwner: (String) -> Boolean = { false }, onFail: (String) -> Unit = {}) =
        AppMuter(
            audio = audio(shell),
            ledger = ledger(),
            enabled = { enabled },
            onOwnerScreen = onOwner,
            failed = onFail,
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
    fun anAppWhoseModeCannotBeReadIsNeverMuted() {
        // Nothing safe to restore to, so the only correct action is to leave it alone.
        val shell = FakeAudio()
        shell.unreachable = true
        val failing = mutableListOf<String>()
        val m = AppMuter(audio(shell), ledger(), enabled = { true }, failed = { failing += it })

        m.opened("com.example.app")

        assertEquals(listOf("com.example.app"), failing)
        assertTrue(m.held().isEmpty())
        assertTrue(ledger().isEmpty())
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
    fun anAppTheOwnerHasOpenOnTheirScreenIsNotMuted() {
        // PLAY_AUDIO is per package: muting it would silence the app in the owner's own hands.
        val shell = FakeAudio()
        shell.modes["com.example.app"] = "allow"
        val failing = mutableListOf<String>()
        val m = muter(shell, onOwner = { it == "com.example.app" }, onFail = { failing += it })

        m.opened("com.example.app")

        assertEquals("allow", shell.modes["com.example.app"])
        assertEquals(listOf("com.example.app"), failing)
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
        assertNull(audio(FakeAudio()).mode("; rm -rf /"))
        assertFalse(audio(FakeAudio()).mute("com.example.app;id"))
        assertFalse(audio(FakeAudio()).setMode("com.example.app;id", "allow"))
    }

    @Test
    fun theAppOpsModeIsReadFromThePlatformsOwnOutput() {
        assertEquals(
            "ignore",
            AudioMuteLedger.parseSetMode("PLAY_AUDIO: ignore; time=+1s"),
        )
        assertNull(AudioMuteLedger.parseSetMode("No operations."))
    }
}
