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

    @Test fun darkLowContrastTypedDraftWithSendButtonAndImeTopClippingAreDetected() {
        // Low-contrast dark theme (#191919 bar vs #222222 composer) + typed dark text strokes + green Send button on right.
        val darkResult = WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 2800), imeTop = 1800) { x, y ->
            when {
                y >= 1900 && y <= 2020 && x in 150..900 -> 0xff282828.toInt() // IME decoy inside clipped keyboard region
                x in 720..1020 && y in 1650..1760 -> 0xff07c160.toInt() // green Send button
                x in 280..420 && y in 1680..1730 -> 0xffd0d0d0.toInt() // typed text strokes inside composer
                x in 160..700 && y in 1650..1760 -> 0xff222222.toInt() // low-contrast dark composer surface
                else -> 0xff191919.toInt()
            }
        }
        assertNotNull(darkResult)
        assertTrue(darkResult!!.top in 1648..1656)
        assertTrue(darkResult.bottom in 1756..1768)
        assertTrue(darkResult.bottom < 1800)
    }

    @Test fun inboundWhiteBubbleNearBottomAndNegativeAppTopAreHandledSafely() {
        // C8b: white inbound bubble near bottom without bottom bar padding must NOT be misclassified as composer.
        val bubbleTooHigh = WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { x, y ->
            if (x in 162..864 && y in 1583..1683) 0xffffffff.toInt() else 0xffededed.toInt()
        }
        assertNull(bubbleTooHigh)

        // White bubble flush at very bottom with 0px bottom bar below it must also be rejected.
        val flushBottomBubble = WeChatComposerBox.detect(1080, 2800, Bounds(0, 90, 1080, 1800)) { x, y ->
            if (x in 162..864 && y in 1680..1800) 0xffffffff.toInt() else 0xffededed.toInt()
        }
        assertNull(flushBottomBubble)

        // Minor 3: negative app.top must not trigger out-of-bounds pixel(x, negativeY).
        val negativeTopResult = WeChatComposerBox.detect(1080, 1800, Bounds(0, -40, 1080, 1800)) { x, y ->
            if (y < 0) throw IllegalArgumentException("negative y=$y")
            if (x in 160..870 && y in 1650..1760) 0xffffffff.toInt() else 0xffededed.toInt()
        }
        assertNotNull(negativeTopResult)

        // C8a: resolveImeTop ignores obs.imeKey (action key) and only uses INPUT_METHOD window bounds.
        val obsWithImeKeyOnly = Observation(
            taskId = "r", epoch = 1L, capturedAt = 1L, generation = 1L,
            windows = listOf(Window("com.tencent.mm", WindowType.APPLICATION, windowId = 10)),
            elements = emptyList(),
            imeKey = dev.pocketagent.contracts.Element(
                ref = "ime:send",
                role = dev.pocketagent.contracts.ElementRole.BUTTON,
                pkg = "com.google.android.inputmethod",
                windowId = 20,
                bounds = Bounds(900, 2400, 1060, 2560),
            ),
        )
        assertNull(ScreenObservationMedia.resolveImeTop(obsWithImeKeyOnly, Bounds(0, 90, 1080, 2800), originY = 0, sy = 1.0))

        val obsWithImeWindow = obsWithImeKeyOnly.copy(
            windows = listOf(
                Window("com.tencent.mm", WindowType.APPLICATION, windowId = 10),
                Window("com.google.android.inputmethod", WindowType.INPUT_METHOD, windowId = 20, bounds = Bounds(0, 1800, 1080, 2800)),
            ),
        )
        assertEquals(900, ScreenObservationMedia.resolveImeTop(obsWithImeWindow, Bounds(0, 90, 1080, 2800), originY = 0, sy = 0.5))
    }
}
