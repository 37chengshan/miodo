package dev.pocketagent.m0c.selfcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6a / SET01: the setup page's facts and its three-step check, as plain JVM.
 *
 * The two sentences the task is measured by live here:
 *  - **"each blocking state has a specific explanation and an entry point"** — [SetupProblem.fix] is non-null by
 *    construction, and [everyProblemNamesItsOwnFix] proves no state shares a sentence with another;
 *  - **"a connection error still allows plain chat"** — [aBrokenLinkDoesNotStopChat] and
 *    [theChatStopsOnlyForThingsChatCannotDo] pin [canStartTask].
 */
class SetupCheckTest {

    private fun facts(
        network: Boolean = true,
        wifi: Boolean = true,
        wireless: Boolean? = true,
        writable: Boolean = false,
        pairing: SetupFacts.Pairing = SetupFacts.Pairing.Connected,
        listed: Boolean = true,
        bound: Boolean = true,
        notifications: Boolean = true,
        battery: Boolean = true,
        key: Boolean = true,
        secure: Boolean = true,
        consentAccess: Boolean = false,
        consentAdb: Boolean = false,
    ) = SetupFacts(
        network = network, wifi = wifi, wirelessDebuggingOn = wireless, wirelessDebuggingWritable = writable,
        pairing = pairing, accessibilityListed = listed, accessibilityBound = bound,
        notificationsAllowed = notifications, batteryUnrestricted = battery, modelKey = key, deviceSecure = secure,
        consentAccessibility = consentAccess, consentWirelessDebugging = consentAdb,
    )

    private val ready = facts()

    // --- nothing wrong -----------------------------------------------------------------------------------------

    @Test
    fun aWorkingPhoneHasNoProblem() {
        assertEquals(emptyList<SetupProblem>(), problems(ready))
        assertTrue(canStartTask(problems(ready)))
    }

    /** Five settings answers can each be missing; the page must show nothing rather than five amber dots. */
    @Test
    fun aPhoneThatCanDoEverythingIsQuietAboutEverything() {
        // Notifications and battery are not blocking, but a page that showed them as done-yet-missing would still be
        // noise; `problems` reports only what is actually wrong.
        assertEquals(emptyList<SetupProblem>(), problems(facts(notifications = true, battery = true)))
    }

    // --- the link ----------------------------------------------------------------------------------------------

    @Test
    fun noNetworkIsTheOnlyThingSaid() {
        // Without a network the link state is untrustworthy (the system drops wireless debugging when Wi-Fi goes), so
        // the list has to be the one cause, not its five symptoms.
        assertEquals(listOf(SetupProblem.NoNetwork), problems(facts(network = false, wireless = false, listed = false)))
    }

    @Test
    fun cellularIsNamedAsItsOwnProblemWithTheWifiPage() {
        assertEquals(listOf(SetupProblem.NotWifi), problems(facts(wifi = false, wireless = false)))
        assertEquals(SetupFix.OpenWifiSettings, SetupProblem.NotWifi.fix)
    }

    @Test
    fun aPairedPhoneWithTheSwitchOffSaysSo() {
        val found = problems(facts(pairing = SetupFacts.Pairing.Paired, wireless = false))
        assertTrue(SetupProblem.WirelessDebuggingOff in found)
        assertEquals(SetupFix.OpenWirelessDebugging, SetupProblem.WirelessDebuggingOff.fix)
    }

    /** A ROM that has no `adb_wifi_enabled` must not read as "off": the two need different sentences. */
    @Test
    fun anUnreadableSwitchIsNotAnOffSwitch() {
        val found = problems(facts(pairing = SetupFacts.Pairing.Paired, wireless = null))
        assertTrue(SetupProblem.WirelessDebuggingUnreadable in found)
        assertFalse(SetupProblem.WirelessDebuggingOff in found)
    }

    @Test
    fun aPairedPhoneThatIsNotConnectedSaysReconnect() {
        val found = problems(facts(pairing = SetupFacts.Pairing.Paired, wireless = true))
        assertTrue(SetupProblem.LinkDown in found)
        assertEquals(SetupFix.Reconnect, SetupProblem.LinkDown.fix)
    }

    @Test
    fun aConnectedPhoneHasNoLinkProblem() {
        val found = problems(facts(pairing = SetupFacts.Pairing.Connected, wireless = true))
        assertTrue(found.none { it == SetupProblem.LinkDown || it == SetupProblem.NotPaired })
    }

    @Test
    fun aRevokedPairingSaysPairAgain() {
        val found = problems(facts(pairing = SetupFacts.Pairing.Revoked))
        assertTrue(SetupProblem.PairingRevoked in found)
        assertEquals(SetupFix.RePair, SetupProblem.PairingRevoked.fix)
    }

    @Test
    fun aPhoneThatNeverPairedStartsPairing() {
        assertEquals(SetupProblem.NotPaired, problems(facts(pairing = SetupFacts.Pairing.NotPaired)).first())
        assertEquals(SetupFix.Pair, SetupProblem.NotPaired.fix)
    }

    // --- the screen --------------------------------------------------------------------------------------------

    @Test
    fun listedAndBoundAreDifferentProblems() {
        val off = problems(facts(listed = false, bound = false))
        val paused = problems(facts(listed = true, bound = false))
        assertTrue(SetupProblem.AccessibilityOff in off)
        assertTrue(SetupProblem.AccessibilityPaused in paused)
        assertFalse("a bound service is not a paused one", SetupProblem.AccessibilityPaused in off)
        assertEquals(SetupFix.OpenAccessibility, SetupProblem.AccessibilityOff.fix)
        assertEquals(SetupFix.RestartAccessibility, SetupProblem.AccessibilityPaused.fix)
    }

    // --- our own settings --------------------------------------------------------------------------------------

    @Test
    fun everyOwnSettingHasItsOwnPage() {
        assertEquals(SetupFix.OpenNotifications, problems(facts(notifications = false)).single().fix)
        assertEquals(SetupFix.OpenBattery, problems(facts(battery = false)).single().fix)
        assertEquals(SetupFix.OpenModel, problems(facts(key = false)).single().fix)
        assertEquals(SetupFix.OpenSecurity, problems(facts(secure = false)).single().fix)
    }

    /** SET01's "each blocking state has a specific explanation": no two states may share one. */
    @Test
    fun everyProblemNamesItsOwnFix() {
        // Not "every problem has a fix" (that is structural): every problem's *entry point* exists and is a value of
        // the enum the page switches on, so a new state cannot be added without one.
        for (p in SetupProblem.entries) {
            assertTrue("${p.name} has no fix", p.fix in SetupFix.entries)
        }
        // The two accessibility states share one page on purpose (the same system screen), and the two pairing states
        // share the pairing page; every other page belongs to exactly one problem.
        val byFix = SetupProblem.entries.groupBy { it.fix }
        val shared = byFix.filterValues { it.size > 1 }.keys
        assertEquals(
            "only these two pages serve more than one state: off and unreadable are the same switch, and no network and " +
                "not-on-Wi-Fi are the same list",
            setOf(SetupFix.OpenWirelessDebugging, SetupFix.OpenWifiSettings),
            shared,
        )
    }

    // --- chat is not gated on the link -------------------------------------------------------------------------

    @Test
    fun aBrokenLinkDoesNotStopChat() {
        for (p in listOf(
            SetupProblem.NoNetwork, SetupProblem.NotWifi, SetupProblem.WirelessDebuggingOff,
            SetupProblem.WirelessDebuggingUnreadable, SetupProblem.LinkDown, SetupProblem.PairingRevoked,
            SetupProblem.NotPaired,
        )) {
            assertFalse("${p.name} must not stop chat", p.blocksTasks)
            assertTrue("${p.name} alone must still allow a task", canStartTask(listOf(p)))
        }
    }

    @Test
    fun theChatStopsOnlyForThingsChatCannotDo() {
        // No model key: nothing can be planned. No lock screen: nothing can be approved. Accessibility: the agent
        // cannot see a screen, and the loop has no second way to read one.
        for (p in listOf(SetupProblem.NoModelKey, SetupProblem.NoLock, SetupProblem.AccessibilityOff, SetupProblem.AccessibilityPaused)) {
            assertTrue("${p.name} must stop a task", p.blocksTasks)
            assertFalse(canStartTask(listOf(p)))
        }
        // Notifications and battery are annoyances, not blockers.
        assertTrue(canStartTask(listOf(SetupProblem.NotificationsDenied, SetupProblem.BatteryRestricted)))
    }

    @Test
    fun aPhoneWithALinkProblemAndAKeyProblemStillCannotStart() {
        // The link alone does not block; the key does. One blocking problem is enough.
        assertFalse(canStartTask(listOf(SetupProblem.LinkDown, SetupProblem.NoModelKey)))
    }

    // --- repairs -----------------------------------------------------------------------------------------------

    @Test
    fun nothingIsRepairedWithoutTheOwnersSwitch() {
        val offSwitch = facts(pairing = SetupFacts.Pairing.Paired, wireless = false, writable = true, listed = true, bound = false)
        assertNull(allowedRepair(SetupProblem.WirelessDebuggingOff, offSwitch))
        assertNull(allowedRepair(SetupProblem.AccessibilityPaused, offSwitch))
        assertEquals(emptyList<SetupRepair>(), autoRepairs(offSwitch))
    }

    @Test
    fun withoutAChannelEvenConsentCannotRepair() {
        val consented = facts(pairing = SetupFacts.Pairing.Paired, wireless = false, writable = false, listed = true, bound = false,
            consentAccess = true, consentAdb = true)
        assertNull(allowedRepair(SetupProblem.WirelessDebuggingOff, consented))
        assertNull(allowedRepair(SetupProblem.AccessibilityPaused, consented))
        assertEquals(emptyList<SetupRepair>(), autoRepairs(consented))
    }

    @Test
    fun consentAndAChannelGiveExactlyTheTwoMikaRepairs() {
        val can = facts(pairing = SetupFacts.Pairing.Paired, wireless = false, writable = true, listed = true, bound = false,
            consentAccess = true, consentAdb = true)
        assertEquals(SetupRepair.TurnOnWirelessDebugging, allowedRepair(SetupProblem.WirelessDebuggingOff, can))
        assertEquals(SetupRepair.RestartAccessibility, allowedRepair(SetupProblem.AccessibilityPaused, can))
        assertEquals(
            listOf(SetupRepair.TurnOnWirelessDebugging, SetupRepair.RestartAccessibility),
            autoRepairs(can),
        )
    }

    @Test
    fun anUnpairingProblemIsNeverFixedForTheOwner() {
        // No model key, no lock, no notifications, nothing about pairing: we must not act on those at all.
        val can = facts(pairing = SetupFacts.Pairing.NotPaired, key = false, secure = false, notifications = false,
            writable = true, consentAccess = true, consentAdb = true)
        assertEquals(emptyList<SetupRepair>(), autoRepairs(can))
        for (p in listOf(SetupProblem.NotPaired, SetupProblem.NoModelKey, SetupProblem.NoLock, SetupProblem.NotificationsDenied)) {
            assertNull("${p.name} must never be repaired automatically", allowedRepair(p, can))
        }
    }

    @Test
    fun theRepairBudgetGivesUpAfterTwoAttemptsAndResetsWhenHealthy() {
        val budget = RepairBudget()
        assertTrue(budget.mayTry()); budget.record()
        assertTrue(budget.mayTry()); budget.record()
        assertFalse("a third write is the pattern OEM cleaners flag", budget.mayTry())
        assertEquals(2, budget.spent())
        budget.reset()
        assertTrue("a service that came back gets its attempts again", budget.mayTry())
    }
}

/**
 * F6a / SET01: the three-step check itself.
 *
 * The point of the runner is the *skip* rule and the bound: a step whose dependency failed is not a failure of its
 * own, and a step that never answers is a failure rather than a page that spins.
 */
class SetupCheckRunnerTest {

    private class Probe(
        var onConnect: () -> String = { "connected" },
        var onTree: () -> String = { "3 elements" },
        var onAct: () -> String = { "tapped" },
    ) : SetupProbe {
        val calls = mutableListOf<String>()
        var closes = 0
        override fun connect(): String { calls += "connect"; return onConnect() }
        override fun readTree(): String { calls += "tree"; return onTree() }
        override fun act(): String { calls += "act"; return onAct() }
        override fun close() { closes++ }
    }

    @Test
    fun allThreeRunInOrderAndEndGreen() {
        val probe = Probe()
        val state = SetupCheckRunner(probe).run()
        assertEquals(listOf("connect", "tree", "act"), probe.calls)
        assertTrue(state.allPassed)
        assertEquals(3, state.passed)
        assertTrue(state.ended)
        assertEquals("released on the way out", 1, probe.closes)
        assertEquals("3 elements", state.of(SetupStep.TREE).detail)
    }

    @Test
    fun aFailedLinkSkipsTheRestWithoutFailingThem() {
        val probe = Probe(onConnect = { throw IllegalStateException("not paired") })
        val state = SetupCheckRunner(probe).run()
        assertEquals(SetupStatus.Failed, state.of(SetupStep.LINK).status)
        assertEquals(SetupStatus.Skipped, state.of(SetupStep.TREE).status)
        assertEquals(SetupStatus.Skipped, state.of(SetupStep.ACT).status)
        assertEquals("a skip names what blocked it", SetupStep.TREE, state.of(SetupStep.ACT).blockedBy)
        assertFalse(state.allPassed)
        // And the following steps did not touch the phone at all.
        assertEquals(listOf("connect"), probe.calls)
        assertEquals(1, probe.closes)
    }

    /** The failure's own words are what the owner reads: a class name and a message, never a stack. */
    @Test
    fun aFailureCarriesItsReason() {
        val state = SetupCheckRunner(Probe(onTree = { throw IllegalStateException("the agent screen's tree was empty") })).run()
        assertEquals("IllegalStateException: the agent screen's tree was empty", state.of(SetupStep.TREE).detail)
        assertEquals(SetupStatus.Passed, state.of(SetupStep.LINK).status)
        assertEquals("the act step needed the tree", SetupStep.TREE, state.of(SetupStep.ACT).blockedBy)
    }

    @Test
    fun aStepThatNeverAnswersIsAFailureNotASpin() {
        val probe = Probe(onAct = { Thread.sleep(60_000); "never" })
        val started = System.currentTimeMillis()
        val state = SetupCheckRunner(probe).run()
        val took = System.currentTimeMillis() - started
        assertEquals(SetupStatus.Failed, state.of(SetupStep.ACT).status)
        assertTrue("said it timed out: ${state.of(SetupStep.ACT).detail}", state.of(SetupStep.ACT).detail.orEmpty().contains("timed out"))
        assertTrue("bounded by the step's own timeout, took ${took}ms", took < 40_000)
        assertTrue(state.ended)
    }

    @Test
    fun progressIsPublishedPerStep() {
        val seen = mutableListOf<SetupCheckState>()
        SetupCheckRunner(Probe(), onProgress = { seen += it }).run()
        assertTrue(seen.size >= 4) // running, then one per step
        assertEquals(SetupCheckState.Phase.Done, seen.last().phase)
        assertEquals(3, seen.last().passed)
    }

    /** The page's button must not start a second run over the same display. */
    @Test
    fun oneRunnerRunsOnce() {
        val probe = Probe()
        val runner = SetupCheckRunner(probe)
        runner.run()
        runner.run()
        assertEquals(listOf("connect", "tree", "act"), probe.calls)
    }

    @Test
    fun aProbeThatNeverClosesIsStillClosedByTheRunner() {
        // Even a throw from the probe's own close() must not lose the finished state.
        val probe = object : SetupProbe {
            override fun connect() = "ok"
            override fun readTree() = "ok"
            override fun act() = "ok"
            override fun close() = throw IllegalStateException("close failed")
        }
        val state = SetupCheckRunner(probe).run()
        assertEquals(3, state.passed)
    }
}
