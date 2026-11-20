package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onNodeWithContentDescription
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * THINK-FIX2 item 1 on the real chat page: what the list does when a row arrives.
 *
 * Both cases were invisible to the old effect, which only watched `rows.size` and `ui.thinking` and asked
 * `rows.last() is Row.User` to recognise a send: the thought row is appended in the same update as the
 * user's line (so the tail is never the user row), and a live thought grows in place (so nothing changes at
 * all while it is being written).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class ChatScrollGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    /** A conversation long enough to scroll: 12 exchanges are more than one 891 dp screen holds. */
    private fun long(): List<Row> = buildList {
        var id = 0L
        repeat(12) { i ->
            add(Row.User(++id, "第 $i 条消息", at = 0L))
            add(Row.Assistant(++id, "第 $i 条回复"))
        }
    }

    private class Scripted(rows: List<Row>) : AgentSession {
        val flow = MutableStateFlow(AgentUiState(rows = rows))
        override val state: StateFlow<AgentUiState> = flow

        /** What both real sessions do: the user's line and the live thought row in one state update. */
        fun sendWithThought(text: String) = flow.update { ui ->
            val base = ui.rows.maxOfOrNull { it.id } ?: 0L
            ui.copy(
                rows = ui.rows + Row.User(base + 1, text) + Row.Thought(base + 2, "", startedAt = 0L),
                thinking = true,
                mood = Mood.Thinking,
            )
        }

        fun growThought(text: String) = flow.update { ui ->
            ui.copy(rows = ui.rows.map { if (it is Row.Thought && it.endedAt == null) it.copy(text = text) else it })
        }

        override fun say(text: String) {}
        override fun answer(text: String, reply: String) {}
        override fun send(text: String) {}
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}
        override fun reset() {}
        override fun restore(rows: List<Row>) = false
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun close() {}
    }

    private fun show(session: AgentSession) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), LocalNames provides dev.pocketagent.appui.ui.rememberNames()) {
                ChatPage(session, "zh", null)
            }
        }
        // Let the first frame lay the list out and land it at the bottom.
        compose.mainClock.advanceTimeBy(400)
    }

    /**
     * Advances the frame clock until [condition] holds, or fails after [maxMs].
     *
     * A scroll here is `animateScrollToItem`: a real animation on Compose's clock. With `autoAdvance = false`
     * a single `advanceTimeBy(800)` was a bet that 800 ms of frames is enough for the animation *and* for the
     * recomposition the new row triggers — and under a loaded suite (many Robolectric classes in one JVM) that
     * bet sometimes lost, leaving the list mid-animation and the assertion reading "exists but not displayed".
     * Pushing frames until the thing being asserted is true tests the same behaviour without the bet.
     */
    private fun advanceUntil(maxMs: Long = 8_000, description: String = "", condition: () -> Boolean) {
        val step = 16L
        var elapsed = 0L
        while (elapsed <= maxMs) {
            if (condition()) return
            compose.mainClock.advanceTimeBy(step)
            elapsed += step
        }
        throw AssertionError("still not true after ${maxMs}ms of frames: $description")
    }

    /** Advances frames until [node] is on screen, then leaves the assertion to the caller's matcher. */
    private fun advanceUntilDisplayed(text: String) = advanceUntil(description = "\"$text\" displayed") {
        runCatching {
            compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
            true
        }.getOrDefault(false)
    }

    /**
     * Scrolls back up the conversation, the way a reader does. Through the list's own scroll action: a touch
     * swipe aimed at a row lands where the composer's glass overlays it, not on the list.
     */
    private fun scrollBack(px: Float) {
        // On the root, so the gesture reaches the list rather than one row (or the composer's glass over it).
        compose.onNode(isRoot()).performTouchInput { swipeDown(startY = centerY - px / 2, endY = centerY + px / 2, durationMillis = 200) }
        // The fling is an animation on the same clock; a fixed 600 ms was another bet on how many frames it
        // needs. Wait for the one observable that matters here: the list is no longer at the bottom, which is
        // exactly what the "jump to latest" affordance means. Both must hold before anything is asserted about
        // the follow behaviour, or a test that never scrolled would pass by accident.
        advanceUntil(description = "scrolled away from the bottom") {
            jumpToLatestShown() && !atBottomNow()
        }
        assertTrue("the reader really is above the newest line", !atBottomNow())
        assertTrue("and the affordance is there", jumpToLatestShown())
    }

    @Test
    fun aSendBringsTheNewLineOnScreenFromAnywhere() {
        val session = Scripted(long())
        show(session)
        scrollBack(1_500f)

        session.sendWithThought("刚发的一条")
        // The tail is the live thought row, so "the last row is a user row" would never fire; the send is
        // recognised by the id of the line it added.
        advanceUntilDisplayed("刚发的一条")
        compose.onNodeWithText("刚发的一条", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun aGrowingThoughtNeverPullsBackSomeoneReadingBack() {
        // The other half of the same rule: following the live text is only for someone who was already at
        // the bottom. Reading an earlier exchange must keep its place, or a streaming reply drags the page
        // away from what is being read. The "jump to latest" affordance is exactly "you are above the bottom".
        val session = Scripted(long())
        show(session)
        // A real stream in progress: the user's line and its live thought row are there, and the send put the
        // view at the bottom.
        session.sendWithThought("发消息")
        compose.mainClock.advanceTimeBy(800)
        // Now the reader goes back to an earlier exchange while the model is still thinking.
        scrollBack(600f)
        assertTrue("scrolled back, so the affordance is there", jumpToLatestShown())

        session.growThought("先想")
        // Give the follow-on-text effect every frame it could want: if it were going to pull the reader
        // back, it would have by now. Nothing is asserted here — the assertion below is that it did *not*.
        compose.mainClock.advanceTimeBy(600)
        session.growThought("先想。又想到一句。")
        compose.mainClock.advanceTimeBy(600)

        // Still up the conversation: a follow that ignored "was at the bottom" would scroll to the newest row
        // and the affordance would be gone. The list's position moved at most by what the newest row grew.
        assertTrue("the reader is still up the conversation", jumpToLatestShown())
    }

    private fun gateContext(): android.content.Context = androidx.test.core.app.ApplicationProvider.getApplicationContext()

    /**
     * Whether the list is at its end, read from the list rather than from a badge.
     *
     * A `LazyColumn` at the bottom reports the full scroll range in `VerticalScrollAxisRange`; above it,
     * `maxValue` exceeds 0. This is the same fact the page's own `!canScrollForward` uses, without depending
     * on whether a "jump to latest" row happens to be composed.
     */
    private fun atBottomNow(): Boolean {
        val ranges = compose.onAllNodes(androidx.compose.ui.test.hasScrollAction()).fetchSemanticsNodes()
            .mapNotNull { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange) }
        if (ranges.isEmpty()) return true
        // At the end the scroller's value equals its maximum: "cannot scroll forward" is exactly that.
        val r = ranges.first()
        return r.maxValue() - r.value() < 1f
    }

    /**
     * The "jump to latest" button says it is one through its click label (it draws a glyph, not an icon with
     * a description), so its presence is what "you are above the bottom" looks like on screen.
     */
    private fun jumpToLatestShown(): Boolean {
        val label = gateContext().getString(dev.pocketagent.appui.R.string.jump_bottom)
        return compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().any { node ->
            node.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == label
        }
    }
}
