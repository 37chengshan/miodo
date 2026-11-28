package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The review of `ebd83e2`: six ways the notice panel or the type guard could still lie.
 *
 * Each test here failed against that commit and passes against the fix; the point of keeping them is that all six
 * were "the code says one thing, the sentence says another".
 */
class NoticePanelTest {

    private val session: String = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
    private val modelText: String = File("src/main/java/dev/pocketagent/agent/ModelText.kt").readText()

    private fun code(text: String): List<String> = text.lines()
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }

    // ---- 1. a settings success is not a failure ------------------------------------------------

    @Test
    fun everySettingsAnswerNamesItsKindAndSuccessIsAThingOfItsOwn() {
        // Was `var kind: SessionNoticeKind? = null` + `kind ?: SETTINGS_FAILED`, so a successful Get/Open/Written
        // reported itself as a failure to any UI that styles by kind.
        assertTrue("the kind can no longer be null", "val kind: SessionNoticeKind" in session)
        assertFalse("no fallback to a failure kind", "?: SessionNoticeKind.SETTINGS_FAILED" in session)
        assertTrue("success has its own kind", "SessionNoticeKind.SETTINGS_DONE" in session)

        // Each success branch assigns it: a value read, a page opened, a change written.
        val reads = session.substringAfter("is SettingsRequest.Get ->").substringBefore("is SettingsRequest.Open ->")
        assertTrue("a read value is a success", "SETTINGS_DONE" in reads)
        val open = session.substringAfter("is SettingsRequest.Open ->").substringBefore("is SettingsRequest.Set ->")
        assertTrue("an opened page is a success", "SETTINGS_DONE" in open)
        val set = session.substringAfter("is SettingWriteResult.Written ->").substringBefore("is SettingWriteResult.NeedsOwner ->")
        assertTrue("a written value is a success", "SETTINGS_DONE" in set)

        // "I did not understand that" is its own thing, not "you must do this by hand".
        val clarify = session.substringAfter("is SettingsRequest.Clarify ->").substringBefore("is SettingsRequest.Get ->")
        assertEquals(
            "clarify is not NEEDS_OWNER",
            "SETTINGS_UNCLEAR",
            Regex("""kind = SessionNoticeKind\.(\w+)""").find(clarify)?.groupValues?.get(1),
        )
    }

    @Test
    fun theNeedsOwnerBranchHasOneArmNotTwoIdenticalOnes() {
        val needsOwner = session.substringAfter("is SettingWriteResult.NeedsOwner ->")
            .substringBefore("is SettingWriteResult.Failed ->")
        assertEquals(
            "one action, not an if/else with the same value twice",
            1,
            Regex("""action = SessionNoticeAction\.OPEN_SETTINGS""").findAll(needsOwner).count(),
        )
        assertFalse("no duplicated ternary", "} else {\n                                SessionNoticeAction.OPEN_SETTINGS" in needsOwner)
    }

    // ---- 2. no key, no dedupe ----------------------------------------------------------------

    @Test
    fun aNoticeWithoutAKeyIsNeverDeduplicated() {
        // Defaulting the identity to the kind dropped a second task's failure or "result unknown" because the
        // first was still on the panel. Two keyless notices are two notices.
        val first = SessionNotice(1, SessionNoticeKind.TERMINAL_FAILED, "failed A")
        val second = SessionNotice(2, SessionNoticeKind.TERMINAL_FAILED, "failed B")
        assertEquals(listOf(first, second), NoticePanel.add(NoticePanel.add(emptyList(), first), second))
    }

    @Test
    fun aNoticeWithAKeyReplacesItself() {
        val first = SessionNotice(1, SessionNoticeKind.MUTE_NOT_WORKED, "couldn't mute A", dedupeKey = "mute:A")
        val again = SessionNotice(2, SessionNoticeKind.MUTE_NOT_WORKED, "couldn't mute A", dedupeKey = "mute:A")
        assertEquals(listOf(first), NoticePanel.add(NoticePanel.add(emptyList(), first), again))
    }

    // ---- 3. the cap must not eat a result-unknown --------------------------------------------

    @Test
    fun theCapEvictsAnythingButAnUnreadResultUnknown() {
        var list: List<SessionNotice> = emptyList()
        val unknown = SessionNotice(0, SessionNoticeKind.RESULT_UNKNOWN, "may or may not have been sent")
        list = NoticePanel.add(list, unknown)
        repeat(NoticePanel.MAX + 3) { i ->
            list = NoticePanel.add(list, SessionNotice(100L + i, SessionNoticeKind.TERMINAL_FAILED, "failure $i"))
        }
        assertTrue("it survives the flood", list.any { it.id == unknown.id })
        assertTrue("and the panel stayed bounded", list.size <= NoticePanel.MAX + 1)
        assertTrue(
            "everything it dropped is a failure, not the unknown: $list",
            list.none { it.kind == SessionNoticeKind.TERMINAL_FAILED && it.text == "failure 0" },
        )
    }

    @Test
    fun aNewConversationKeepsOnlyTheUnreadUnknowns() {
        val unknown = SessionNotice(1, SessionNoticeKind.RESULT_UNKNOWN, "check the app")
        val other = SessionNotice(2, SessionNoticeKind.PLANNER_PARSE, "could not read that")
        assertEquals(listOf(unknown), NoticePanel.keptAcrossConversations(listOf(unknown, other)))
    }

    // ---- 4. queued and saved are keyed by the object -----------------------------------------

    @Test
    fun queuedAndSavedAreKeyedByTheObjectNotTheSentence() {
        assertFalse("queued keyed by its text", "dedupeKey = \"queued:\$windowKey:\$text\"" in session)
        assertTrue("queued keyed by the item", "dedupeKey = \"queued:\${item.id}\"" in session)
        assertFalse("a save keyed by the title", "dedupeKey = \"schedule:\${planned.title}\"" in session)
    }

    // ---- 5. an attempt in flight is not Ready and not "not paired" ----------------------------

    @Test
    fun pairingAndConnectingAreNeitherReadyNorNotPaired() {
        val readiness = session.substringAfter("private fun deviceReadiness()")
            .substringBefore("private fun causeFor(")
        val ready = readiness.substringAfter("is DebugConnectionState.Ready")
        assertTrue("Ready is still Ready", "ScreenReadiness.Ready" in ready)

        val inFlight = readiness.substringAfter("DebugConnectionState.Pairing,")
            .substringBefore("}")
        assertFalse("an attempt in flight is not Ready", "ScreenReadiness.Ready" in inFlight)
        assertTrue("and it is not 'not paired' either", "ScreenReadiness.Disconnected" in inFlight)

        // A read that fails is logged, not silently reported as an unpaired phone.
        val catchBlock = readiness.substringAfter("}.getOrElse {").substringBefore("    }")
        assertTrue("the failure is logged", "Log.w(" in catchBlock)
        assertFalse("and it is not swallowed as NotPaired", "ScreenReadiness.NotPaired" in catchBlock)
    }

    // ---- 6. the type guard is closed --------------------------------------------------------

    @Test
    fun modelTextCannotBeConstructedOutsideItsOwners() {
        assertTrue(
            "the constructor is internal",
            "value class ModelText internal constructor(" in modelText,
        )
        // Inside the module the factories are the only mint points, and there is no longer a public `say`/`answer`
        // for a caller to push app copy through (ENGINE-1124 review: Chat.kt stopped calling them, so they are
        // gone rather than deprecated-but-live).
        val wraps = code(session).filter { "ModelTexts.modelText(" in it }
        assertTrue("no wrapping at all would mean the chat is dead", wraps.isNotEmpty())
        assertFalse("no say back door is left", "override fun say(" in session)
        assertFalse("no answer back door is left", "override fun answer(text: String, reply: String)" in session)
    }

    @Test
    fun everyRawStringWrapIsOnAModelValue() {
        // Every wrap is on a value the parser produced (a reply, a model answer, a reminder body), which the type
        // cannot distinguish from copy — so the list is pinned here instead of claimed in a comment.
        val wraps = code(session).filter { "ModelTexts.modelText(" in it }
            .map { it.trim() }
        assertTrue(
            "wraps: $wraps",
            wraps.size in 1..10,
        )
        assertNull(
            "no wrap of a rendered resource",
            wraps.firstOrNull { it.contains("texts.text(") },
        )
        // C1: the streamed reply used to take a raw String and be wrapped by its caller; it takes a ModelText now,
        // so the wrap happens exactly where the snapshot is published and never anywhere else. The invariant the
        // rule protects is unchanged — a rendered resource can never reach an assistant row — and is asserted above
        // by the `texts.text(` check on every wrap, so what is pinned here is that the streamed row is among them
        // (i.e. it is built from model text, not from a String).
        val streamed = wraps.filter { it.contains("streamedAssistantRow") }
        assertTrue("the streamed row is built from model text: $wraps", streamed.isNotEmpty())
    }
}
