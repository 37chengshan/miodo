/*
 * The facts each self-check item observes, and nothing else.
 *
 * Kept as plain data so a fake can produce any phone in a JVM test, and so the device port has no judgement in it.
 * The rules that turn these values into Passed/Partial/Failed live in [SelfCheckJudge].
 */
package dev.pocketagent.selfcheck

/** Real device facts, read from public platform APIs. Never a serial number, account or user content. */
data class DeviceFacts(
    val manufacturer: String = "",
    val model: String = "",
    val androidRelease: String = "",
    val sdk: Int = 0,
    val abis: List<String> = emptyList(),
    val ramBytes: Long = 0,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    /** True when this ROM has a wireless-debugging switch, false when it does not, null when the read failed. */
    val wirelessDebugging: Boolean? = null,
    /** Whether the developer-options page can be opened; null when this build cannot say. */
    val developerOptionsPage: Boolean? = null,
    val appVersion: String = "",
) {
    /** The model with the manufacturer folded in once: "vivo X100", not "vivo vivo X100". */
    val modelName: String
        get() = if (model.startsWith(manufacturer, ignoreCase = true)) model.trim()
        else "$manufacturer $model".trim()

    val arm64: Boolean get() = abis.any { it == ARM64 }

    companion object {
        const val ARM64 = "arm64-v8a"

        /** Phone control needs Android 12 (Mika's own floor). */
        const val MIN_PHONE_SDK = 31

        /** Android 14 is the first release where a virtual display can own its focus. */
        const val OWN_FOCUS_SDK = 34
    }
}

/** Accessibility is three different states, not a boolean: "off" and "listed but not bound" have different fixes. */
enum class AccessibilityBinding { Off, EnabledNotBound, Bound }

data class PermissionFacts(
    val accessibility: AccessibilityBinding = AccessibilityBinding.Off,
    val notificationsAllowed: Boolean = false,
    /** True when unrestricted, false when restricted, null when the read failed. */
    val batteryUnrestricted: Boolean? = null,
)

/**
 * The shell's own answers.
 *
 * [noAdbPort] is distinct from every other "no shell": it is the specific state where the phone is paired and
 * wireless debugging is on, but no adbd port was found. Telling the owner "not paired" there sends them to redo a
 * pairing they already did.
 */
data class HelperFacts(
    val reachable: Boolean = false,
    val uid: Int? = null,
    val startedVia: String? = null,
    val medianRoundTripMs: Long? = null,
    val noAdbPort: Boolean = false,
    /** A machine-readable reason for the failed case, already safe to show. */
    val problem: String? = null,
)

data class DisplayFacts(
    val created: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    /** `FLAG_OWN_FOCUS`, null when the flag could not be read. */
    val ownFocus: Boolean? = null,
    /** `FLAG_TRUSTED`, null when the flag could not be read. */
    val trusted: Boolean? = null,
    val sdk: Int = 0,
    val problem: String? = null,
)

/** Where Settings ended up. The only unacceptable answer is [OpenedOnMain]. */
enum class SettingsPlace { OpenedOnDisplay, OpenedOnMain, InUseOnMain, NotLaunched, NoSettings, Unconfirmed }

data class AppLaunchFacts(
    val targetOnDisplay: Boolean = false,
    /** True when our own target was found on the owner's display instead of the virtual one. */
    val targetOnMain: Boolean = false,
    val settings: SettingsPlace = SettingsPlace.Unconfirmed,
    /** True when our target was brought back to the front after Settings. */
    val targetReopened: Boolean = false,
    val problem: String? = null,
)

data class ScreenReadingFacts(
    val elementCount: Int = 0,
    val missing: List<String> = emptyList(),
    val framePresent: Boolean = true,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val frameBlack: Boolean = false,
    /** A frame with almost no contrast: a uniformly white or empty picture. */
    val frameBlank: Boolean = false,
    /** The self-check page's known marker colour was found in the frame. */
    val frameHasMarker: Boolean = false,
    val problem: String? = null,
)

data class ActionFacts(
    val tapOk: Boolean = false,
    val longPressOk: Boolean = false,
    val typeLatinOk: Boolean = false,
    val typeCjkOk: Boolean = false,
    val scrollOk: Boolean = false,
    val backOk: Boolean = false,
    val backPresses: Int = 0,
    /** Presses that only dismissed the keyboard, which Android uses the first back press for. */
    val keyboardPressesIgnored: Int = 0,
    val problem: String? = null,
)

data class StaysAliveFacts(
    val durationMs: Long = 0,
    val framesSeen: Int = 0,
    /** The longest gap between two distinct frames, or null when fewer than two frames arrived. */
    val frameStallMs: Long? = null,
    val treeSeen: Int = 0,
    /** The longest gap with no tree change, or null when the tree was never read. */
    val treeStallMs: Long? = null,
    val problem: String? = null,
)

/** One minimal planner call's result. Never carries a key, a full URL or a response body. */
data class PlannerReachability(
    val ok: Boolean,
    /** The HTTP status when one arrived; null for a transport failure. */
    val httpStatus: Int? = null,
    val latencyMs: Long = 0,
    /** A short reason for a failed call, already safe to show. */
    val failure: String? = null,
)

data class ModelFacts(
    /** False when no planner has been chosen at all. */
    val configured: Boolean = false,
    val provider: String? = null,
    val model: String? = null,
    /** The endpoint's host only; never the full URL, query or credential. */
    val baseHost: String? = null,
    val expectedModel: String? = null,
    val reachability: PlannerReachability? = null,
    /** The reason the model cannot be resolved, when [configured] is false or the key is missing. */
    val problem: String? = null,
    /** False when this build has no planner probe wired; the item is then skipped, not failed. */
    val probeAvailable: Boolean = true,
)
