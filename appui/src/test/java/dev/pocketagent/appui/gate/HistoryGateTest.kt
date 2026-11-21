package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.center
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.AppStorage
import dev.pocketagent.appui.R
import dev.pocketagent.appui.SessionHolder
import dev.pocketagent.agent.history.FileChatStorage
import dev.pocketagent.agent.history.StoredChat
import dev.pocketagent.agent.Row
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
 * B3 end to end, on the real Activity: a conversation saved by one launch is in the drawer of the
 * next one, tapping it really puts its rows back, and the list survives a destroyed Activity
 * (rotation analogue) without any in-memory state carrying it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class HistoryGateTest {

    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    private var platform = Platform()

    /** A "fresh process": new AppStorage, the same files on disk. */
    private class Platform {
        fun start() {
            SessionHolder.resetForTest()
            AppStorage.chats = null
        }
    }

    @After fun tearDown() {
        gate.close()
        AppStorage.chats = null
        SessionHolder.resetForTest()
    }

    private fun storage(): FileChatStorage {
        // Same directory the Activity uses for its own file (it builds FileChatStorage(context)).
        return FileChatStorage(ApplicationProvider.getApplicationContext())
    }

    /**
     * Advances the compose clock until the restored conversation holds [count] rows.
     *
     * The frame clock is virtual here, so the only way time passes on screen is `settle`; polling that loop is what
     * turns "give it 1.2 s" into "wait for the rows the assertion is about", with the same failure when they never
     * arrive.
     */
    private fun awaitRows(count: Int, timeoutMs: Long = 5_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (SessionHolder.session?.rows?.size == count) return
            gate.settle(50)
        }
        throw AssertionError("rows never reached $count: ${SessionHolder.session?.rows}")
    }

    @Test
    fun aSavedConversationIsInTheNextLaunchAndReopens() {
        val chat = StoredChat(
            id = 42L,
            title = "给妈妈发一条消息",
            at = 1_700_000_000_000L,
            rows = listOf(Row.User(1, "给妈妈发一条消息", at = 1_700_000_000_000L), Row.Assistant(2, "好的，我来发。")),
        )
        storage().save(listOf(chat))
        platform.start()

        gate.launch("skipWelcome" to true, "page" to "drawer")
        compose.onNode(hasText("给妈妈发一条消息")).assertExists()

        compose.onNode(hasClickAction() and hasText("给妈妈发一条消息")).performClick()

        // The rows are really back in the session (not just the drawer title). Waiting for them is the assertion:
        // a fixed settle only bets that the click's handler finished, and reading `rows` straight after it is how
        // this test could observe an empty conversation on a slow machine.
        awaitRows(2)
        val rows = SessionHolder.session!!.rows
        assertEquals(2, rows.size)
        assertEquals("给妈妈发一条消息", (rows[0] as Row.User).text)
        assertEquals("好的，我来发。", (rows[1] as Row.Assistant).text)
    }

    @Test
    fun theListSurvivesAnActivityRecreationWithoutMemoryState() {
        val chat = StoredChat(
            id = 7L,
            title = "打开微信",
            at = 1_700_000_100_000L,
            rows = listOf(Row.User(1, "打开微信"), Row.Assistant(2, "好。")),
        )
        storage().save(listOf(chat))
        platform.start()

        gate.launch("skipWelcome" to true, "page" to "drawer")
        assertTrue(gate.showsText("打开微信"))

        // Rotation / theme change: the Activity is destroyed, a new one is created in the same
        // process. Nothing in memory is carried over on purpose (AppStorage is rebuilt).
        gate.close()
        AppStorage.chats = null
        gate.launch("skipWelcome" to true, "page" to "drawer")

        assertTrue("the list is read from the file again", gate.showsText("打开微信"))
    }

    @Test
    fun deletingAConversationRemovesItFromTheNextLaunch() {
        val chat = StoredChat(9L, "要删掉的", 1_700_000_200_000L, listOf(Row.User(1, "要删掉的")))
        storage().save(listOf(chat))
        platform.start()

        gate.launch("skipWelcome" to true, "page" to "drawer")
        compose.onNode(hasClickAction() and hasText("要删掉的")).performTouchInput { longClick(center) }
        gate.settle(400)
        val delete = ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.drawer_delete)
        compose.onNode(hasText(delete)).performClick()
        // The delete is written off the main thread: wait for the file, not for a fixed time. The final assertion
        // is the same either way, but it now runs after a real wait rather than after `runCatching` swallowed the
        // timeout — a swallowed timeout turned a failure into a second read of the same stale value.
        val deadline = System.nanoTime() + 5_000 * 1_000_000L
        while (System.nanoTime() < deadline && storage().load().isNotEmpty()) gate.settle(50)
        assertTrue("the next launch has nothing to show", storage().load().isEmpty())
    }
}
