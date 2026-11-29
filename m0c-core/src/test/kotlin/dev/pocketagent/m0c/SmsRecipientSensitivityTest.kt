package dev.pocketagent.m0c

import dev.pocketagent.contracts.*
import dev.pocketagent.engine.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SmsRecipientSensitivityTest {
    private val pkg = SmsObservationEvidence.PACKAGE
    private fun row(label: String = "Send to 555-1234", app: String = pkg) = Element(
        "ContactResult", ElementRole.BUTTON, label, pkg = app, windowId = 7,
        bounds = Bounds(0, 100, 1000, 200),
    )
    private fun screen(element: Element, composer: Boolean = false) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1, generation = 1,
        windows = listOf(Window(element.pkg, WindowType.APPLICATION, windowId = 7)),
        elements = listOf(element) + if (composer) listOf(Element(
            "$pkg:id/compose_message_text", ElementRole.EDIT_TEXT, value = "hello",
            pkg = pkg, windowId = 7, bounds = Bounds(0, 400, 800, 500),
        )) else emptyList(),
    )
    private fun request(element: Element, params: ActionParams = ActionParams.Tap) = ActionRequest(
        "a", "c", 1, ActionTarget(element.ref, element.pkg, 7, WindowType.APPLICATION, element.role, null),
        params = params, deadline = Long.MAX_VALUE,
    )

    @Test fun choosingTheObservedRecipientDoesNotAskOrReserveASend() {
        val e = row()
        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(request(e), screen(e)))
        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(request(e, ActionParams.TapAt(500, 150)), screen(e)))
    }

    @Test fun realSendAndSubmitAndOtherPackagesKeepTheirApproval() {
        for ((e, composer) in listOf(row("Send SMS") to true, row() to true, row(app = "other.app") to false)) {
            assertEquals(SensitivityReason.TERM, SensitivityRules.classify(request(e), screen(e, composer)))
        }
        val e = row()
        assertEquals(SensitivityReason.IME_SUBMIT,
            SensitivityRules.classify(request(e, ActionParams.EditorAction("send")), screen(e)))
    }

    @Test fun aModelSuppliedLabelCannotTurnARealSendIntoNavigation() {
        val e = row("Send SMS")
        val forged = request(e).let { it.copy(target = it.target.copy(label = "Send to 555-1234")) }
        assertEquals(SensitivityReason.TERM, SensitivityRules.classify(forged, screen(e, true)))
    }
}
