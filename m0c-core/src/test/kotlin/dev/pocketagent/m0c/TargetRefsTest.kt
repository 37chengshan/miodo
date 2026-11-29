package dev.pocketagent.m0c

import dev.pocketagent.engine.TargetRefs
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The ref shapes Android actually produces, pinned because the wrong answer is a silent `node_missing`.
 *
 * Android 17's Messages advertises `ContactSearchField` (a bare Compose id) while Settings advertises
 * `com.android.settings:id/title`. `findAccessibilityNodeInfosByViewId` only accepts the qualified form.
 */
class TargetRefsTest {

    @Test
    fun aQualifiedPlatformIdIsUsableByTheFinder() {
        assertTrue(TargetRefs.usableAsViewId("com.android.settings:id/wifi_switch"))
        assertTrue(TargetRefs.usableAsViewId("android:id/title"))
    }

    @Test
    fun aBareComposeIdIsNot() {
        assertFalse(TargetRefs.usableAsViewId("ContactSearchField"))
        assertFalse(TargetRefs.usableAsViewId("Start chat"))
    }

    @Test
    fun aPositionalPathIsNot() {
        assertFalse(TargetRefs.usableAsViewId("path:62:0.0.1.0"))
        assertFalse(TargetRefs.isPath("ContactSearchField"))
        assertTrue(TargetRefs.isPath("path:62:0.0.1.0"))
    }

    @Test
    fun anEmptyRefIsNot() {
        assertFalse(TargetRefs.usableAsViewId(""))
    }
}
