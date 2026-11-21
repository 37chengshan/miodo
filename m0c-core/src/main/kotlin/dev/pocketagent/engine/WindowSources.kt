package dev.pocketagent.engine

/** Which source an observation's windows came from. Reported so a log line can say **why** it read nothing. */
enum class WindowSource(val wire: String) {
    /** `AccessibilityService.windows` — the display the service is interacting with. */
    DIRECT("windows"),

    /** `windowsOnAllDisplays[displayId]` — pushed by the platform, survives a reconnect. */
    PER_DISPLAY("windowsOnAllDisplays"),

    /** The active window's own root, matched back to a window info; the owner's screen only. */
    ACTIVE_ROOT("rootInActiveWindow"),

    /** Nothing had anything: there is no screen to read. */
    NONE("none"),
}

/**
 * The order the three sources are tried in.
 *
 * A pure function so the order is a test rather than a comment inside an Android class: the device bug was
 * exactly that only the *first* source existed, and it answers `emptyList()` in states that are indistinguishable
 * from "no screen".
 */
object WindowSources {
    /**
     * [mainDisplay]: `windows` and the active root both describe the owner's own screen. Asked about a hidden display
     * they answer with the *owner's* windows, which the capture then drops one by one (our own app, system bars) —
     * the vivo run of 11-21 read 0 elements from a hidden display with Settings on it for exactly this reason.
     */
    fun pick(mainDisplay: Boolean, direct: Int, perDisplay: Int, activeRootMatched: Boolean): WindowSource = when {
        !mainDisplay -> if (perDisplay > 0) WindowSource.PER_DISPLAY else WindowSource.NONE
        direct > 0 -> WindowSource.DIRECT
        perDisplay > 0 -> WindowSource.PER_DISPLAY
        activeRootMatched -> WindowSource.ACTIVE_ROOT
        else -> WindowSource.NONE
    }
}
