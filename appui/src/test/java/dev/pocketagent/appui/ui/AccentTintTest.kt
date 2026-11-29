package dev.pocketagent.appui.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** UIREVIEW3 R-5: the chosen accent reaches links and washes too, and the brand blue stays Poki's exact values. */
class AccentTintTest {
    @Test fun blueKeepsPokiValues() {
        for (dark in listOf(false, true)) {
            val base = Tint(dark)
            val t = base.withAccent(Accent.Blue)
            assertEquals(Color(if (dark) Accent.Blue.dark else Accent.Blue.light), t.blue)
            assertEquals(base.blueText, t.blueText)
            assertEquals(base.blueSoft, t.blueSoft)
            assertEquals(base.portrait, t.portrait)
        }
    }

    @Test fun otherHuesReachEveryBrandRole() {
        for (dark in listOf(false, true)) {
            val base = Tint(dark)
            val t = base.withAccent(Accent.Pink)
            val pink = Color(if (dark) Accent.Pink.dark else Accent.Pink.light)
            assertEquals(pink, t.blue)
            assertEquals(pink, t.blueText)
            assertNotEquals(base.blueSoft, t.blueSoft)
            assertEquals(t.blueSoft, t.portrait)
            assertEquals(base.amber, t.amber) // only the brand roles move
        }
    }
}
