package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.Shortcut
import dev.pocketagent.appui.ui.ShortcutPrefs
import dev.pocketagent.appui.ui.ShortcutStore
import dev.pocketagent.appui.ui.TEST_APP_PKG
import dev.pocketagent.appui.ui.arrangeShortcuts
import dev.pocketagent.appui.ui.effectiveOrder
import dev.pocketagent.appui.ui.moveShortcut
import dev.pocketagent.appui.ui.pageList
import dev.pocketagent.appui.ui.shortcutRows
import dev.pocketagent.appui.ui.shortcuts
import dev.pocketagent.appui.ui.unsupportedApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * AUDIT-G L1: the shortcut settings — what is stored, how the stored values become the home page's rows, the
 * order (drags and the TalkBack buttons are the same function), the way back to the defaults, the recommend
 * function, and the refusal for an app the planner cannot drive.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ShortcutGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun s(id: Int, vararg args: Any) = gate.context.getString(id, *args)
    private val windows = gate.context.getSharedPreferences("shortcuts", android.content.Context.MODE_PRIVATE)

    private fun prefs() = ShortcutPrefs(gate.context)
    private fun zh() = shortcuts("zh")
    private fun byKey(k: String) = zh().first { it.key == k }

    // ---- 1. what is stored stays stored ----

    @Test
    fun theSettingsAreRemembered() {
        prefs().apply { rows = 3; perRow = 4; autoSuggest = false; order = listOf("b", "a"); hidden = setOf("c") }
        val again = ShortcutPrefs(gate.context)
        assertEquals(3, again.rows)
        assertEquals(4, again.perRow)
        assertEquals(false, again.autoSuggest)
        assertEquals(listOf("b", "a"), again.order)
        assertEquals(setOf("c"), again.hidden)
    }

    @Test
    fun theSettingsClampToWhatTheHomePageCanDraw() {
        prefs().apply { rows = 99; perRow = 99 }
        assertEquals(ShortcutPrefs.MAX_ROWS, prefs().rows)
        assertEquals(ShortcutPrefs.maxPerRow, prefs().perRow)
        prefs().apply { rows = 0; perRow = -3 }
        assertEquals(ShortcutPrefs.MIN_ROWS, prefs().rows)
        assertEquals(0, prefs().perRow)
    }

    @Test
    fun restoringTheDefaultsClearsEverythingTheOwnerSet() {
        prefs().apply { rows = 3; perRow = 2; autoSuggest = false; order = listOf("x"); hidden = setOf("y") }
        prefs().reset()
        val fresh = prefs()
        assertEquals(2, fresh.rows)          // the built-in two rows
        assertEquals(0, fresh.perRow)        // auto
        assertEquals(true, fresh.autoSuggest)
        assertEquals(emptyList<String>(), fresh.order)
        assertEquals(emptySet<String>(), fresh.hidden)
    }

    // ---- 2. the row count changes the home page ----

    @Test
    fun theRowCountDecidesHowManyRowsTheHomePageDraws() {
        val list = zh()
        assertEquals(1, shortcutRows(list, rows = 1, perRow = 0).size)
        assertEquals(2, shortcutRows(list, rows = 2, perRow = 0).size)
        assertEquals(3, shortcutRows(list, rows = 3, perRow = 0).size)
        // Nothing is lost or drawn twice: the rows are the list, split.
        assertEquals(list.map { it.key }, shortcutRows(list, 3, 0).flatten().map { it.key })
    }

    @Test
    fun aFixedCountPerRowIsHonouredAndTheLastRowIsTheShortOne() {
        val list = zh()   // 10 in zh
        val split = shortcutRows(list, rows = 3, perRow = 4)
        assertEquals(listOf(4, 4, 2), split.map { it.size })
    }

    @Test
    fun aRowCountOfThreeWithTenPillsNeverDrawsMoreThanThreeRows() {
        assertTrue(shortcutRows(zh(), 3, perRow = 1).size <= 3)
        assertTrue(shortcutRows(zh(), 3, perRow = 5).size <= 3)
    }

    // ---- 3. order: the drag and the TalkBack buttons are one function ----

    @Test
    fun movingAPillChangesOnlyItsOwnPlace() {
        val order = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), moveShortcut(order, "a", +1))
        assertEquals(listOf("a", "c", "b"), moveShortcut(order, "b", +1))
        assertEquals(listOf("b", "c", "a"), moveShortcut(order, "a", +2))
    }

    @Test
    fun movingAtEitherEndIsANoOp() {
        val order = listOf("a", "b", "c")
        assertEquals(order, moveShortcut(order, "a", -1))
        assertEquals(order, moveShortcut(order, "c", +1))
        assertEquals(order, moveShortcut(order, "nope", +1))
    }

    @Test
    fun theOrderIsWhatTheHomePageShows() {
        val list = zh()
        val moved = moveShortcut(effectiveOrder(emptyList(), list), list[0].key, +2)
        val shown = arrangeShortcuts(list, moved, emptySet(), autoSuggest = false, suggested = emptyList())
        assertEquals(list[1].key, shown[0].key)
        assertEquals(list[2].key, shown[1].key)
        assertEquals(list[0].key, shown[2].key)
    }

    @Test
    fun aHiddenPillIsNotDrawnAndKeepsItsPlaceWhenShownAgain() {
        val list = zh()
        val k = list[0].key
        assertTrue(arrangeShortcuts(list, effectiveOrder(emptyList(), list), setOf(k), false, emptyList()).none { it.key == k })
        assertEquals(k, arrangeShortcuts(list, effectiveOrder(emptyList(), list), emptySet(), false, emptyList()).first().key)
    }

    // ---- 4. the recommend function is pure and can be turned off ----

    @Test
    fun withSuggestionsOffTheOwnersOrderIsUntouched() {
        val list = zh()
        val order = list.reversed().map { it.key }
        val suggested = listOf(list[0], list[1])   // "most used"
        assertEquals(order, arrangeShortcuts(list, order, emptySet(), autoSuggest = false, suggested).map { it.key })
    }

    @Test
    fun withSuggestionsOnTheOnesTheOwnerOrderedKeepTheirPlace() {
        val list = zh()
        val order = list.map { it.key }                 // the owner arranged all of them
        val suggested = list.reversed()                 // a recommendation that disagrees
        assertEquals(order, arrangeShortcuts(list, order, emptySet(), autoSuggest = true, suggested).map { it.key })
    }

    @Test
    fun suggestionsOnlyFillTheTailTheOwnerNeverOrdered() {
        val list = zh()
        val head = list.take(2).map { it.key }
        val suggested = listOf(list[7], list[8])
        val shown = arrangeShortcuts(list, head, emptySet(), autoSuggest = true, suggested).map { it.key }
        assertEquals(head, shown.take(2))
        assertEquals(listOf(list[7].key, list[8].key), shown.drop(2).take(2))
    }

    @Test
    fun theRankPutsAUsedPillFirst() {
        // Recommend = the store's own rank, which counts uses; calling it twice is what "used at least twice" means.
        val store = ShortcutStore(gate.context)
        val target = zh()[3]
        repeat(3) { store.record(target.prompt) }
        val ranked = store.rank(zh(), zh())
        assertEquals(target.key, ranked.first().key)
    }

    @Test
    fun aShortcutTheOwnerAddsIsInTheListAndCanBeOrdered() {
        val store = ShortcutStore(gate.context)
        store.edit("customtelegram", "在 Telegram 说一句晚安", null)
        val all = store.pills(zh(), zh())
        assertTrue("the added one must be in the list", all.any { it.key == "customtelegram" })
        // …and it is a first-class pill: it can be shown, ordered and hidden like the built-in ones.
        val order = listOf("customtelegram") + all.map { it.key }.filter { it != "customtelegram" }
        assertEquals("customtelegram", arrangeShortcuts(all, order, emptySet(), false, emptyList()).first().key)
        assertTrue(arrangeShortcuts(all, order, setOf("customtelegram"), false, emptyList()).none { it.key == "customtelegram" })
        // And the rank (the recommendation) still sees it, so turning recommendations on does not drop it.
        assertTrue(store.rank(zh(), zh()).any { it.key == "customtelegram" })
    }

    @Test
    fun anEditReplacesItsPillInsteadOfAddingASecondOne() {
        val store = ShortcutStore(gate.context)
        val target = zh()[2]
        store.edit(target.key, "打开大众点评，找一家能带狗的餐厅", target.pkg)
        val all = store.pills(zh(), zh())
        assertEquals("no duplicate", 1, all.count { it.key == target.key })
        assertTrue("the edit is what shows", all.first { it.key == target.key }.prompt.contains("带狗"))
    }

    // ---- 5. an app the planner cannot drive is named, and the engine is never asked ----

    @Test
    fun anUnsupportedAppIsNamed() {
        val app = unsupportedApp("用微信发一条消息给", zh())
        assertEquals("微信", app?.app)
        assertTrue(app!!.pkg != TEST_APP_PKG)
    }

    @Test
    fun theTestAppAndAPlainSentenceAreNotUnsupported() {
        assertNull("a plain sentence names no app", unsupportedApp("你好呀", zh()))
        assertNull("the test app itself is fine", unsupportedApp("打开 M0 Inbox，把这条消息发给测试收件人", zh() + Shortcut(TEST_APP_PKG, "M0 Inbox", "发消息", "", 0xFF0177FD)))
    }

    // ---- 6. the page itself ----

    @Test
    fun theSettingsPageOpensAndShowsTheRowsAndTheList() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle()
        compose.onAllNodesWithText(s(R.string.settings_shortcuts)).onFirst().performClick()
        gate.settle(800)
        assertTrue("the page should say how many rows", shows(s(R.string.shortcuts_rows)))
        assertTrue("and list them", shows(s(R.string.shortcuts_list)))
        assertTrue("with a way back to the defaults", shows(s(R.string.shortcuts_reset)))
    }

    @Test
    fun tappingMinusOnTheRowCountWritesItAndThePageFollows() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle()
        compose.onAllNodesWithText(s(R.string.settings_shortcuts)).onFirst().performClick()
        gate.settle(800)
        // Two rows by default; one tap on "decrease" is one row.
        compose.onAllNodes(hasClickAction() and hasContentDescription(s(R.string.cd_minus))).onFirst().performClick()
        gate.settle(300)
        assertEquals(ShortcutPrefs.MIN_ROWS, prefs().rows)
    }

    @Test
    fun theMoveButtonsAreThereForTalkBack() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle()
        compose.onAllNodesWithText(s(R.string.settings_shortcuts)).onFirst().performClick()
        gate.settle(800)
        assertTrue("up", compose.onAllNodes(hasClickAction() and hasContentDescription(s(R.string.cd_move_up))).fetchSemanticsNodes().isNotEmpty())
        assertTrue("down", compose.onAllNodes(hasClickAction() and hasContentDescription(s(R.string.cd_move_down))).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun aSwitchedOffPillIsStillInTheListSoTheSwitchCanBringItBack() {
        // The page is taller than a phone screen, so rows below the fold are not painted; what matters is that
        // "off" does not remove a pill from the list. `pageList` is the page's own rule, read directly.
        val off = zh()[1].key
        prefs().hidden = setOf(off)
        val page = pageList(zh(), emptyList(), prefs().hidden, false)
        assertTrue("a hidden pill stays in the settings list", page.any { it.key == off })
        assertTrue("the home page still drops it",
            arrangeShortcuts(zh(), effectiveOrder(emptyList(), zh()), setOf(off), false, emptyList()).none { it.key == off })
        assertEquals("nothing lost", zh().size, page.size)
    }

    @Test
    fun restoreAsksFirst() {
        prefs().rows = 3
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle()
        compose.onAllNodesWithText(s(R.string.settings_shortcuts)).onFirst().performClick()
        gate.settle(800)
        compose.onAllNodesWithText(s(R.string.shortcuts_reset)).onFirst().performClick()
        gate.settle(400)
        assertTrue("the question must be asked", shows(s(R.string.shortcuts_reset_title)))
        assertEquals("and nothing cleared yet", 3, prefs().rows)
    }

    @Test
    fun aMessageForAnUnsupportedAppIsAnsweredByTheCatAndNeverReachesTheEngine() {
        gate.launch("skipWelcome" to true)
        gate.settle()
        compose.onNode(hasSetTextAction()).performTextInput("用微信发一条消息给")
        gate.settle(200)
        compose.onNode(hasContentDescription(s(R.string.cd_send))).performClick()
        gate.settle(600)
        assertTrue("the cat names the limit", shows(s(R.string.app_only_test_why, "微信")))
        // And it is an answer, not a task: no plan card, no running task.
        assertTrue("no task card", compose.onAllNodesWithText(s(R.string.status_waiting), substring = true).fetchSemanticsNodes().isEmpty())
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
}
