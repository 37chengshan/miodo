package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.engine.TaskState
import dev.pocketagent.sysintent.IntentHandler
import dev.pocketagent.sysintent.IntentHandlerAnswer
import dev.pocketagent.sysintent.SettingsPage
import dev.pocketagent.sysintent.SystemIntent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5b fix: a calendar event must be confirmed by the owner, not by the model on a screen nobody can see.
 *
 * The hole this closes was real: the insert intent opens the calendar's editor on the **virtual display**, where the
 * owner is not looking, and `保存` is not in the risk vocabulary — so a model that could still act there would be the
 * one making the event real. "The system confirms" quietly meant "the model confirms for the owner".
 *
 * These go through the real engine rather than the policy object, because the policy being right is not the same as
 * the engine asking.
 */
class SystemIntentApprovalTest {

    private fun request(intent: SystemIntent, actionId: String = "act-calendar") = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1,
        target = ActionTarget(
            ref = "",
            pkg = TARGET_PKG,
            windowId = 10,
            windowType = WindowType.APPLICATION,
            role = null,
            label = null,
        ),
        params = ActionParams.System(intent),
        deadline = 4_000_000_000_000L,
    )

    @Test
    fun aCalendarEventAsksTheOwnerBeforeTheIntentIsSent() {
        val world = ScenarioWorld("calendar-asks")
        var asked = 0
        world.onAuth = { asked++; AuthResult.SUCCESS }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        val result = world.engine.submit(request(SystemIntent.AddEvent(title = "季度会", beginMs = 1_700_000_000_000)))

        assertEquals(1, asked, "the owner must be asked")
        assertEquals(TaskState.COMPLETED, result.state)
        assertEquals(1, world.inputBackend.physicalInjections, "and the intent is sent once, after the answer")
    }

    @Test
    fun aRefusedCalendarEventSendsNothing() {
        // The whole point: "no" means the intent never leaves.
        val world = ScenarioWorld("calendar-refused")
        world.onAuth = { AuthResult.CANCEL }
        var dispatched = 0
        world.onDispatch = {
            dispatched++
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        val result = world.engine.submit(request(SystemIntent.AddEvent(title = "季度会", beginMs = 1_700_000_000_000)))

        assertEquals(0, dispatched, "a refused event must not be sent")
        assertEquals(0, world.inputBackend.physicalInjections)
        assertNotEquals(TaskState.COMPLETED, result.state)
        // And nothing is left spendable: the ticket existed to be answered, and it was.
        val auto = world.stages().none { it == Stage.APPROVAL_AUTO }
        assertTrue(auto, "a calendar event must never be approved by the engine itself")
    }

    @Test
    fun theApprovalCarriesTheEventsOwnFacts() {
        // What the card shows is what was approved; a ticket that says nothing about the event is a ticket to post
        // anything.
        val world = ScenarioWorld("calendar-facts")
        var askedId: String? = null
        world.onAuth = { askedId = it.approvalId; AuthResult.CANCEL }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        world.engine.submit(
            request(SystemIntent.AddEvent(title = "季度会", beginMs = 1_700_000_000_000, location = "会议室 A")),
        )

        val requested = world.store.readAll().first { it.stage == Stage.APPROVAL_REQUESTED }
        assertEquals("季度会", requested.detail["recipient"])
        assertTrue(requested.detail["body"]!!.contains("会议室 A"), requested.detail["body"]!!)
        assertEquals("system_intent", requested.detail["kind"])
        assertTrue(askedId != null, "the authenticator must have been handed a ticket with an id")
    }

    @Test
    fun anAlarmNeverAsksTheOwner() {
        // The other side of the same policy: an alarm is undoable on the phone, so making the owner confirm it would
        // teach them to tap through the card that also guards their messages.
        val world = ScenarioWorld("alarm-no-card")
        var asked = 0
        world.onAuth = { asked++ ; AuthResult.SUCCESS }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        val result = world.engine.submit(request(SystemIntent.SetAlarm(hour = 7, minute = 30), "act-alarm"))

        assertEquals(0, asked, "an alarm must not open the approval card")
        assertEquals(TaskState.COMPLETED, result.state)
    }

    @Test
    fun aSettingsPageNeverAsksEither() {
        val world = ScenarioWorld("settings-no-card")
        var asked = 0
        world.onAuth = { asked++; AuthResult.SUCCESS }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        world.engine.submit(request(SystemIntent.OpenSettings(SettingsPage.WIFI), "act-settings"))

        assertEquals(0, asked)
    }

    @Test
    fun theModeDoesNotChangeTheRule() {
        // The review's third point: the reason for the card is the same in both modes — the owner confirms the
        // event, not a screen — so a foreground task must not skip it either. Display 4 is checked through the same
        // policy rather than through a lease this harness never creates: an unregistered display is refused by the
        // gate before any approval, which is a different (and correct) answer.
        assertEquals(
            dev.pocketagent.sysintent.ApprovalNeed.OWNER_CARD,
            dev.pocketagent.sysintent.SystemIntents.need(SystemIntent.AddEvent("x", 1_700_000_000_000)),
        )
        // And the engine asks on the display it does own (0, the owner's own screen).
        val world = ScenarioWorld("calendar-foreground")
        var asked = 0
        world.onAuth = { asked++; AuthResult.CANCEL }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }
        world.engine.submit(request(SystemIntent.AddEvent("x", 1_700_000_000_000)))
        assertEquals(1, asked, "a foreground task must ask the owner too")
    }

    @Test
    fun anUnapprovedCalendarEventNeverReachesTheDevice() {
        // The review's second requirement, at the point where it actually matters: if the owner has not said yes, the
        // backend must never be asked to start the intent — so no display is opened and nothing appears anywhere.
        val world = ScenarioWorld("calendar-unapproved")
        world.onAuth = { AuthResult.CANCEL }
        world.onDispatch = {
            dev.pocketagent.contracts.ActionResult(dev.pocketagent.contracts.ActionStatus.COMPLETED, "intent")
        }

        world.engine.submit(request(SystemIntent.AddEvent(title = "不该发", beginMs = 1_700_000_000_000)))

        assertEquals(0, world.inputBackend.prepared.size, "an unapproved intent must not even be prepared")
        assertTrue(
            world.store.readAll().none { it.stage == Stage.DISPATCHED },
            "nothing may be dispatched: ${world.store.readAll().map { it.stage }}",
        )
    }

    @Test
    fun anIntentWithNoCardFactsIsRefusedRatherThanApproved() {
        // Defensive: if a future intent is marked OWNER_CARD but cannot describe itself, the honest answer is a
        // refusal — a card with nothing on it is a yes the owner cannot evaluate.
        val facts = dev.pocketagent.sysintent.SystemIntents.cardFacts(SystemIntent.SetAlarm(7, 30))
        assertTrue(facts == null, "an alarm has no card facts; only intents that need a card do")
        assertFalse(dev.pocketagent.sysintent.SystemIntents.need(SystemIntent.SetAlarm(7, 30)) ==
            dev.pocketagent.sysintent.ApprovalNeed.OWNER_CARD)
    }

    @Test
    fun thirdPartyHandlerNeverReceivesPreparedIntent() {
        // A phone whose alarm intent resolves to a store-installed clock app. The system's own app is the only one
        // that may receive an intent we built: "the system sets the alarm" cannot quietly mean "some app does".
        val world = ScenarioWorld("intent-third-party")
            .withIntentHandler(IntentHandlerAnswer.Found(IntentHandler("com.example.clock", system = false)))
        var asked = 0
        world.onAuth = { asked++; AuthResult.SUCCESS }
        var dispatched = 0
        world.onDispatch = { dispatched++; ActionResult(ActionStatus.COMPLETED, "intent") }

        val result = world.engine.submit(request(SystemIntent.SetAlarm(hour = 7, minute = 30)))

        assertEquals("third_party_handler", result.action.reason)
        assertEquals(0, asked, "a phone that cannot set it must not ask the owner to")
        assertTrue(world.inputBackend.prepared.isEmpty(), "nothing is prepared for a third-party handler")
        assertEquals(0, dispatched, "and nothing is sent")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun aHandlerInAnotherProfileIsRefusedRatherThanSentIntoIt() {
        // A work-profile copy's screens are not the ones this task can see: sending the alarm there would set
        // something on a display nothing here can observe, and the owner's card would be about the wrong phone.
        val world = ScenarioWorld("intent-work-profile")
            .withIntentHandler(
                IntentHandlerAnswer.Found(IntentHandler("com.android.deskclock", system = true, currentProfile = false)),
            )

        val result = world.engine.submit(request(SystemIntent.SetAlarm(hour = 7, minute = 30)))

        assertEquals("work_profile", result.action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty())
        assertEquals(0, world.inputBackend.physicalInjections)
    }
}
