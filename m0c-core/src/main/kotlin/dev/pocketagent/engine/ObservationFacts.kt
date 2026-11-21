package dev.pocketagent.engine

import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType

/**
 * Reads approval/verification facts out of an [Observation]. The conversation
 * title is app-specific ([recipientRef]); "first TextView" is never used.
 */
object ObservationFacts {
    fun foregroundWindow(observation: Observation): Window? =
        observation.windows.lastOrNull {
            it.type == WindowType.APPLICATION && !it.ownedByUs
        }

    fun foregroundPackage(observation: Observation): String? =
        foregroundWindow(observation)?.pkg

    fun recipient(observation: Observation, pkg: String, recipientRef: String?): String? {
        if (recipientRef.isNullOrBlank()) return null
        return observation.elements.firstOrNull {
            it.pkg == pkg &&
                it.ref == recipientRef &&
                it.visible &&
                it.role == ElementRole.TEXT &&
                !it.sensitive
        }?.label
    }

    fun body(observation: Observation, pkg: String): String? =
        inputElement(observation, pkg)?.value

    fun inputElement(observation: Observation, pkg: String): Element? =
        observation.elements.firstOrNull {
            it.pkg == pkg && it.role == ElementRole.EDIT_TEXT && it.visible
        }

    fun effect(observation: Observation, pkg: String, recipientRef: String?): EffectDigest? {
        val recipient = recipient(observation, pkg, recipientRef) ?: return null
        val body = body(observation, pkg) ?: return null
        return EffectDigests.compute(recipient, body)
    }

    /** Number of visible text bubbles carrying [body] in the target conversation. */
    fun bubbleCount(observation: Observation, pkg: String, body: String): Int =
        observation.elements.count {
            it.pkg == pkg &&
                it.role == ElementRole.TEXT &&
                it.visible &&
                !it.sensitive &&
                it.label == body
        }

    fun observedTarget(request: dev.pocketagent.contracts.ActionRequest, observation: Observation): Element? {
        return when (val params = request.params) {
            // A hold resolves the element under it the same way a tap does: it is a coordinate gesture at the
            // element's centre, so the element it acted on is the element at that point.
            dev.pocketagent.contracts.ActionParams.Tap,
            dev.pocketagent.contracts.ActionParams.LongPress,
            -> elementsMatching(request, observation)
            is dev.pocketagent.contracts.ActionParams.TapAt -> observation.elements
                .lastOrNull {
                    // S3: bounds are only meaningful within their own display. Without this, a tap at (x, y) on
                    // display 0 could resolve to whatever happened to sit at the same coordinates on display 4.
                    it.displayId == request.target.displayId &&
                        it.visible &&
                        params.x >= it.bounds.left && params.x < it.bounds.right &&
                        params.y >= it.bounds.top && params.y < it.bounds.bottom
                }

            else -> elementsMatching(request, observation)
        }
    }

    private fun elementsMatching(
        request: dev.pocketagent.contracts.ActionRequest,
        observation: Observation,
    ): Element? = observation.elements.firstOrNull {
        // S3: `ref` is unique only within a display, so it must match the one the request names.
        it.displayId == request.target.displayId &&
            it.visible &&
            it.ref == request.target.ref &&
            it.pkg == request.target.pkg &&
            (request.target.windowId <= 0 || it.windowId == request.target.windowId)
    }
}
