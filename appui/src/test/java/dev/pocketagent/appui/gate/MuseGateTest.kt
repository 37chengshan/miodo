package dev.pocketagent.appui.gate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.history.ChatCodec
import dev.pocketagent.agent.history.StoredChat
import dev.pocketagent.agent.quoteLastUser
import dev.pocketagent.appui.ui.Accent
import dev.pocketagent.appui.ui.AppearancePrefs
import dev.pocketagent.appui.ui.AvatarSize
import dev.pocketagent.appui.ui.BubbleActions
import dev.pocketagent.appui.ui.CloudNoticePrefs
import dev.pocketagent.appui.ui.LookPrefs
import dev.pocketagent.appui.ui.ThemeMode
import dev.pocketagent.appui.ui.accessibilityActions
import dev.pocketagent.appui.ui.needsCloudNotice
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AUDIT-H L1, one block per item: the long press's four actions, the quote on a sent message, the appearance
 * settings, the look, and the cloud notice being asked exactly once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MuseGateTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun rows() = listOf(
        Row.User(1, "给妈妈发消息"),
        Row.Assistant(2, "好的，我打开微信。"),
        Row.User(3, "再说一句"),
    )

    // ---- #1 the long press: four actions, TalkBack included ----

    @Test
    fun theLongPressOffersAllFourActions() {
        var reply = 0; var copy = 0; var select = 0; var share = 0
        val a = BubbleActions(
            reply = { reply++ }, copy = { copy++ }, selectText = { select++ }, share = { share++ },
        )
        a.reply!!(); a.copy!!(); a.selectText!!(); a.share!!()
        assertEquals(1, reply); assertEquals(1, copy); assertEquals(1, select); assertEquals(1, share)
    }

    @Test
    fun talkBackGetsTheSameActionsWithoutAGesture() {
        val actions = accessibilityActions(BubbleActions(reply = {}, copy = {}, selectText = {}, share = {}))
        val labels = actions.map { it.label }
        assertTrue("reply", labels.any { it.contains("Reply") })
        assertTrue("copy", labels.any { it.contains("Copy") })
        assertTrue("select", labels.any { it.contains("Select") })
        assertTrue("share", labels.any { it.contains("Share") })
    }

    @Test
    fun aMissingActionIsNotAnnouncedAsPresent() {
        val labels = accessibilityActions(BubbleActions(copy = {})).map { it.label }
        assertEquals("only copy", listOf("Copy"), labels)
    }

    // ---- #1 reactions were removed on tt's call: the menu must not offer them ----

    @Test
    fun everyBubbleOnTheScreenIsRoundedLikeTheHole() {
        // FIX3: the hole must be the bubble's shape, whatever the bubble's own radius; a right-angled cut would
        // let the page's corners show through dimmed-but-square.
        val bubble = androidx.compose.ui.unit.IntRect(0, 0, 400, 100)
        val hole = dev.pocketagent.appui.ui.scrimHoleFor(bubble, androidx.compose.ui.geometry.Offset.Zero, 50f)!!
        assertTrue("the hole is rounded", hole.corner > 0f)
        assertTrue("and never more than half the short side", hole.corner <= 50f)
    }

    @Test
    fun theLongPressOffersNoEmojiReactions() {
        // Muse's emoji row implies a model that reacts back; this app has none, so the menu is the whole story.
        val labels = accessibilityActions(BubbleActions(reply = {}, copy = {}, selectText = {}, share = {})).map { it.label }
        assertEquals("four actions, no reactions", 4, labels.size)
        assertTrue("nothing about reacting", labels.none { it.contains("React", ignoreCase = true) })
        assertEquals("and no emoji reaches the menu", 4, labels.count { it in setOf("Reply", "Copy", "Select text", "Share") })
    }

    @Test
    fun anOldHistoryThatStillCarriesReactionsOpensWithoutThem() {
        // Written while reactions existed: the key is simply ignored now, and nothing throws.
        val old = """{"version":1,"chats":[{"id":5,"title":"t","at":5,"rows":[
            {"k":"user","id":1,"text":"hi","at":1,"reaction":"\uD83D\uDC4D"},
            {"k":"assistant","id":2,"text":"hello","reaction":"\u2764"}]}]}"""
        val chat = ChatCodec.decode(old).first()
        assertEquals(2, chat.rows.size)
        assertEquals("hi", (chat.rows[0] as Row.User).text)
        assertEquals("hello", (chat.rows[1] as Row.Assistant).text)
    }

    // ---- #2 the quote ----

    @Test
    fun aSentMessageCarriesWhatItAnswers() {
        val rows = rows()
        val quoted = quoteLastUser(rows, Quote(1, "给妈妈发消息"))
        val last = quoted.last() as Row.User
        assertEquals(1L, last.quote?.id)
        assertEquals("给妈妈发消息", last.quote?.excerpt)
        assertEquals("the words are untouched", "再说一句", last.text)
    }

    @Test
    fun aQuoteSurvivesTheRestartSoTheJumpStillWorks() {
        val rows = quoteLastUser(rows(), Quote(1, "给妈妈发消息"))
        val back = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(9, "t", 9, rows)))).first().rows
        assertEquals(1L, (back.last() as Row.User).quote?.id)
        assertTrue("the target is still in the same conversation", back.any { it.id == 1L })
    }

    // ---- #3 appearance ----

    @Test
    fun theAppearanceChoicesAreRemembered() {
        AppearancePrefs(ctx).apply { mode = ThemeMode.Dark; accent = Accent.Purple; avatar = AvatarSize.Large }
        val back = AppearancePrefs(ctx)
        assertEquals(ThemeMode.Dark, back.mode)
        assertEquals(Accent.Purple, back.accent)
        assertEquals(AvatarSize.Large, back.avatar)
    }

    @Test
    fun followingTheSystemIsNotTheSameAsEitherFixedMode() {
        val p = AppearancePrefs(ctx).apply { mode = ThemeMode.System }
        assertTrue("system dark -> dark", p.dark(systemDark = true))
        assertFalse("system light -> light", p.dark(systemDark = false))
        p.mode = ThemeMode.Light
        assertFalse("pinned light", p.dark(systemDark = true))
        p.mode = ThemeMode.Dark
        assertTrue("pinned dark", p.dark(systemDark = false))
    }

    @Test
    fun everyAccentIsItsOwnColourAndTheDefaultIsTheBrand() {
        assertEquals(Accent.Blue, AppearancePrefs(ctx).accent)
        val distinct = Accent.entries.map { it.light }.distinct()
        assertEquals("no two dots look the same", Accent.entries.size, distinct.size)
        Accent.entries.forEach { assertNotEquals(it.light, it.dark) }
    }

    // ---- #4 the look (B5) ----

    @Test
    fun theCatCanWearAnotherOfItsOwnLooksAndKeepsIt() {
        val p = LookPrefs(ctx)
        assertEquals("idle by default", MascotState.Idle, p.look)
        p.look = MascotState.Sleep
        assertEquals(MascotState.Sleep, LookPrefs(ctx).look)
    }

    // ---- #5 the cloud notice ----

    @Test
    fun theCloudNoticeIsAskedOnceAndRemembered() {
        val prefs = CloudNoticePrefs(ctx)
        prefs.answered = false
        val settings = VoiceSettings(PrefsKeyValueStore(ctx.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))
        settings.mode = VoiceMode.Cloud
        assertTrue("first cloud take asks", needsCloudNotice(settings, prefs.answered))
        prefs.answered = true
        assertFalse("and never again", needsCloudNotice(settings, prefs.answered))
        assertTrue("the answer survives a restart", CloudNoticePrefs(ctx).answered)
    }

    @Test
    fun onDeviceNeverAsks() {
        val settings = VoiceSettings(PrefsKeyValueStore(ctx.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))
        settings.mode = VoiceMode.OnDevice
        assertFalse("nothing leaves the phone", needsCloudNotice(settings, answered = false))
    }

    // ---- AUDIT-H-FIX1: the menu is a card, not a band; the four actions are four icons ----

    @Test
    fun theMenuIsACardWithAPageMargin() {
        // Content-sized: a floor so it does not collapse on a short label, a ceiling so it never becomes a band.
        assertTrue("min width", dev.pocketagent.appui.ui.MENU_MIN.value in 180f..240f)
        assertTrue("max width", dev.pocketagent.appui.ui.MENU_MAX.value <= 240f)
        assertTrue("min <= max", dev.pocketagent.appui.ui.MENU_MIN <= dev.pocketagent.appui.ui.MENU_MAX)
        assertTrue("keeps a page margin", dev.pocketagent.appui.ui.MENU_EDGE.value >= 16f)
        // The old one stretched to the window, edge to edge; a card leaves both margins visible on a 411 dp phone.
        val phone = 411f
        assertTrue("both margins visible", dev.pocketagent.appui.ui.MENU_MAX.value + 2 * dev.pocketagent.appui.ui.MENU_EDGE.value < phone)
    }

    @Test
    fun theFourActionsUseFourDifferentGlyphs() {
        // Read from the menu itself, not from a copy of its list: this is what the four rows really draw.
        val glyphs = dev.pocketagent.appui.ui.bubbleMenuItems(
            BubbleActions(reply = {}, copy = {}, selectText = {}, share = {}),
        ).map { it.second }
        assertEquals("all four actions are there", 4, glyphs.size)
        assertEquals("no two share an icon", 4, glyphs.distinct().size)
        assertTrue("and none is the plain up arrow", dev.pocketagent.appui.ui.Glyph.ArrowUp !in glyphs)
    }

    @Test
    fun theReplyCardIsAsWideAsTheField() {
        // The field's row is padded 16 dp, so the card's own padding must be the same number — one constant, two
        // users, or they drift apart the next time either changes.
        assertEquals(dev.pocketagent.appui.ui.COMPOSER_EDGE.value, dev.pocketagent.appui.ui.MENU_EDGE.value)
    }

    // ---- AUDIT-H-FIX2: the shade spares exactly the bubble, with the bubble's corners ----

    @Test
    fun theLitAreaIsExactlyTheBubble() {
        val bubble = androidx.compose.ui.unit.IntRect(120, 800, 620, 1040)
        val hole = dev.pocketagent.appui.ui.scrimHole(bubble, cornerPx = 50f)
        assertTrue("there is a hole", hole != null)
        // UI-SWEEP: the hole is inset by 1 px so it can never be wider than the bubble (that rim read as a glow).
        assertEquals(bubble.left + 1f, hole!!.left, 0.51f)
        assertEquals(bubble.top + 1f, hole.top, 0.51f)
        assertEquals((bubble.right - bubble.left) - 2f, hole.width, 0.51f)
        assertEquals((bubble.bottom - bubble.top) - 2f, hole.height, 0.51f)
        assertTrue("never wider than the bubble", hole.left >= bubble.left && hole.width <= (bubble.right - bubble.left))
        // Rounded like the bubble, never more than half the shorter side (a pill, not a circle cut out).
        assertEquals(50f, hole.corner, 0.5f)
    }

    @Test
    fun theHoleIsShiftedByTheScrimsOwnPlace() {
        // FIX3: the bubble's bounds are in the *window*, the shade is drawn in a popup whose origin sits lower
        // (below the status bar). Without subtracting the shade's own position the hole lands one bar too low —
        // which is exactly what the device showed.
        val bubble = androidx.compose.ui.unit.IntRect(120, 800, 620, 1040)
        val scrimAt = androidx.compose.ui.geometry.Offset(0f, 150f)
        val unshifted = dev.pocketagent.appui.ui.scrimHole(bubble, 50f)!!
        // The function the Canvas actually draws from, so a mutation at the call site cannot slip past.
        val shifted = dev.pocketagent.appui.ui.scrimHoleFor(bubble, scrimAt, 50f)!!
        assertEquals("the shift moves the hole up by the scrim's own top", 150f, unshifted.top - shifted.top, 0.5f)
        assertEquals("and does not change its size", unshifted.height, shifted.height, 0.5f)
    }

    @Test
    fun aTinyBubbleCannotHaveACornerBiggerThanItself() {
        val hole = dev.pocketagent.appui.ui.scrimHole(androidx.compose.ui.unit.IntRect(0, 0, 20, 10), cornerPx = 40f)
        assertEquals("clamped to half the(height minus the inset)", 4f, hole!!.corner, 0.01f)
    }

    @Test
    fun withNoBubbleTheWholePageDims() {
        assertNull("nothing to spare", dev.pocketagent.appui.ui.scrimHole(null, 40f))
        assertNull("a zero-size bubble spares nothing", dev.pocketagent.appui.ui.scrimHole(androidx.compose.ui.unit.IntRect(5, 5, 5, 5), 40f))
    }

    // ---- the menu is not a dead button ----

    @Test
    fun theBubbleIsOnlyClickableBecauseALongPressExists() {
        // A single tap used to be an empty onClick; every action the menu offers is a real one here.
        val a = BubbleActions(reply = {}, copy = {}, selectText = {}, share = {})
        assertEquals(4, listOf(a.reply, a.copy, a.selectText, a.share).count { it != null })
    }
}
