package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.pocketagent.agent.history.ChatStorage
import dev.pocketagent.agent.history.StoredChat
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.AppStorage
import dev.pocketagent.appui.R
import dev.pocketagent.appui.SessionHolder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * CHATS-FIX1 item 1 (OCR high), on the real drawer: the "delete" item deletes when it is meant to.
 *
 * The race itself (a tap landing on a menu that is fading out) cannot be replayed through Robolectric's
 * window: its popup never receives the outside-press dismissal, so the second tap either finds no popup or a
 * live one. That rule is asserted deterministically in [MenuInputGateTest], where the exit is a controlled
 * 140 ms; this test keeps the drawer's own wiring honest — the guard on the item must not turn it into a
 * dead button.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class DeleteRaceGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)

    /**
     * In memory, so the delete the bug performs is visible without touching the device's files.
     *
     * Thread-safe: the drawer writes through `Dispatchers.IO` while this test polls from its own thread, and a
     * plain `ArrayList` there is a data race whose symptom is exactly "the assertion read before the write".
     */
    private class Memory : ChatStorage {
        // Replaced wholesale rather than cleared-then-refilled: `clear()` followed by `addAll` is two operations on
        // the list the drawer writes and this test polls, and a poll landing between them sees an empty history —
        // which for `awaitStorageSize(0)` is indistinguishable from "the delete worked". One immutable snapshot
        // assigned atomically has no such window.
        @Volatile private var saved: List<StoredChat> = emptyList()
        override fun load(): List<StoredChat> = saved
        override fun save(chats: List<StoredChat>) {
            saved = chats.toList()
        }
    }

    private val storage = Memory()

    @After fun tearDown() {
        gate.close()
        AppStorage.chats = null
        SessionHolder.resetForTest()
    }

    private fun openDrawerWithOneChat(title: String) {
        AppStorage.chats = storage
        storage.save(listOf(StoredChat(1L, title, System.currentTimeMillis(), listOf(Row.User(1, title, at = System.currentTimeMillis())))))
        gate.launch("skipWelcome" to true, "page" to "drawer")
        // The drawer animates in; the entry the test is about starts with the chat's title, so waiting for *it* is
        // the same readiness the 600 ms was standing in for.
        awaitNode(hasText(title))
    }

    private fun deleteLabel() = gate.context.getString(R.string.drawer_delete)

    /** Control: the same item, tapped while its menu is open, does delete — the guard is not a dead button. */
    /**
     * Waits until the storage holds [size] chats, or gives up.
     *
     * Polling the thing the assertion is about removes the timing bet without weakening it: the test still fails
     * if the delete never happens, it just no longer fails because a busy machine needed another 100 ms.
     */
    private fun awaitStorageSize(size: Int, timeoutMs: Long = 5_000): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (storage.load().size == size) return true
            // The compose frame clock is virtual, so advancing it is what lets the menu's exit and the delete
            // job run at all; sleeping alone would spin forever.
            gate.settle(50)
        }
        return storage.load().size == size
    }


    /**
     * Waits until [matcher] is on screen: the drawer and its menu animate in, and a busy run needs longer.
     *
     * Throws when it never appears. It used to return silently, and the caller's next line — `onFirst()` — then
     * threw `ArrayIndexOutOfBoundsException` from Compose's node list: a wait that can only end one way has to say
     * which wait it was, otherwise a missing drawer item is reported as a helper bug.
     */
    private fun awaitNode(matcher: androidx.compose.ui.test.SemanticsMatcher, timeoutMs: Long = 5_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()) return
            gate.settle(50)
        }
        throw AssertionError("nothing matched $matcher within ${timeoutMs}ms (screen had ${compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size} clickables)")
    }

    @Test
    fun theItemItselfStillDeletes() {
        val title = "要删掉的对话"
        openDrawerWithOneChat(title)

        awaitNode(hasClickAction() and hasText(title))
        compose.onAllNodes(hasClickAction() and hasText(title)).onFirst().performTouchInput { longClick(center) }
        awaitNode(hasText(deleteLabel()))
        compose.onAllNodes(hasText(deleteLabel())).onFirst().performClick()

        // Waits for the delete to be *observable*, not for a duration to elapse. The old fixed 900 ms was a bet
        // on how fast the machine got through the menu's exit animation plus the delete; under a full test run
        // that bet sometimes lost and the assertion then read the storage before the write.
        assertTrue(
            "an intentional tap still deletes",
            awaitStorageSize(0),
        )
    }
}
