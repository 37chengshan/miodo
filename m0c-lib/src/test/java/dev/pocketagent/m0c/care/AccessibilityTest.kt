package dev.pocketagent.m0c.care

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1d: the accessibility self-heal, and the consent gate that makes it *not* silent.
 *
 * The single most important test here is [nothingIsWrittenUnlessTheOwnerSaidYes]: the whole reason this port is
 * not a copy of Mika's is that vivo's phone manager treats an app that re-enables its own accessibility service
 * as suspicious, so the default has to be "tell the owner", not "fix it quietly".
 */
class AccessibilityTest {

    // --- the list itself --------------------------------------------------------------------------------

    @Test
    fun anUnsetValueReadsAsAnEmptyListAndNotAsTheWordNull() {
        // `settings get` answers the literal string "null" for a key never written; treating it as an entry is how
        // a component named "null" would be written back.
        assertEquals(emptyList<String>(), AccessibilityList.entries("null"))
        assertEquals(emptyList<String>(), AccessibilityList.entries(""))
        assertEquals(emptyList<String>(), AccessibilityList.entries(null))
        assertEquals(listOf("a/.B"), AccessibilityList.entries(" a/.B \n"))
    }

    @Test
    fun theTwoSpellingsOfTheSameComponentCompareEqual() {
        // "pkg/.Svc" and "pkg/pkg.Svc" are the same component; a list written by the platform uses one, our
        // command may build the other, and "contains" must not add a duplicate.
        val full = "com.example/com.example.Service"
        val short = "com.example/.Service"
        assertEquals(short, AccessibilityList.with("com.example/.Service", full))
        assertEquals(full, AccessibilityList.with(full, short))
        assertTrue(AccessibilityList.contains("com.example/.Service", full))
    }

    @Test
    fun everyOtherServiceIsKeptVerbatim() {
        // The list is somebody's settings screen. Only our own component may change.
        val current = "com.other/.One:com.example/.Service:com.third/.Three"
        assertEquals("com.other/.One:com.third/.Three", AccessibilityList.without(current, "com.example/.Service"))
        assertEquals(
            "com.other/.One:com.example/.Service:com.third/.Three",
            AccessibilityList.with(current, "com.example/.Service"),
        )
        // Adding to an empty/unset list does not invent a leading colon.
        assertEquals("com.example/.Service", AccessibilityList.with("null", "com.example/.Service"))
    }

    @Test
    fun clearingTheListDeletesTheKeyInsteadOfWritingAnEmptyString() {
        // An empty string reads back as "enabled" to some ROMs, which leaves a service running that is no longer
        // in anyone's list.
        assertEquals(
            listOf("settings delete secure enabled_accessibility_services", "settings put secure accessibility_enabled 0"),
            AccessibilityCommands.write(""),
        )
        assertTrue(AccessibilityCommands.write("a/.B").all { it.startsWith("settings put") })
    }

    @Test
    fun aComponentInOurOwnPackageUsesTheShortForm() {
        assertEquals(
            "dev.pocketagent.m0c/.M0cService",
            AccessibilityCommands.component("dev.pocketagent.m0c", "dev.pocketagent.m0c.M0cService"),
        )
        // A merged build can carry a different applicationId while the class stays in the namespace; the full
        // name is then required, and guessing short would name a class that does not exist.
        assertEquals(
            "dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService",
            AccessibilityCommands.component("dev.pocketagent.appui.proto", "dev.pocketagent.m0c.M0cService"),
        )
    }

    @Test
    fun theQuotedListSurvivesAQuoteInIt() {
        assertEquals("'a'\\''b'", ShellCommands.quote("a'b"))
    }

    @Test
    fun anExitStatusIsReadFromTheAppendedMarkerOnly() {
        assertEquals(0, ShellCommands.exitCode("done\n__pa_exit=0"))
        assertEquals(1, ShellCommands.exitCode("Error: no such package\n__pa_exit=1"))
        assertNull("a truncated reply proves nothing", ShellCommands.exitCode("fields:\n"))
    }

    // --- loss detection ---------------------------------------------------------------------------------

    @Test
    fun bothWaysOfBeingOffAreDetectedAndNamedDifferently() {
        // Removed = a force-stop or a cleaner took it out of the list. Unbound = it is listed but the platform
        // thinks it crashed, and it will only rebind after the list changes.
        assertEquals(AccessibilityLoss.Removed, AccessibilityObservation(listed = false, connected = false).loss)
        assertEquals(AccessibilityLoss.Unbound, AccessibilityObservation(listed = true, connected = false).loss)
        assertNull(AccessibilityObservation(listed = true, connected = true).loss)
        assertNull(AccessibilityObservation(listed = false, connected = true).loss)
    }

    // --- the consent gate -------------------------------------------------------------------------------

    @Test
    fun nothingIsWrittenUnlessTheOwnerSaidYes() {
        // The default. Every other condition is already satisfied here, so only consent can refuse.
        assertFalse(
            AccessibilityRepairPolicy.mayRepair(
                consent = RepairConsent.AskFirst,
                loss = AccessibilityLoss.Removed,
                shellAvailable = true,
                userUnlocked = true,
                attemptsSoFar = 0,
            ),
        )
        assertTrue(
            AccessibilityRepairPolicy.mayRepair(
                consent = RepairConsent.Allowed,
                loss = AccessibilityLoss.Removed,
                shellAvailable = true,
                userUnlocked = true,
                attemptsSoFar = 0,
            ),
        )
    }

    @Test
    fun repairWaitsForAChannelAnUnlockedPhoneAndAFreeAttempt() {
        val allowed = RepairConsent.Allowed
        val loss = AccessibilityLoss.Unbound
        assertFalse("no shell: the command would fail silently", AccessibilityRepairPolicy.mayRepair(allowed, loss, shellAvailable = false, userUnlocked = true, attemptsSoFar = 0))
        assertFalse("a locked phone cannot read the secure setting", AccessibilityRepairPolicy.mayRepair(allowed, loss, shellAvailable = true, userUnlocked = false, attemptsSoFar = 0))
        assertFalse("two restarts is all we spend", AccessibilityRepairPolicy.mayRepair(allowed, loss, shellAvailable = true, userUnlocked = true, attemptsSoFar = AccessibilityRepairPolicy.MAX_ATTEMPTS))
        assertFalse("a service that is running needs no repair", AccessibilityRepairPolicy.mayRepair(allowed, null, shellAvailable = true, userUnlocked = true, attemptsSoFar = 0))
    }

    @Test
    fun theAttemptPaiseGrowsAndTheFirstOneIsImmediate() {
        assertEquals(0L, AccessibilityRepairPolicy.backoffMs(1))
        assertEquals(5_000L, AccessibilityRepairPolicy.backoffMs(2))
        // Two writes too close together are lost, so the removal-to-add-back gap grows with the attempt.
        assertEquals(1_000L, AccessibilityRepairPolicy.gapMs(1))
        assertEquals(2_000L, AccessibilityRepairPolicy.gapMs(2))
    }

    // --- the repair sequences ---------------------------------------------------------------------------

    private class FakeShell(vararg responses: String) : ShellRunner {
        private val queue = ArrayDeque(responses.toList())
        val commands = mutableListOf<String>()

        override fun exec(command: String): String {
            commands += command
            return queue.removeFirstOrNull() ?: "__pa_exit=0"
        }
    }

    private fun repair(shell: ShellRunner?, gap: MutableList<Long> = mutableListOf()): AccessibilityRepair =
        AccessibilityRepair(runner = { shell }, component = "dev.self/.Svc", sleep = { gap += it })

    @Test
    fun aServiceThatIsListedButNotBoundIsRemovedAndAddedBack() {
        // The platform only rebinds after the list changes, so a listed-but-dead service needs a real cycle.
        val shell = FakeShell(
            "com.other/.One:dev.self/.Svc", // read
            "__pa_exit=0", // write without us
            "__pa_exit=0", // accessibility_enabled 1
            "com.other/.One", // re-read inside the gap (someone toggled another service meanwhile)
            "__pa_exit=0", // write with us — and the other service survives because we re-read
            "__pa_exit=0",
        )
        val gap = mutableListOf<Long>()
        val result = repair(shell, gap).run(1_000L, AccessibilityObservation(listed = true, connected = false))

        assertEquals(RepairResult.Repaired, result)
        assertEquals(listOf(1_000L), gap)
        // The add-back is the last command that writes the *list*; the master toggle follows it.
        val listWrites = shell.commands.filter { it.contains("enabled_accessibility_services") }
        assertTrue(
            "the add-back must use the list read inside the gap, not the pre-gap one: $listWrites",
            listWrites.last().contains("com.other/.One:dev.self/.Svc"),
        )
    }

    @Test
    fun aServiceThatWasTakenOutOfTheListIsJustAdded() {
        val shell = FakeShell(
            "null", // read: never written
            "__pa_exit=0",
            "__pa_exit=0",
        )
        val gap = mutableListOf<Long>()
        val result = repair(shell, gap).run(1_000L, AccessibilityObservation(listed = false, connected = false))

        assertEquals(RepairResult.Repaired, result)
        assertTrue("no removal happened, so there is no gap to wait", gap.isEmpty())
        assertTrue(shell.commands[0].contains("settings get"))
        assertTrue("the write has to carry our component", shell.commands[1].contains("dev.self/.Svc"))
    }

    @Test
    fun aFailedWriteReportsTheCommandAndIsNotBelieved() {
        val shell = FakeShell(
            "dev.self/.Svc",
            "__pa_exit=1", // the removal failed
        )
        val result = repair(shell).run(1_000L, AccessibilityObservation(listed = true, connected = false))
        assertTrue(result.toString(), result is RepairResult.Failed)
        // Removing the only entry empties the list, and an empty list is a delete plus a master-toggle write.
        assertTrue(
            "the report names the command that failed",
            (result as RepairResult.Failed).detail.contains("settings"),
        )
    }

    @Test
    fun aFailedAddBackPutsTheOriginalListBack() {
        // Never leave the service missing because our second write failed: present-but-unbound is recoverable,
        // gone is what makes the owner find it "suddenly off" with no explanation.
        val shell = FakeShell(
            "com.other/.One:dev.self/.Svc", // read
            "__pa_exit=0", // remove
            "__pa_exit=0", // enabled 1
            "com.other/.One", // re-read
            "__pa_exit=1", // add back fails
            "__pa_exit=0", // restore original
            "__pa_exit=0",
        )
        val result = repair(shell).run(1_000L, AccessibilityObservation(listed = true, connected = false))
        assertTrue(result is RepairResult.Failed)
        val listWrites = shell.commands.filter { it.contains("enabled_accessibility_services") }
        assertTrue(
            "the restore writes the list that still had our component: $listWrites",
            listWrites.last().contains("com.other/.One:dev.self/.Svc"),
        )
    }

    @Test
    fun noChannelIsNotAFailureOfThePhone() {
        assertEquals(RepairResult.NoChannel, repair(null).run(1_000L, AccessibilityObservation(listed = false, connected = false)))
    }

    @Test
    fun aThrowingChannelIsReportedAndDoesNotEscape() {
        val throwing = object : ShellRunner {
            override fun exec(command: String): String = throw IllegalStateException("channel went away")
        }
        assertTrue(repair(throwing).run(1_000L, AccessibilityObservation(listed = true, connected = false)) is RepairResult.Failed)
    }
}
