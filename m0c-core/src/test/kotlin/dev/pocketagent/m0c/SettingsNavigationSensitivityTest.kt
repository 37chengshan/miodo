package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * TOOLS-1124 c10: ordinary navigation through a settings list is not a sensitive action.
 *
 * The measured symptom (5560, three runs, two of them): the Settings home page was up with 58 readable elements, the
 * model answered once, and four seconds later the card said "this step needs you" with no detail. Before blaming the
 * rules, this pins what they actually answer for a settings list — because a false positive here would make every
 * settings task a hand-over.
 *
 * These are classification tests, not engine tests: `SystemIntentApprovalTest` and the gate tests cover the engine
 * path. What is worth pinning is the two shapes side by side, so a future widening of the word tables or the overlap
 * rule shows up as one of these going red rather than as a card nobody can explain.
 */
class SettingsNavigationSensitivityTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun row(index: Int, label: String, container: Element? = null) = Element(
        "row$index", ElementRole.LIST_ITEM, label, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 100 + index * 120, 1000, 100 + (index + 1) * 120),
        actionable = true, displayId = display,
    )

    private fun container() = Element(
        "list", ElementRole.OTHER, null, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 100, 1000, 2400), actionable = true, displayId = display,
    )

    private fun screen(elements: List<Element>) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1, generation = 1, contentVersion = 1,
        incarnation = "lease", displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = elements,
    )

    private fun tap(element: Element) = ActionRequest(
        actionId = "a", toolCallId = "c", observationGeneration = 1,
        target = ActionTarget(
            ref = element.ref, pkg = element.pkg, windowId = element.windowId,
            windowType = WindowType.APPLICATION, role = element.role, label = element.label,
            activity = null, displayId = display,
        ),
        params = ActionParams.Tap, deadline = Long.MAX_VALUE,
    )

    // ---- CAP-2: a focus tap on a field is not an action -----------------------------------------------

    /**
     * Android 17's Messages "New chat": an **unlabeled** editable field with an overlapping hint that says
     * "Type name, phone number, or email". Tapping it is how a person focuses it; nothing is sent by the tap.
     *
     * 20261129-134052 (3/3): every such tap was classified `UNKNOWN` (empty label) or overlap-sensitive, the gate
     * asked for an approval carrying no effect digest, and the port got `effect_unobservable` — the model could
     * not even focus the recipient box before typing.
     */
    private fun fieldTapScreen(): Observation {
        val field = Element(
            ref = "ContactSearchField", role = ElementRole.EDIT_TEXT, label = null, value = "",
            pkg = pkg, windowId = 7, bounds = Bounds(173, 538, 726, 640), actionable = true,
            displayId = display,
        )
        val hint = Element(
            ref = "path:7:0.1", role = ElementRole.TEXT, label = "Type name, phone number, or email",
            pkg = pkg, windowId = 7, bounds = Bounds(173, 538, 726, 640), displayId = display,
        )
        return screen(listOf(field, hint))
    }

    @Test
    fun aTapOnAnUnlabeledEditableFieldIsFocusNotAnApproval() {
        val observation = fieldTapScreen()
        val field = observation.elements.first { it.ref == "ContactSearchField" }
        assertEquals(
            SensitivityReason.NONE,
            SensitivityRules.classify(tap(field), observation),
        )
    }

    @Test
    fun aPointTapOnAnEditableFieldIsFocusToo() {
        val observation = fieldTapScreen()
        val point = ActionRequest(
            actionId = "p", toolCallId = "p", observationGeneration = 1,
            target = ActionTarget(
                ref = "", pkg = pkg, windowId = 7, windowType = WindowType.APPLICATION,
                activity = null, displayId = display,
            ),
            params = ActionParams.TapAt(400, 600), deadline = Long.MAX_VALUE,
        )
        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(point, observation))
    }

    @Test
    fun anUnlabeledButtonStillAsks() {
        // The rule is about fields only: a bare control that could do anything keeps the fail-closed answer.
        val blank = Element(
            ref = "blank", role = ElementRole.BUTTON, label = null, pkg = pkg, windowId = 7,
            bounds = Bounds(0, 300, 200, 400), actionable = true, displayId = display,
        )
        assertEquals(SensitivityReason.UNKNOWN, SensitivityRules.classify(tap(blank), screen(listOf(blank))))
    }

    // ---- the shape that must NOT ask the owner -------------------------------------------------------------

    @Test
    fun everySettingsHomeRowIsOrdinaryNavigation() {
        // The real Android 15/16 Settings home list, including the four entries a reviewer suspected. All of them
        // open a sub-page; none of them changes a password, pays, or enters a code. If one of these starts asking the
        // owner, the settings page becomes unusable — which is what happened on 5560.
        val labels = listOf(
            "Network & internet", "Connected devices", "Apps", "Notifications",
            "Battery", "Storage", "Sound & vibration", "Display",
            "Safety & emergency", "Security & privacy", "Passwords & accounts", "System",
            "About phone", "Google",
        )
        val elements = labels.mapIndexed { i, label -> row(i, label) } + container()
        val observation = screen(elements)

        labels.forEachIndexed { i, label ->
            assertEquals(
                SensitivityReason.NONE,
                SensitivityRules.classify(tap(elements[i]), observation),
                "\"$label\" is a navigation entry, not a sensitive action",
            )
        }
    }

    @Test
    fun aRowInsideAScrollContainerIsNotSensitiveByOverlap() {
        // The overlap rule exists for a small control drawn over a sensitive one. A list's rows all intersect the
        // list itself, and the list intersects all of them: if that counted, *every* row of every list would need the
        // owner. This pins the negative.
        val wifi = row(0, "Wi-Fi")
        val observation = screen(listOf(container(), wifi, row(1, "Bluetooth")))

        assertEquals(SensitivityReason.NONE, SensitivityRules.classify(tap(wifi), observation))
    }

    // ---- the shapes that MUST ask, unchanged ---------------------------------------------------------------

    @Test
    fun resettingTheNetworkSettingsStillAsks() {
        // A settings sub-page action that actually destroys configuration. The word tables must keep catching this;
        // making navigation safe must not make "Reset Wi-Fi, mobile & Bluetooth" free.
        val reset = row(0, "Reset Wi-Fi, mobile & Bluetooth")
        val observation = screen(listOf(reset, container()))

        assertEquals(SensitivityReason.TERM, SensitivityRules.classify(tap(reset), observation))
    }

    @Test
    fun erasingAllDataStillAsks() {
        val erase = row(0, "Erase all data (factory reset)")
        val observation = screen(listOf(erase, container()))

        assertEquals(SensitivityReason.TERM, SensitivityRules.classify(tap(erase), observation))
    }

    @Test
    fun removingAnAccountStillAsks() {
        val remove = row(0, "Remove account")
        val observation = screen(listOf(remove, container()))

        assertEquals(SensitivityReason.TERM, SensitivityRules.classify(tap(remove), observation))
    }

    @Test
    fun aCredentialFieldIsStillRefusedOutright() {
        // The strongest rule in the file: a password field is refused, not approved. Nothing about the navigation
        // fix may touch it.
        val field = Element(
            "pw", ElementRole.EDIT_TEXT, null, pkg = pkg, windowId = 7, bounds = Bounds(0, 0, 500, 100),
            actionable = true, displayId = display, sensitiveField = true,
        )
        val observation = screen(listOf(field))
        val request = ActionRequest(
            actionId = "a", toolCallId = "c", observationGeneration = 1,
            target = ActionTarget("pw", pkg, 7, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null, null, display),
            params = ActionParams.SetText("hunter2"), deadline = Long.MAX_VALUE,
        )

        assertEquals(SensitivityReason.SENSITIVE_FIELD, SensitivityRules.classify(request, observation))
    }

    @Test
    fun aButtonDrawnOverASensitiveOneIsStillSensitive() {
        // The overlap rule's real purpose: an unlabelled control whose bounds intersect a sensitive control.
        val sensitive = Element(
            "pay", ElementRole.BUTTON, "立即支付", pkg = pkg, windowId = 7,
            bounds = Bounds(0, 0, 400, 100), actionable = true, displayId = display,
        )
        val floating = Element(
            "x", ElementRole.BUTTON, "OK", pkg = pkg, windowId = 7,
            bounds = Bounds(300, 20, 380, 80), actionable = true, displayId = display,
        )
        val observation = screen(listOf(sensitive, floating))

        assertEquals(SensitivityReason.OVERLAP, SensitivityRules.classify(tap(floating), observation))
    }

    @Test
    fun anUnlabelledControlIsStillUnknown() {
        // A clickable with no readable semantics could be anything, so it still needs the owner. This is why the
        // "needs you" card exists at all — it must keep working for the case it was built for.
        val blank = Element(
            "b", ElementRole.BUTTON, null, pkg = pkg, windowId = 7,
            bounds = Bounds(0, 0, 400, 100), actionable = true, displayId = display,
        )

        assertEquals(SensitivityReason.UNKNOWN, SensitivityRules.classify(tap(blank), screen(listOf(blank))))
    }
}
