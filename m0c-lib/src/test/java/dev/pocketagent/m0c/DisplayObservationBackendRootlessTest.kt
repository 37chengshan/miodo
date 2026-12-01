package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayObservationBackendRootlessTest {

    @Test
    fun `rootless window with valid bounds and package clears treeProblem to allow OCR`() {
        val rootless = listOf(
            CapturedWindow(
                pkg = "com.tencent.mm",
                activity = null,
                windowId = 42,
                layer = 1,
                active = true,
                focused = true,
                rootLeft = 0,
                rootTop = 0,
                rootRight = 1080,
                rootBottom = 2400,
                elements = emptyList(),
                displayId = 2,
            ),
        )
        val ime = listOf(
            Window(
                pkg = "com.google.android.inputmethod.latin",
                type = WindowType.INPUT_METHOD,
                ownedByUs = false,
                windowId = 99,
                displayId = 2,
                bounds = Bounds(0, 1500, 1080, 2400),
            ),
        )

        val obs = RootlessObservation.build(
            taskId = "task-rootless",
            epoch = 3L,
            capturedAt = 1_700_000_000_000L,
            generation = 1L,
            contentVersion = 5L,
            incarnation = "inc-1",
            displayId = 2,
            rootlessApps = rootless,
            imeWindows = ime,
        )

        assertNotNull(obs)
        obs!!
        assertNull(obs.treeProblem)
        assertTrue(obs.elements.isEmpty())
        assertFalse(obs.blockedApp)
        assertEquals(2, obs.windows.size)
        assertEquals(Bounds(0, 0, 1080, 2400), obs.windows[0].bounds)
        assertEquals(WindowType.INPUT_METHOD, obs.windows[1].type)
        assertEquals(Bounds(0, 1500, 1080, 2400), obs.windows[1].bounds)
        // Upper target above IME is not occluded when IME bounds are properly attached.
        assertFalse(
            ObservationFacts.isTargetWindowOccluded(
                obs,
                targetPkg = "com.tencent.mm",
                targetWindowId = 42,
                targetBounds = Bounds(100, 200, 900, 400),
            ),
        )
        // Lower target overlapping IME bounds is occluded.
        assertTrue(
            ObservationFacts.isTargetWindowOccluded(
                obs,
                targetPkg = "com.tencent.mm",
                targetWindowId = 42,
                targetBounds = Bounds(100, 1700, 900, 1900),
            ),
        )
    }

    @Test
    fun `rootless observation fails closed on empty bounds or cross-display mismatch`() {
        val emptyRect = listOf(
            CapturedWindow(
                pkg = "com.example.app",
                windowId = 7,
                layer = 1,
                active = true,
                focused = true,
                rootLeft = 100,
                rootTop = 100,
                rootRight = 100,
                rootBottom = 500,
                elements = emptyList(),
                displayId = 2,
            ),
        )
        assertNull(
            RootlessObservation.build(
                taskId = "t",
                epoch = 1L,
                capturedAt = 1L,
                generation = 1L,
                contentVersion = 1L,
                incarnation = "inc",
                displayId = 2,
                rootlessApps = emptyRect,
            ),
        )

        val wrongDisplay = listOf(
            CapturedWindow(
                pkg = "com.example.app",
                windowId = 8,
                layer = 1,
                active = true,
                focused = true,
                rootLeft = 0,
                rootTop = 0,
                rootRight = 500,
                rootBottom = 500,
                elements = emptyList(),
                displayId = 0,
            ),
        )
        assertNull(
            RootlessObservation.build(
                taskId = "t",
                epoch = 1L,
                capturedAt = 1L,
                generation = 1L,
                contentVersion = 1L,
                incarnation = "inc",
                displayId = 2,
                rootlessApps = wrongDisplay,
            ),
        )
    }
}
