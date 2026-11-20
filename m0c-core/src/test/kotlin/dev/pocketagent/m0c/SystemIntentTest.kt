package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.sysintent.ApprovalNeed
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent
import dev.pocketagent.sysintent.SystemIntents
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun aCalendarEventIsConfirmedByTheEditorRatherThanByASecondPrompt() {
        // The composer the insert intent opens IS the confirmation: the owner sees the title and time and saves.
        // Asking again would be two confirmations for one action, and the second is the one people tap through.
        val need = SystemIntents.need(SystemIntent.AddEvent(title = "开会", beginMs = 1_700_000_000_000))
        assertEquals(ApprovalNeed.SYSTEM_CONFIRMS, need)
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
    fun anIntentActionHasNoElementTarget() {
        // The whole reason it is its own params kind: modelling it as a tap would have the gate judge a target that
        // does not exist.
        val params = ActionParams.System(SystemIntent.SetAlarm(7, 30))
        assertTrue(params is ActionParams.System)
        assertFalse(params is ActionParams.Tap)
    }
}
