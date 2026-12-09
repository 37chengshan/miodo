package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.engine.ApprovalTokenStore
import dev.pocketagent.engine.DispatchGate
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.JournalWriter
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ServiceFlight
import dev.pocketagent.engine.StopController
import dev.pocketagent.engine.TaskOwnership
import dev.pocketagent.engine.TaskState
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.sysintent.ApprovalNeed
import dev.pocketagent.sysintent.IntentCommand
import dev.pocketagent.sysintent.Refusal
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent
import dev.pocketagent.sysintent.SystemIntents
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5b: system intents do what a person would do through the clock or the calendar, and are judged the same way.
 *
 * The decision that matters is the approval stance, because the two wrong answers are both bad: asking for an alarm
 * teaches the owner to tap through confirmations, and not asking for something that leaves the phone is the thing
 * the approval gate exists to prevent.
 */
class SystemIntentTest {

    @Test
    fun anAlarmAndATimerNeedNoApproval() {
        // Nothing leaves the phone, and the owner can undo it in the clock app.
        assertEquals(ApprovalNeed.NONE, SystemIntents.need(SystemIntent.SetAlarm(hour = 7, minute = 30)))
        assertEquals(ApprovalNeed.NONE, SystemIntents.need(SystemIntent.SetTimer(seconds = 300)))
        assertEquals(
            ApprovalNeed.NONE,
            SystemIntents.need(SystemIntent.OpenSettings(SettingsPage.WIFI)),
        )
    }

    @Test
    fun aCalendarEventNeedsTheOwnersCardBeforeItIsSent() {
        // The calendar's own composer cannot be the confirmation: on a virtual display it opens where the owner
        // cannot see it, and the model can tap its save button — so "the system confirmed" would mean "the model
        // confirmed on the owner's behalf".
        val need = SystemIntents.need(SystemIntent.AddEvent(title = "开会", beginMs = 1_700_000_000_000))
        assertEquals(ApprovalNeed.OWNER_CARD, need)
    }

    @Test
    fun theCardShowsTheTitleAndWhenAndWhere() {
        // Two fact rows, and they are the right two: what is being created, and when/where.
        val (what, whenWhere) = SystemIntents.cardFacts(
            SystemIntent.AddEvent(
                title = "季度会",
                beginMs = 1_700_000_000_000,
                location = "会议室 A",
            ),
        )!!
        assertEquals("季度会", what)
        assertTrue(whenWhere.contains("会议室 A"), whenWhere)
        assertTrue(whenWhere.contains(":"), "the card must show a readable time, not an epoch: $whenWhere")
    }

    @Test
    fun aCalendarEventEndsTheTasksControlOverTheEditor() {
        // The simpler of the two options the review offered, and the one with no state: if the model could still act
        // on the editor, 保存 is not an outward-facing word, so nothing else would stop it tapping the button that
        // makes the event real.
        assertTrue(SystemIntents.handsOverAfterSending(SystemIntent.AddEvent("x", 1)))
        // An alarm and a timer leave nothing for the model to finish, so they do not end the task.
        assertFalse(SystemIntents.handsOverAfterSending(SystemIntent.SetAlarm(7, 30)))
        assertFalse(SystemIntents.handsOverAfterSending(SystemIntent.SetTimer(60)))
        assertFalse(SystemIntents.handsOverAfterSending(SystemIntent.OpenSettings(SettingsPage.WIFI)))
    }

    @Test
    fun saveIsNotAnOutwardFacingWordWhichIsExactlyTheHole() {
        // Pins the premise of the review: nothing in the risk vocabulary would have stopped the model from pressing
        // save on the calendar editor, so the fix has to be that the model never gets there.
        assertNull(dev.pocketagent.engine.RiskLabels.find("保存"))
        assertNull(dev.pocketagent.engine.RiskLabels.find("Save"))
    }

    @Test
    fun theGateTreatsAnOrdinaryIntentAsNotSensitive() {
        // A settings page and an alarm do not need the capsule; classifying them as sensitive would make every
        // alarm ask for an unlock.
        assertEquals(
            SensitivityReason.NONE,
            SensitivityRules.classify(requestWith(ActionParams.System(SystemIntent.SetAlarm(7, 30)))),
        )
        assertEquals(
            SensitivityReason.NONE,
            SensitivityRules.classify(
                requestWith(ActionParams.System(SystemIntent.OpenSettings(SettingsPage.SOUND))),
            ),
        )
    }

    /** A request that only names the params; an intent reads nothing else about the screen. */
    private fun requestWith(params: ActionParams) = dev.pocketagent.contracts.ActionRequest(
        actionId = "act-1",
        toolCallId = "call-1",
        observationGeneration = 1,
        target = dev.pocketagent.contracts.ActionTarget(
            ref = "",
            pkg = "com.pocketagent.clock",
            windowId = 0,
            windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
        ),
        params = params,
        deadline = 0L,
    )

    @Test
    fun anAlarmIsVerifiableAndACalendarEventIsNot() {
        // An alarm can be proven from the system's own next-alarm report; the calendar's outcome depends on what the
        // owner does in the editor, and the settings page is a screen the loop can see for itself.
        assertTrue(SystemIntents.verifiable(SystemIntent.SetAlarm(7, 30)))
        assertTrue(SystemIntents.verifiable(SystemIntent.SetTimer(60)))
        assertFalse(SystemIntents.verifiable(SystemIntent.AddEvent("x", 1)))
        assertFalse(SystemIntents.verifiable(SystemIntent.OpenSettings(SettingsPage.WIFI)))
    }

    @Test
    fun anAlarmIsProvenByTheNextAlarmChanging() {
        assertEquals(
            true,
            SystemIntents.alarmLanded(nextAlarmBefore = 1000, nextAlarmAfter = 2000, requestedAtMs = 500),
        )
    }

    @Test
    fun anUnchangedNextAlarmIsNotEvidenceOfFailureWhenAnEarlierAlarmExists() {
        // Someone already had an alarm at 06:00. Setting one at 07:00 legitimately does not change what the system
        // reports as "next", so calling that a failure would be wrong.
        assertNull(SystemIntents.alarmLanded(nextAlarmBefore = 1000, nextAlarmAfter = 1000, requestedAtMs = 500))
    }

    @Test
    fun anUnchangedNextAlarmIsAlwaysAmbiguousRatherThanAGuess() {
        // Both cases look identical from here: an earlier alarm legitimately is still "next", or a stale past value
        // means nothing was set. Guessing either way makes the owner re-set an alarm that exists, or tells them it
        // worked when it did not.
        assertNull(SystemIntents.alarmLanded(nextAlarmBefore = 1000, nextAlarmAfter = 1000, requestedAtMs = 2000))
        assertNull(SystemIntents.alarmLanded(nextAlarmBefore = 5000, nextAlarmAfter = 5000, requestedAtMs = 1000))
    }

    @Test
    fun nothingReadMeansUnknownRatherThanFailed() {
        // "No evidence" and "it did not work" are different answers, and only one should make the owner look again.
        assertNull(SystemIntents.alarmLanded(null, 2000, 500))
        assertNull(SystemIntents.alarmLanded(1000, null, 500))
    }

    @Test
    fun theSettingsWhitelistIsAClosedSetAndAnUnknownPageIsNotMapped() {
        // The whitelist is the whole guarantee: an action that could open any URI could open any screen.
        assertEquals(SettingsPage.WIFI, SettingsPage.fromWire("wifi"))
        assertNull(SettingsPage.fromWire("developer_options"))
        assertNull(SettingsPage.fromWire(null))
        assertNull(SettingsPage.fromWire(""))
    }

    @Test
    fun everyWhitelistedPageHasAWireName() {
        // A page with no wire name cannot be asked for by the model, so it would be dead code in the list.
        SettingsPage.entries.forEach { assertTrue(it.wire.isNotBlank(), "$it has no wire name") }
        assertEquals(SettingsPage.entries.size, SettingsPage.entries.map { it.wire }.toSet().size)
    }

    @Test
    fun aSkippedUiRequestIsAskedForRatherThanAssumed() {
        // The clock app may ignore EXTRA_SKIP_UI and open its screen; the intent asks, and the result reports what
        // actually happened instead of assuming silence.
        assertTrue(SystemIntent.SetAlarm(7, 30).skipUi)
        assertTrue(SystemIntent.SetTimer(60).skipUi)
    }

    @Test
    fun aCalendarEditorOpensOnTheOwnersScreenEvenWhenTheTaskIsOnAVirtualOne() {
        // The consequence the review named: an editor opened on the task's display disappears with it when the task
        // ends — the owner never sees it, saves nothing, and the event they approved never exists, while we report
        // that it was handed over. So this one goes to the owner's display.
        assertEquals(
            0,
            SystemIntents.targetDisplay(SystemIntent.AddEvent("x", 1), taskDisplayId = 33),
        )
        assertEquals(
            0,
            SystemIntents.targetDisplay(SystemIntent.AddEvent("x", 1), taskDisplayId = 0),
        )
    }

    @Test
    fun aSettingsPageStaysOnTheTasksDisplayBecauseTheModelWorksInIt() {
        // The other side of the judgement: a settings page is the loop's workspace, not a message to the owner. It
        // should live and die with the task's display, exactly like any screen the model drives.
        assertEquals(33, SystemIntents.targetDisplay(SystemIntent.OpenSettings(SettingsPage.WIFI), 33))
        assertEquals(0, SystemIntents.targetDisplay(SystemIntent.OpenSettings(SettingsPage.WIFI), 0))
    }

    @Test
    fun anAlarmHasNoEditorToKeepAlive() {
        // Nothing to finish, and the clock app is asked for no UI at all — so the task's display is irrelevant.
        assertEquals(33, SystemIntents.targetDisplay(SystemIntent.SetAlarm(7, 30), 33))
        assertEquals(33, SystemIntents.targetDisplay(SystemIntent.SetTimer(60), 33))
    }

    @Test
    fun anIntentActionHasNoElementTarget() {
        // The whole reason it is its own params kind: modelling it as a tap would have the gate judge a target that
        // does not exist.
        val params: ActionParams = ActionParams.System(SystemIntent.SetAlarm(7, 30))
        assertTrue(params is ActionParams.System)
        assertFalse(params is ActionParams.Tap)
    }

    // --- M11: the pre-flight, the gate, and the numbers --------------------------------------------------

    @Test
    fun beforeApprovalDoesNotPrepareOrStart() {
        // The engine asks before it dispatches; the gate must not be a way around that. Called directly with no
        // approval, an outward intent stops **before** `prepare` — and `prepare` is where an intent is built for a
        // launch. Moving this check below it would leave the intent prepared and the owner asked about nothing.
        val clock = FakeClock()
        val input = FakeInputBackend()
        val gate = DispatchGate(
            config = EngineConfig(taskId = TASK_ID, ownPackage = OWN_PKG, targetPackage = TARGET_PKG, epoch = 1L),
            clock = clock,
            journal = JournalWriter(InMemoryJournalStore(), clock),
            stopController = StopController(clock),
            tokens = ApprovalTokenStore(),
            mutations = Mutations(),
            hooks = EngineHooks.NONE,
            inputBackend = input,
            serviceFlight = ServiceFlight(),
        )
        val observation = ScenarioWorld("intent-gate-observation").current
        val intent = SystemIntent.AddEvent(title = "季度会", beginMs = 1_700_000_000_000)
        val outcome = gate.dispatch(
            request = requestWith(ActionParams.System(intent)),
            approval = null,
            capturedOwner = TaskOwnership(TASK_ID, 1L),
            liveOwner = { TaskOwnership(TASK_ID, 1L) },
            sensitive = false,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = 1L,
            fallbackObservation = observation,
        )
        assertFalse(outcome.dispatched, "nothing may reach the input layer unapproved")
        assertEquals("not_approved", outcome.result.reason)
        assertTrue(input.prepared.isEmpty(), "prepare must not run before the owner has answered")
        assertEquals(0, input.physicalInjections)

        // And the engine itself stops even earlier: the owner is asked, and nothing is prepared while the answer
        // is outstanding. (The world's authenticator answers at once; what matters is that the ask happened and
        // that the input layer never saw the intent.) A "no" then ends it with nothing sent.
        val world = ScenarioWorld("intent-engine-waits")
        world.onAuth = { AuthResult.CANCEL }
        val flow = world.engine.submit(
            requestWith(ActionParams.System(intent)).copy(actionId = "act-wait"),
        )
        assertEquals(1, world.authenticator.approvals.size, "the owner is asked once")
        assertTrue(world.inputBackend.prepared.isEmpty(), "nothing is prepared while the answer is outstanding")
        assertEquals(0, world.inputBackend.physicalInjections, "and nothing is sent")
        assertNotEquals(TaskState.COMPLETED, flow.state)
    }

    @Test
    fun invalidExtrasAreRefusedWithoutLaunch() {
        // One case per tool, because each is a different place a wrong number can come from. The previous code
        // coerced them (a 25th hour became 23, a zero-second timer became one), which quietly actuated something
        // nobody asked for; each of these is refused with the code that says the numbers are wrong.
        val cases = listOf(
            "alarm-hour" to SystemIntent.SetAlarm(hour = 25, minute = 0),
            "alarm-minute" to SystemIntent.SetAlarm(hour = 7, minute = 60),
            "alarm-day" to SystemIntent.SetAlarm(hour = 7, minute = 30, days = listOf(8)),
            "timer-zero" to SystemIntent.SetTimer(seconds = 0),
            "timer-too-long" to SystemIntent.SetTimer(seconds = SystemIntents.MAX_TIMER_SECONDS + 1),
            "event-end" to SystemIntent.AddEvent(
                title = "开会",
                beginMs = 1_700_000_000_000,
                endMs = 1_700_000_000_000,
            ),
            "event-title" to SystemIntent.AddEvent(title = " ", beginMs = 1_700_000_000_000),
        )
        cases.forEach { (name, intent) ->
            val world = ScenarioWorld("intent-invalid-$name")
            val flow = world.engine.submit(
                requestWith(ActionParams.System(intent)).copy(actionId = "act-$name"),
            )
            assertEquals("invalid_extras", flow.action.reason, "$name: the numbers are wrong")
            assertTrue(world.inputBackend.prepared.isEmpty(), "$name: nothing is prepared")
            assertEquals(0, world.inputBackend.physicalInjections, "$name: nothing is launched")
        }

        // The bounds are ranges, not a blanket refusal: the well-formed ends of each are accepted.
        assertNull(SystemIntents.invalid(SystemIntent.SetAlarm(hour = 0, minute = 0, days = listOf(1, 7))))
        assertNull(SystemIntents.invalid(SystemIntent.SetAlarm(hour = 23, minute = 59)))
        assertNull(SystemIntents.invalid(SystemIntent.SetTimer(seconds = 1)))
        assertNull(SystemIntents.invalid(SystemIntent.SetTimer(seconds = SystemIntents.MAX_TIMER_SECONDS)))
        assertNull(SystemIntents.invalid(SystemIntent.AddEvent("x", 1, endMs = 2)))
    }

    @Test
    fun unknownSettingsPageIsNotSupported() {
        // The whitelist is the whole guarantee: "open something similar" is exactly what it forbids. A page that is
        // not on it gets the code, and the list stays closed.
        assertEquals(Refusal.NotSupported, SystemIntents.settingsRefusal("developer_options"))
        assertEquals(Refusal.NotSupported, SystemIntents.settingsRefusal(null))
        assertNull(SystemIntents.settingsRefusal("wifi"))
        assertNull(SystemIntents.settingsRefusal("date"), "DATE is on the whitelist now")

        // Every page has a sendable shell form too — a page added without one would fail to compile, and this fails
        // if a page is ever added with no mapping.
        SettingsPage.entries.forEach { page ->
            assertNotNull(
                IntentCommand.forDisplay(SystemIntent.OpenSettings(page), displayId = 33),
                "no shell command for $page",
            )
        }
    }
}
