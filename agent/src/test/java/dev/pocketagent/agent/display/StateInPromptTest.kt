package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b20 items 3 and 5: the state reaches the model's line, and a switch flip counts as the screen having changed.
 *
 * The second half is the one that would be missed by reading the feature description: if the look signature still
 * only saw labels, flipping a switch would look like a screen that never moved, and the loop's own stall detector
 * would call a successful tap "nothing happened".
 */
class StateInPromptTest {

    private val pkg = "com.android.settings"
    private val display = 9

    private fun row(
        ref: String,
        label: String,
        checkable: Boolean = false,
        checked: Boolean? = null,
        selected: Boolean = false,
        enabled: Boolean = true,
        focused: Boolean = false,
        description: String? = null,
    ) = Element(
        ref = ref, role = ElementRole.CHECKBOX, label = label, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 100, 40), displayId = display,
        checkable = checkable, checked = checked, selected = selected, enabled = enabled,
        focused = focused, stateDescription = description,
    )

    private fun observation(vararg elements: Element) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1, displayId = display,
        incarnation = "lease", generation = 1, contentVersion = 1,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = elements.toList(),
    )

    // ---- 3: the line -----------------------------------------------------------------------------

    @Test
    fun aStateAppearsOnTheNodesLine() {
        val line = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(
            listOf(PlanningNode("n1-abc", ElementRole.CHECKBOX, "Wi-Fi", state = "on")),
        )
        assertTrue("the state is there: $line", line.contains("Wi-Fi (on)"))
    }

    @Test
    fun aNodeWithNoStateLooksExactlyAsBefore() {
        val line = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(
            listOf(PlanningNode("n1-abc", ElementRole.BUTTON, "Save")),
        )
        assertTrue("unchanged: $line", line.contains("Save"))
        assertFalse("and no empty parentheses: $line", "()" in line)
    }

    @Test
    fun thePromptExplainsTheWordsOnlyWhenThereAreSome() {
        val withState = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(
            listOf(PlanningNode("n1", ElementRole.CHECKBOX, "Wi-Fi", state = "on")),
        )
        assertTrue("the rules line is there", "parentheses" in withState)
        val without = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(
            listOf(PlanningNode("n1", ElementRole.BUTTON, "Save")),
        )
        assertFalse("and absent when nothing carries state", "parentheses" in without)
    }

    // ---- 5: the signature ------------------------------------------------------------------------

    @Test
    fun flippingASwitchChangesTheScreenSignature() {
        val off = observation(row("wifi", "Wi-Fi", checkable = true, checked = false))
        val on = observation(row("wifi", "Wi-Fi", checkable = true, checked = true))
        assertNotEquals(
            "a switch that flipped is a changed screen",
            dev.pocketagent.engine.ObservationFacts.screenSignature(off),
            dev.pocketagent.engine.ObservationFacts.screenSignature(on),
        )
    }

    @Test
    fun selectingAnotherTabChangesItToo() {
        assertNotEquals(
            dev.pocketagent.engine.ObservationFacts.screenSignature(
                observation(row("clock", "Clock", selected = true), row("alarm", "Alarm")),
            ),
            dev.pocketagent.engine.ObservationFacts.screenSignature(
                observation(row("clock", "Clock"), row("alarm", "Alarm", selected = true)),
            ),
        )
    }

    @Test
    fun aDisabledControlBecomingEnabledChangesIt() {
        assertNotEquals(
            dev.pocketagent.engine.ObservationFacts.screenSignature(observation(row("save", "Save", enabled = false))),
            dev.pocketagent.engine.ObservationFacts.screenSignature(observation(row("save", "Save", enabled = true))),
        )
    }

    @Test
    fun theSameScreenTwiceIsTheSameSignature() {
        // The control for the three above: the signature must not change just because a new read happened.
        val screen = observation(row("wifi", "Wi-Fi", checkable = true, checked = true))
        assertEquals(
            dev.pocketagent.engine.ObservationFacts.screenSignature(screen),
            dev.pocketagent.engine.ObservationFacts.screenSignature(screen.copy(generation = 99, capturedAt = 99)),
        )
    }

    @Test
    fun refsAreNotPartOfIt() {
        // Refs are re-minted per capture; putting them in the signature would make every read look like a change and
        // the stall detector would never fire.
        assertEquals(
            dev.pocketagent.engine.ObservationFacts.screenSignature(observation(row("a", "Row"))),
            dev.pocketagent.engine.ObservationFacts.screenSignature(observation(row("b", "Row"))),
        )
    }
}
