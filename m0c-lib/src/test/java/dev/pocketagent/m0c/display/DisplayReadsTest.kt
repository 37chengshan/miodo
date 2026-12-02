package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b16: an empty read on a display the platform removed must not wait; an empty read on a display that exists must.
 *
 * The two are one `if` apart in the backend, which is why the rule is a value here: the device run paid four
 * eight-second waits for the first, and the Wi-Fi cold-start bug (2.75 s to draw) is the second — they must never be
 * collapsed into one behaviour.
 */
class DisplayReadsTest {

    @Test
    fun aGoneDisplayAnswersAtOnce() {
        // No waiting helps: there is no display to draw on.
        assertEquals(
            DisplayReads.ReadAction.ReturnEmpty,
            DisplayReads.onEmptyCapture(displayExists = false, elapsedMs = 0, ceilingMs = 8_000),
        )
    }

    @Test
    fun aDisplayThatExistsKeepsWaitingUntilTheCeiling() {
        // The cold-start rule, unchanged: a window that has not been drawn yet is worth waiting for.
        assertEquals(
            DisplayReads.ReadAction.KeepWaiting,
            DisplayReads.onEmptyCapture(displayExists = true, elapsedMs = 0, ceilingMs = 8_000),
        )
        assertEquals(
            DisplayReads.ReadAction.KeepWaiting,
            DisplayReads.onEmptyCapture(displayExists = true, elapsedMs = 7_999, ceilingMs = 8_000),
        )
        assertEquals(
            "and it still ends at the ceiling",
            DisplayReads.ReadAction.ReturnEmpty,
            DisplayReads.onEmptyCapture(displayExists = true, elapsedMs = 8_000, ceilingMs = 8_000),
        )
    }

    @Test
    fun aWindowWithoutARootAnswersAtOnceEvenOnALiveDisplay() {
        // The window is there; the platform withheld its content. Another read cannot hand it a root, so this is
        // the same "waiting cannot help" case as a gone display — the backend must carry the cause, not sleep.
        assertEquals(
            DisplayReads.ReadAction.ReturnEmpty,
            DisplayReads.onEmptyCapture(
                displayExists = true,
                elapsedMs = 0,
                ceilingMs = 8_000,
                rootMissing = true,
            ),
        )
    }

    @Test
    fun theGoneLineIsLoggedOncePerDisplay() {
        assertTrue(DisplayReads.shouldLogGone(alreadyLogged = false, displayExists = false))
        assertFalse("not once per read", DisplayReads.shouldLogGone(alreadyLogged = true, displayExists = false))
        assertFalse("and not about a display that is there", DisplayReads.shouldLogGone(alreadyLogged = false, displayExists = true))
    }

    @Test
    fun weChatEmptyTreeWindowShortCircuitsFastAndKnownWindowEvenFaster() {
        val weChat = "com.tencent.mm"
        assertEquals(
            DisplayReads.EMPTY_TREE_FIRST_WAIT_MS,
            DisplayReads.emptyTreeCeilingMs(weChat, knownEmptyWindow = false, fullCeilingMs = 8_000L),
        )
        assertEquals(
            DisplayReads.EMPTY_TREE_KNOWN_WAIT_MS,
            DisplayReads.emptyTreeCeilingMs(weChat, knownEmptyWindow = true, fullCeilingMs = 8_000L),
        )
        assertTrue(
            "first empty-tree wait must be <= 1s so OCR takes over rapidly",
            DisplayReads.EMPTY_TREE_FIRST_WAIT_MS <= 1_000L,
        )
        assertTrue(
            "known empty-tree package (e.g. WeChat on VD) must short-circuit <= 150ms",
            DisplayReads.EMPTY_TREE_KNOWN_WAIT_MS <= 150L,
        )
        assertEquals(
            "never exceeds caller ceiling",
            50L,
            DisplayReads.emptyTreeCeilingMs(weChat, knownEmptyWindow = true, fullCeilingMs = 50L),
        )
    }

    @Test
    fun normalAppKeepsFullLayoutGraceEvenIfTheWindowWasEmptyBefore() {
        val settings = "com.android.settings"
        assertEquals(null, DisplayReads.emptyTreeCeilingMs(settings, knownEmptyWindow = false, fullCeilingMs = 8_000L))
        assertEquals(null, DisplayReads.emptyTreeCeilingMs(settings, knownEmptyWindow = true, fullCeilingMs = 8_000L))
    }
}
