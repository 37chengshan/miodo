package dev.pocketagent.appui.gate

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.MainActivity
import dev.pocketagent.appui.SessionHolder
import dev.pocketagent.appui.glass.Shaders

/**
 * L1 UI gate (LOOP v2): launches the real MainActivity in its scripted (fake) mode on Robolectric and reads the
 * Compose semantics tree. No pixels: glass and the AGSL mesh are switched to their opaque fallback ([Shaders]),
 * and the clock is advanced by hand because the home screen never idles (marquee, mascot).
 */
class Gate(private val compose: ComposeTestRule) {
    private var scenario: ActivityScenario<MainActivity>? = null
    val context: Context get() = ApplicationProvider.getApplicationContext()

    fun launch(vararg extras: Pair<String, Any>) {
        Shaders.enabled = false
        SessionHolder.resetForTest()
        context.getSharedPreferences("app", Context.MODE_PRIVATE).edit().clear().commit()
        val intent = Intent(context, MainActivity::class.java).putExtra("fake", true)
        extras.forEach { (k, v) -> when (v) { is Boolean -> intent.putExtra(k, v); is Int -> intent.putExtra(k, v.toString()); else -> intent.putExtra(k, v.toString()) } }
        compose.mainClock.autoAdvance = false
        scenario = ActivityScenario.launch(intent)
        settle()
    }

    /** Robolectric is not in touch mode, so Compose gives the first text field focus at start; a phone does not. */
    fun dropFocus() { scenario?.onActivity { it.window.decorView.findFocus()?.clearFocus() }; compose.mainClock.advanceTimeBy(100) }

    fun settle(ms: Long = 2_000) = compose.mainClock.advanceTimeBy(ms)

    fun close() { scenario?.close(); scenario = null; SessionHolder.resetForTest() }

    /** Every clickable on screen: label and its touch size in dp. */
    fun clickables(): List<Target> {
        val density = context.resources.displayMetrics.density
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().mapNotNull { n ->
            val b = n.touchBoundsInRoot
            if (b.width <= 0f || b.height <= 0f || !b.overlaps(root)) null
            else {
                // A moving pill the screen's edge happens to cut is as wide as it is, not as wide as what is left of it.
                val cut = b.left <= root.left || b.right >= root.right
                Target(label(n), (if (cut) maxOf(b.width, n.size.width.toFloat()) else b.width) / density, b.height / density)
            }
        }
    }

    private fun label(n: SemanticsNode): String {
        val c = n.config
        return c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
            ?: c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
            ?: c.getOrNull(SemanticsProperties.TestTag)
            ?: n.children.firstNotNullOfOrNull { ch -> ch.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } }
            ?: "(unlabeled)"
    }

    data class Target(val label: String, val wDp: Float, val hDp: Float)

    /** Whether anything on screen shows this text (a drawer row, a dialog line). */
    fun showsText(text: String): Boolean =
        compose.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().isNotEmpty()
}

private fun androidx.compose.ui.geometry.Rect.overlaps(o: androidx.compose.ui.geometry.Rect) = left < o.right && right > o.left && top < o.bottom && bottom > o.top
private fun ComposeTestRule.onRoot() = onNode(androidx.compose.ui.test.isRoot())
