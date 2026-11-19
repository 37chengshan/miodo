package dev.pocketagent.m0c

import dev.pocketagent.engine.OwnUiDisplay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * VD-MC-WIRE-FIX2: our own UI never starts on a task's display.
 *
 * The rule is one value, and having it in the pure module is what makes it assertable: if a call site could
 * choose the display, the very bug this exists for would come back the first time someone passed "the task's".
 */
class OwnUiDisplayTest {

    @Test
    fun theOwnerDisplayIsZeroAndThereIsNoOtherAnswer() {
        assertEquals(0, OwnUiDisplay.OWNER)
        assertEquals(OwnUiDisplay.OWNER, OwnUiDisplay.forOwnUi())
    }

    @Test
    fun ownUiIsDecidedByPackage() {
        assertTrue(OwnUiDisplay.isOwnUi("dev.pocketagent.appui.proto", "dev.pocketagent.appui.proto"))
        assertFalse(OwnUiDisplay.isOwnUi("com.android.settings", "dev.pocketagent.appui.proto"))
        assertFalse(OwnUiDisplay.isOwnUi(null, "dev.pocketagent.appui.proto"), "an unknown package is not ours")
    }
}
