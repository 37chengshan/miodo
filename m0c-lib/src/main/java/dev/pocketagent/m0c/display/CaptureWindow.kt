package dev.pocketagent.m0c.display

/**
 * Where one screenshot's pixels sit on the screen.
 *
 * VD-1124 E1. The old capture took the whole display, so an OCR line's pixel centre *was* a screen coordinate and
 * nothing had to be translated. The new capture asks for **one window** (`takeScreenshotOfWindow`), which is the only
 * way to leave our own overlay and the approval card out of the picture without hiding the ball and making it blink.
 * A window is not always the whole screen — a dialog sits in the middle — so a recognised point must be moved by the
 * window's origin before it can be tapped.
 */
data class CapturedFrame(
    /** The PNG of the window, cropped by the platform to the window's bounds. */
    val png: ByteArray,
    /** The window's top-left in screen pixels; (0, 0) for a full-screen capture. */
    val originX: Int,
    val originY: Int,
    /** The window id the picture came from, so a caller can prove it asked about the window it meant. */
    val windowId: Int,
) {
    /** A point inside the picture, in screen pixels. */
    fun toScreenX(x: Int): Int = x + originX
    fun toScreenY(y: Int): Int = y + originY
}

/**
 * The window a capture should ask for, and the check that it is still that window.
 *
 * Split from the service so the choice is a unit test rather than an emulator run: the rule is "the topmost
 * APPLICATION window of a package this run may act on", and it is re-checked against the live window list immediately
 * before the screenshot, because a window can close or change owner between the observation and the capture.
 */
object CaptureWindow {

    /** One candidate, in the shape both the observation and the accessibility window list can produce. */
    data class Candidate(
        val windowId: Int,
        val pkg: String?,
        val isApplication: Boolean,
        /** Order in the list: later is higher. Both sources print bottom-to-top for windows. */
        val index: Int,
        /** The window's top-left in screen pixels, or -1 when the platform would not say. */
        val left: Int = -1,
        val top: Int = -1,
    ) {
        /** Whether this candidate carries the bounds a cropped picture needs. */
        val hasOrigin: Boolean get() = left >= 0 && top >= 0
    }

    /** Why there is no window to capture, when there is not. */
    enum class Refusal {
        /** No application window of an allowed package is on screen. */
        NO_TARGET_WINDOW,

        /** The window that was chosen is gone or now belongs to someone else. */
        WINDOW_CHANGED,

        /** The owner's approval card covers the target, so its page is not what would be read. */
        BLOCKED_BY_CARD,
    }

    /**
     * Picks the window to photograph.
     *
     * Deliberately the *same* rule the tree view uses (last application window whose package the run may act on), so
     * the picture and the tree describe the same window. A window whose package is null cannot be attributed and is
     * skipped rather than guessed at.
     */
    fun choose(candidates: List<Candidate>, allowed: Set<String>): Candidate? =
        candidates
            .filter { it.isApplication && it.pkg != null && it.pkg in allowed }
            .maxByOrNull { it.index }

    /**
     * Re-checks [chosen] against a fresh list, immediately before the shot.
     *
     * Returns null when it is still the right window, or the reason the capture must not happen.
     */
    fun verify(
        chosen: Candidate,
        fresh: List<Candidate>,
        allowed: Set<String>,
        cardVisible: Boolean,
    ): Refusal? {
        if (cardVisible) return Refusal.BLOCKED_BY_CARD
        val again = choose(fresh, allowed) ?: return Refusal.WINDOW_CHANGED
        if (again.windowId != chosen.windowId) return Refusal.WINDOW_CHANGED
        if (again.pkg != chosen.pkg) return Refusal.WINDOW_CHANGED
        return null
    }
}
