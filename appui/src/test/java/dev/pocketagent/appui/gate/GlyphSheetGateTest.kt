package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.ui.Glyph
import dev.pocketagent.appui.ui.GlyphIcon
import dev.pocketagent.appui.ui.LucideIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every glyph the app draws, at the two sizes it uses most; shot: build/gate-shots/glyphs.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class GlyphSheetGateTest {
    @get:Rule val compose = createComposeRule()

    @Test fun everyGlyphBackedByLucideWithoutFallback() {
        assertEquals(
            "Every Glyph enum entry must map 1:1 to a Lucide upstream icon",
            Glyph.entries.toSet(),
            LucideIcons.upstreamNames.keys,
        )
        Glyph.entries.forEach { glyph ->
            val primitives = LucideIcons.primitives(glyph)
            assertTrue("Lucide icon for $glyph must contain drawable primitives", primitives.isNotEmpty())
        }
    }

    @Test fun sheet() {
        compose.setContent {
            Column(Modifier.background(Color.White).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph.entries.chunked(6).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { g ->
                            Column(Modifier.padding(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    GlyphIcon(g, Color(0xFF1C1C1E), size = 24.dp, weight = 2.dp)
                                    GlyphIcon(g, Color(0xFF8E8E93), size = 16.dp, weight = 1.6.dp)
                                }
                                BasicText(g.name, style = TextStyle(fontSize = 8.sp, color = Color.Gray))
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/glyphs.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
