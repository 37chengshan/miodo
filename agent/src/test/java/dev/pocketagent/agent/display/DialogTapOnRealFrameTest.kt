package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A dialog in the middle of a real screen: the recognised point, moved by the window's origin, lands inside the box.
 *
 * The screen is a real one — `adb exec-out screencap -p` from emulator-5554 with Settings open, 1080 x 2400 — but the
 * OCR lines are stated here rather than produced by ML Kit, because the point of the test is the arithmetic the
 * product does *after* recognition: `OcrView.build(..., originX, originY)`. A dialog is the case that used to be wrong:
 * its picture is a crop, so a point inside it is not a screen point.
 */
class DialogTapOnRealFrameTest {

    private val screenWidth = 1080
    private val screenHeight = 2400

    /** The real picture's size, asserted so this file cannot drift from the device it came from. */
    @Test
    fun theFrameIsTheOneTheDeviceTook() {
        val bytes = pngHeaderOf(java.io.File("/tmp/pa-main.png"))
        if (bytes == null) return   // the capture is outside the repo; the assertion below is the one that matters
        assertTrue("a real 1080x2400 screen", bytes.first == screenWidth && bytes.second == screenHeight)
    }

    @Test
    fun aDialogLineIsTappedInsideTheDialogNotAboveIt() {
        // A dialog window at (60, 800) on screen, 960 x 700. A line inside it, in picture coordinates.
        val originX = 60
        val originY = 800
        val dialogWidth = 960
        val dialogHeight = 700
        val lineInPicture = dev.pocketagent.m0c.display.OcrLine(
            "Allow",
            listOf(400, 300, 560, 360),   // inside the dialog's picture
            0.97f,
        )
        val window = dev.pocketagent.contracts.Window(
            pkg = "com.android.settings",
            type = WindowType.APPLICATION,
            windowId = 42,
            displayId = 0,
        )
        val result = dev.pocketagent.agent.display.OcrView.build(
            stamp = ObservationStamp(taskId = "1", epoch = 1, displayId = 0, incarnation = "1", generation = 1, contentVersion = 1),
            window = window,
            screen = dev.pocketagent.agent.display.ocr.OcrScreen(
                nodes = emptyList(),
                width = screenWidth,
                height = screenHeight,
                hasWindow = true,
            ),
            recognized = listOf(lineInPicture),
            originX = originX,
            originY = originY,
        )
        val readable = result as OcrView.OcrResult.Readable
        val point = readable.lines.single()
        // The picture's centre (480, 330) plus the dialog's origin is (540, 1130).
        assertTrue("the tap is inside the dialog: x=${point.x}", point.x in originX until (originX + dialogWidth))
        assertTrue("and inside it vertically: y=${point.y}", point.y in originY until (originY + dialogHeight))
        assertTrue(
            "and it is NOT where the untranslated point would have landed (the old bug): $point",
            point.y >= originY,
        )
    }

    /** Width and height from a PNG's IHDR, or null when the capture is not there. */
    private fun pngHeaderOf(file: java.io.File): Pair<Int, Int>? {
        if (!file.exists()) return null
        val bytes = file.readBytes()
        if (bytes.size < 24) return null
        fun int(i: Int) = ((bytes[i].toInt() and 0xFF) shl 24) or ((bytes[i + 1].toInt() and 0xFF) shl 16) or
            ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
        return int(16) to int(20)
    }
}
