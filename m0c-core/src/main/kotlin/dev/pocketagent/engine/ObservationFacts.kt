package dev.pocketagent.engine

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType

/**
 * Reads the facts the approval path needs out of an [Observation]. Kept separate
 * from both the contract and the engine so the mapping stays testable and no
 * platform type leaks in.
 */
object ObservationFacts {
    /**
     * Topmost application window that is not ours. Observations list windows
     * bottom-to-top.
     */
    fun foregroundWindow(observation: Observation): Window? =
        observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && !it.ownedByUs
        }

    fun foregroundPackage(observation: Observation): String? =
        foregroundWindow(observation)?.pkg

    /** The recipient line of a chat screen (the title TextView). */
    fun recipient(observation: Observation, pkg: String): String? =
        observation.elements.firstOrNull {
            it.pkg == pkg && it.role == ElementRole.TEXT && it.visible && !it.sensitive
        }?.label

    /** The editable message body of a chat screen. */
    fun body(observation: Observation, pkg: String): String? =
        inputElement(observation, pkg)?.value

    fun inputElement(observation: Observation, pkg: String): Element? =
        observation.elements.firstOrNull {
            it.pkg == pkg && it.role == ElementRole.EDIT_TEXT && it.visible
        }
}
