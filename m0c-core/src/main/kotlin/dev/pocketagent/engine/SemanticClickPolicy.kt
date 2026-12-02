package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ElementRole

/** Primitive used for one sensitive/non-sensitive tap. */
enum class TapPrimitive {
    SEMANTIC_CLICK,
    COORDINATE_TAP,
    NONE,
}

/** Bounds-independent identity checked at admission for a semantic click. */
data class SemanticIdentity(
    val pkg: String,
    val windowId: Int,
    val ref: String,
    val role: ElementRole,
    val label: String?,
    val enabled: Boolean,
    val clickable: Boolean,
    val onScreen: Boolean,
)

/**
 * K-style policy for sensitive taps. Sensitive element taps must use exactly one
 * AccessibilityNodeInfo.ACTION_CLICK; a sensitive point tap has no validated
 * node and is rejected rather than falling back to a coordinate gesture.
 */
object SemanticClickPolicy {
    fun primitiveFor(
        sensitive: Boolean,
        params: ActionParams,
        approvedPixelSend: Boolean = false,
        unlabeledTapAllowed: Boolean = false,
    ): TapPrimitive = when {
        !sensitive && (params is ActionParams.Tap || params is ActionParams.TapAt) -> TapPrimitive.COORDINATE_TAP
        sensitive && params is ActionParams.Tap -> TapPrimitive.SEMANTIC_CLICK
        sensitive && params is ActionParams.TapAt && (approvedPixelSend || unlabeledTapAllowed) -> TapPrimitive.COORDINATE_TAP
        sensitive && params is ActionParams.TapAt -> TapPrimitive.NONE
        else -> TapPrimitive.NONE
    }

    fun matches(expected: SemanticIdentity, actual: SemanticIdentity): Boolean =
        expected.pkg == actual.pkg &&
            expected.windowId == actual.windowId &&
            expected.ref == actual.ref &&
            expected.role == actual.role &&
            expected.label == actual.label &&
            actual.enabled &&
            actual.clickable &&
            actual.onScreen

    /** A false performAction means the primitive outcome is unknown, never a retry. */
    fun resultFor(performed: Boolean): ActionStatus =
        if (performed) ActionStatus.COMPLETED else ActionStatus.UNKNOWN
}
