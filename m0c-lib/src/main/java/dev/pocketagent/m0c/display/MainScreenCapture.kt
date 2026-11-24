package dev.pocketagent.m0c.display

/**
 * Which capture route a display gets, and whether a picture of it may be taken at all.
 *
 * VD-1124 F4. Two facts decide everything here, and both are structural rather than policy:
 *  - **display 0 has no lease.** The helper is a virtual-display process; asking it for the owner's screen answered
 *    `no_task_device` on the device, which is why a main-screen run had no picture at all.
 *  - **only the accessibility service may screenshot display 0**, and it can screenshot a leased display too — that
 *    is the `§4` fallback for a helper whose still never appears.
 *
 * The ball is ours: a picture that includes it would be read as part of the page. Hiding it is possible unless the
 * card in Review is up, and that card is the owner's question — so a visible Review means no picture, never a
 * picture with our question in it.
 */
object MainScreenCapture {

    /** [mainDisplayId] is passed in so a phone whose owner display is not 0 still answers correctly. */
    fun isAccessibilityScreenshot(displayId: Int, mainDisplayId: Int): Boolean = displayId == mainDisplayId

    /**
     * The routes a capture tries, cheapest first.
     *
     * `leased = false` is the owner's screen: the helper has no display to offer, so the screenshot is the only one.
     */
    fun attempts(leased: Boolean): List<String> = if (leased) {
        listOf("helper_still", "helper_recapture", "accessibility_screenshot")
    } else {
        listOf("accessibility_screenshot")
    }

    /**
     * Whether the accessibility screenshot may be taken.
     *
     * [canHideBall] is false when there is no ball to hide *and* when it cannot step aside (the Review card); the
     * caller distinguishes the two by asking whether a card is up.
     */
    fun mayCaptureScreenshot(showsReviewCard: Boolean, canHideBall: Boolean): Boolean =
        !showsReviewCard
}
