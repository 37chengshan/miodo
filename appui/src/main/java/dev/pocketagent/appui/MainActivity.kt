package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import dev.pocketagent.appui.glass.GlassPalette
import dev.pocketagent.appui.glass.LocalGlassPalette
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.proto.Script
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.rememberNames
import dev.pocketagent.appui.ui.Tint

/** Prototype host. `--es step N` advances the scripted flow N times (screenshots); the gallery link does the same by hand. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val steps = intent.getStringExtra("step")?.toIntOrNull() ?: 0
        val gallery = intent.getBooleanExtra("gallery", true)
        val draft = intent.getStringExtra("draft").orEmpty()
        setContent {
            val lang = resources.configuration.locales[0].language
            val session = remember { FakeSession(Script.forLanguage(lang)).also { s -> repeat(steps) { s.next() } } }
            val dark = isSystemInDarkTheme()
            val t = Tint(dark)
            val names = rememberNames()
            CompositionLocalProvider(
                LocalTint provides t,
                LocalNames provides names,
                LocalGlassPalette provides GlassPalette(isDark = dark, card = t.card, ink = t.label, canvasGrouped = t.page, accent = t.blue, highlight = t.amber, tint = t.blueSoft),
            ) {
                ChatPage(session, lang, onGalleryNext = if (gallery) ({ session.next() }) else null, initialDraft = draft)
            }
        }
    }
}
