package dev.pocketagent.appui.gate

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.After
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Every clickable must be at least 48dp × 48dp to the finger (Android minimum; AUDIT C5).
 * Ratchet: src/test/resources/gate/touch-targets.txt lists the violations we already know. A NEW violation fails;
 * a listed one that got fixed also fails until it is removed from the list, so the list only ever shrinks.
 * Delete the file to re-record it (the run then fails once, saying so).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class TouchTargetGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private val screens: List<Pair<String, Array<Pair<String, Any>>>> = listOf(
        "home" to arrayOf("skipWelcome" to true),
        "chat" to arrayOf("skipWelcome" to true, "step" to 6),
        // Not "drawer": the chat behind it is scaled to 0.94 under a scrim, so its targets read 45dp but cannot be hit.
        "settings" to arrayOf("skipWelcome" to true, "page" to "settings"),
        "model" to arrayOf("skipWelcome" to true, "page" to "model"),
        "welcome" to arrayOf(),
    )

    @Test fun touchTargetsAtLeast48dp() {
        val found = sortedSetOf<String>()
        for ((name, extras) in screens) {
            gate.launch(*extras)
            val all = gate.clickables()
            org.junit.Assert.assertTrue("$name: only ${all.size} clickables found; the screen did not come up", all.size >= if (name == "welcome") 2 else 3)  // welcome has 2 of its own; the chat under it is hidden from semantics
            all.filter { it.wDp < MIN - 0.5f || it.hDp < MIN - 0.5f }
                .forEach { found += "$name | ${it.label} | ${it.wDp.toInt()}x${it.hDp.toInt()}" }
            gate.close()
        }
        val file = File("src/test/resources/gate/touch-targets.txt")
        if (!file.exists()) {
            file.parentFile.mkdirs(); file.writeText(found.joinToString("\n", postfix = "\n"))
            fail("recorded ${found.size} known violations to $file; rerun")
        }
        val known = file.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.toSortedSet()
        val added = found - known
        val fixed = known - found
        if (added.isNotEmpty() || fixed.isNotEmpty()) fail(buildString {
            if (added.isNotEmpty()) append("NEW touch targets under ${MIN}dp:\n").append(added.joinToString("\n")).append("\n")
            if (fixed.isNotEmpty()) append("Fixed — remove from touch-targets.txt:\n").append(fixed.joinToString("\n"))
        })
    }

    companion object { const val MIN = 48f }
}
