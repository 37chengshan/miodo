package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.display.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatComposerBoxTest {
    @Test fun emptyEditorsInLightAndDarkThemesAreFoundAboveTheKeyboard() {
        for ((background, editor) in listOf(0xffededed.toInt() to 0xffffffff.toInt(), 0xff181818.toInt() to 0xff303030.toInt())) {
            val result = WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { x, y ->
                when {
                    x in 160..870 && y in 1650..1760 -> editor
                    y >= 1900 -> editor // Keyboard cannot become the app's empty composer.
                    else -> background
                }
            }
            assertNotNull(result)
            assertTrue(result!!.top in 1648..1654)
            assertTrue(result.bottom <= 1764)
        }
    }

    @Test fun aFlatPageOrAMessageBubbleAwayFromTheComposerDoesNotInventAnEditor() {
        assertNull(WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { _, _ -> 0xffededed.toInt() })
        assertNull(WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { x, y ->
            if (x in 160..870 && y in 1300..1420) 0xffffffff.toInt() else 0xffededed.toInt()
        })
        assertNull(WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { x, y ->
            if (x in 160..870 && y in 1650..1760) 0xff07c160.toInt() else 0xffededed.toInt()
        })
    }

    @Test fun aBlankPixelEditorIsAddressableAndTheStatusClockIsNotTheRecipient() {
        val window = Window("com.tencent.mm", WindowType.APPLICATION, windowId = 10)
        val raw = Observation("r", 1, 1, 1, windows = listOf(window), elements = emptyList())
        val page = OcrObservation.from(raw, window, listOf(
            OcrLine("12:34", listOf(20, 30, 150, 70)),
            OcrLine("Mom", listOf(300, 120, 700, 180)),
            OcrLine("old message", listOf(50, 600, 450, 680)),
            OcrLine("keyboard words", listOf(100, 2000, 800, 2100)),
        ), Bounds(160, 1650, 860, 1760), inferInputFromText = false)
        assertEquals("Mom", page.elements.single { it.ref == "ocr:title" }.label)
        assertEquals("", page.ocrInput!!.value)
        assertTrue(page.elements.any { it.ref == page.ocrInput!!.ref })
        assertTrue(page.ocrInput!!.bounds.bottom < 1800)
    }
}
