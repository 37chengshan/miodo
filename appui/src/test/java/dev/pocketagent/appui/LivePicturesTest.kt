package dev.pocketagent.appui

import android.graphics.Bitmap
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.ScreenActual
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LivePicturesTest {
    private fun frame(display: Int) = LiveFrame(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888), 1L, display)

    @Test fun aPictureOfTheOwnersOwnScreenIsNeverShownOnIt() {
        assertNull(livePictures(frame(0), null, ScreenActual.Virtual).first)
        assertNull(livePictures(frame(19), null, ScreenActual.Main).first)
    }

    @Test fun theTasksOwnScreenIsShownAlsoBeforeTheStatusCatchesUp() {
        val f = frame(19)
        assertEquals(f, livePictures(f, null, ScreenActual.Virtual).first)
        assertEquals(f, livePictures(f, null, ScreenActual.None).first)
    }
}
