package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.ui.DarkColors
import dev.pocketagent.appui.ui.LightColors
import dev.pocketagent.appui.ui.LocalAppColors
import dev.pocketagent.appui.ui.MainScreen

/** Prototype host. `--es step N` advances the scripted flow N times (screenshots); gallery button does the same by hand. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val steps = intent.getStringExtra("step")?.toIntOrNull() ?: 0
        val gallery = intent.getBooleanExtra("gallery", true)
        setContent {
            val lang = resources.configuration.locales[0].language
            val session = remember { FakeSession(dev.pocketagent.appui.proto.Script.forLanguage(lang)).also { s -> repeat(steps) { s.next() } } }
            CompositionLocalProvider(LocalAppColors provides if (isSystemInDarkTheme()) DarkColors else LightColors) {
                MainScreen(session, onGalleryNext = if (gallery) ({ session.next() }) else null)
            }
        }
    }
}
