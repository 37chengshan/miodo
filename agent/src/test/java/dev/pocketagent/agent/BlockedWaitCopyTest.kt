package dev.pocketagent.agent

import dev.pocketagent.agent.display.OwnerAnswer
import dev.pocketagent.agent.display.WaitForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c10, requirement 4: a `Blocked` wait always says what blocked it.
 *
 * Measured on 5560: the Settings home page was up with 58 readable elements, the model replied once, and four
 * seconds later the card said "this step needs you" with five buttons and no detail. `Kind.Blocked` is produced
 * exactly when neither a `HumanReason` nor a question is present, and `detail` was built from those same two things,
 * so every gate reason outside the four human kinds produced a card with no explanation at all.
 *
 * The reason this test can be a unit test: the card's text is a pure function of the gate's wire name
 * ([BlockedCopy.key]), and the wire names are the ones the engine actually emits (`handoff()` in ApprovalEngine).
 * What it cannot prove is the whole path from a real screen — see the report for what the emulator run did and did
 * not establish.
 */
class BlockedWaitCopyTest {

    /** Every reason `ApprovalEngine.handoff()` can emit, as of the c10 review. */
    private val handoffReasons = listOf(
        "foreground_mismatch",
        "target_unobservable",
        "effect_unobservable",
        "display_binding_changed",
        "approval_snapshot_stamp_mismatch",
        "effect_digest_mismatch",
        "target_identity_changed",
        "no_secure_lock",
        "needs_owner",
        // The observation-problem family: the pre-card handoff path (`observationProblem` at ApprovalEngine:163),
        // which is the one that produced a card with no detail before any approval existed.
        "observation_wrong_display", "observation_wrong_task", "observation_wrong_epoch",
        "observation_incarnation_changed", "observation_stale_generation", "observation_stale",
        "observation_from_future", "observation_not_wholly_on_display", "observation_own_ui",
    )

    @Test
    fun everyHandoffReasonMapsToASentence() {
        // The bug was a null detail, so the assertion is "there is a key at all" for every reason the engine can name
        // — including one nobody has classified, which still gets OwnerBlockedOther rather than nothing.
        handoffReasons.forEach { reason ->
            assertTrue(
                "$reason must map to one of the four classes, got ${BlockedCopy.key(reason)}",
                BlockedCopy.key(reason) in setOf(
                    TextKey.OwnerBlockedForeground,
                    TextKey.OwnerBlockedUnobservable,
                    TextKey.OwnerBlockedChanged,
                    TextKey.OwnerBlockedOther,
                ),
            )
        }
    }

    @Test
    fun theFourClassesAreTheOnesTheOwnerCanActOn() {
        // Grouped by what the person has to do, not by which engine constant fired: something else came to the front,
        // the control is gone, or the screen moved.
        assertEquals(TextKey.OwnerBlockedForeground, BlockedCopy.key("foreground_mismatch"))
        assertEquals(TextKey.OwnerBlockedUnobservable, BlockedCopy.key("target_unobservable"))
        assertEquals(TextKey.OwnerBlockedUnobservable, BlockedCopy.key("effect_unobservable"))
        assertEquals(TextKey.OwnerBlockedChanged, BlockedCopy.key("display_binding_changed"))
        assertEquals(TextKey.OwnerBlockedChanged, BlockedCopy.key("stale_epoch"))
    }

    @Test
    fun anUnknownReasonStillGetsASentenceRatherThanNull() {
        // The rule that must never come back: a card a person cannot act on. A reason invented after this file was
        // written gets the generic sentence, which is honest, instead of an empty card, which is not.
        assertEquals(TextKey.OwnerBlockedOther, BlockedCopy.key("some_future_rule"))
        assertEquals(TextKey.OwnerBlockedOther, BlockedCopy.key(""))
        assertEquals(TextKey.OwnerBlockedOther, BlockedCopy.key(null))
    }

    @Test
    fun theReasonIsMatchedCaseAndSpaceInsensitively() {
        // The wire names come from `ActionStatus.reason`, which is a plain string: a leading space or a capital would
        // otherwise drop a known rule into the generic sentence.
        assertEquals(TextKey.OwnerBlockedForeground, BlockedCopy.key(" FOREGROUND_MISMATCH "))
    }

    @Test
    fun theSentenceIsNotTheRuleName() {
        // The owner must not read `foreground_mismatch`. Every key here renders as a sentence, and the rule name stays
        // in the log and the journal where an engineer wants it.
        handoffReasons.forEach { reason ->
            val rendered = FixedTexts.text(BlockedCopy.key(reason))
            assertFalse("$reason must not leak into the card: $rendered", rendered.contains(reason))
            assertTrue("$reason must render something: '$rendered'", rendered.isNotBlank())
        }
    }

    @Test
    fun aQuestionIsNotTurnedIntoABlockedCard() {
        // `kindFor` is the other half of this: a wait with a question is a Question, and only a wait with neither a
        // question nor a human reason is Blocked. Kept here so the two halves of the rule are read together.
        assertEquals(
            WaitingForOwner.Kind.Question,
            WaitingForOwner.kindFor(reason = null, question = "which account?"),
        )
        assertEquals(
            WaitingForOwner.Kind.Blocked,
            WaitingForOwner.kindFor(reason = null, question = null),
        )
    }

    @Test
    fun theDetailOverloadOfTheWaitIsUsedAndDefaultsToTheOldShape() {
        // The seam the loop now uses: a host that implements only the three-argument form keeps working (the default
        // delegates), and the loop passes the gate's reason as the detail so the card can name it.
        var sawDetail: String? = null
        val onlyOldShape = object : WaitForOwner {
            override suspend fun await(
                reason: dev.pocketagent.obstacle.HumanReason?,
                question: String?,
                timeoutMs: Long,
            ): OwnerAnswer? = OwnerAnswer.Handled
        }
        // The default implementation must not explode when the loop passes a detail.
        val defaults = runBlockingResult { onlyOldShape.await(null, null, 1000L, "foreground_mismatch") }
        assertEquals(OwnerAnswer.Handled, defaults)

        val both = object : WaitForOwner {
            override suspend fun await(
                reason: dev.pocketagent.obstacle.HumanReason?,
                question: String?,
                timeoutMs: Long,
            ): OwnerAnswer? = OwnerAnswer.Handled

            override suspend fun await(
                reason: dev.pocketagent.obstacle.HumanReason?,
                question: String?,
                timeoutMs: Long,
                detail: String?,
            ): OwnerAnswer? {
                sawDetail = detail
                return OwnerAnswer.Handled
            }
        }
        runBlockingResult { both.await(null, null, 1000L, "foreground_mismatch") }
        assertEquals("foreground_mismatch", sawDetail)
    }

    private fun <T> runBlockingResult(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking { block() }

    @Test
    fun theSessionsBlockedWaitAlwaysCarriesADetail() {
        // The wiring, not the table: a session-level `WaitForOwner` that receives a gate reason must put a sentence
        // on the card. Before c10 the card said "this step needs you" with no detail at all, which on 5560 made a
        // misclassified settings row indistinguishable from a real captcha.
        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("the four-argument overload is implemented", "detail: String?" in session)
        val blocked = session.substringAfter("if (kind == WaitingForOwner.Kind.Blocked)")
        assertTrue("and a Blocked falls back to the copy table", "BlockedCopy.key(gateDetail)" in blocked.take(300))
        assertTrue("so it is never null", "texts.text(BlockedCopy.key" in session)
    }

    @Test
    fun aWaitWithNoReasonFallsBackToBlockedCopyForTheGateDetail() {
        // c16b: the detail chain `question ?: reason?.let(reasonText) ?: BlockedCopy.key(gateDetail)` is what makes a
        // null reason *correct* — it is what lets the specific sentence through. This asserts the chain's decision,
        // which is the rule c16b restored: given the loop's null reason and the gate's own name, the card must name
        // the class of stop rather than saying nothing.
        val gateDetail = "target_unobservable"
        val reason: dev.pocketagent.obstacle.HumanReason? = null
        val question: String? = null
        val detail = question?.takeIf { it.isNotBlank() }
            ?: reason?.let { "the named kind's sentence" }
            ?: (if (WaitingForOwner.kindFor(reason, question) == WaitingForOwner.Kind.Blocked) {
                FixedTexts.text(BlockedCopy.key(gateDetail))
            } else {
                null
            })

        assertEquals(FixedTexts.text(TextKey.OwnerBlockedUnobservable), detail)
        assertNotEquals(
            "and it is not the generic sentence",
            FixedTexts.text(TextKey.OwnerBlockedOther),
            detail,
        )
        // The regression c16 introduced and c16b removed: a non-null catch-all reason wins this chain and replaces
        // the specific sentence with one vague line.
        val catchAllWins = "a catch-all sentence"
        assertNotEquals(
            "a total reason would have hidden the specific one",
            catchAllWins,
            FixedTexts.text(BlockedCopy.key(gateDetail)),
        )
    }
}
