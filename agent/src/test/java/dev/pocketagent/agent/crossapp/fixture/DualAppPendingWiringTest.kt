package dev.pocketagent.agent.crossapp.fixture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.io.File

/**
 * M07/M08 production-path assertions that **cannot pass at this baseline**.
 *
 * The fixture above proves every rule against the pure pieces. What it cannot prove is that the app's own session
 * uses them: `EngineSession` has no `CrossAppRunState` and the loop never calls `SendDraftBook.compose`, so on the
 * product path a cross-app plan still hands back before the first app opens and `screenSourced` stays false.
 *
 * These two tests are the assertions that will turn green when M07b lands. They are disabled together with the
 * reason rather than deleted or relaxed: enabling them today fails on the missing call, which is the evidence the
 * production gap is real. The source checks are the same shape the repository already uses for wiring contracts
 * (`EngineDisplayOrderTest`, `ReleaseFailClosedTest`).
 */
class DualAppPendingWiringTest {

    private fun sessionSource() = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()

    @Ignore(
        "M07b pending: EngineSession has no CrossAppRunState consumer, so a cross-app plan never reaches App B " +
            "from the product session; the offline fixture proves the rules only.",
    )
    @Test
    fun theSessionConsumesTheCrossAppState() {
        val source = sessionSource()
        for (token in listOf("CrossAppRunState(", "observeScreen(", "advance(", "plannerView(", "resolveRef(")) {
            assertTrue("EngineSession must call $token for M07b", source.contains(token))
        }
    }

    @Ignore(
        "M07b pending: nothing calls SendDraftBook.compose(ComposedDraft(...)), so screenSourced is false on the " +
            "product path and hands-off would not owe the owner a card; SendWiring.guard itself is already wired.",
    )
    @Test
    fun theLoopComposesTheCrossAppDraft() {
        assertTrue(
            "EngineSession must compose the cross-app draft from its slots before approval",
            sessionSource().contains("compose(ComposedDraft("),
        )
    }

    @Ignore(
        "M08 same-name gap: M0cService.recipientRef() is the static \"pkg:id/title\", so two conversations with " +
            "the same title present the same ref and text to the send guard; the fixture reproduces one dispatch " +
            "to the wrong session. Enable when the approval carries a per-conversation identity.",
    )
    @Test
    fun aSameNameSendMustBeRefusedByAConversationIdentity() {
        // Today this is 1: same pkg, same title ref, same text. The desired end state is 0.
        assertEquals(
            "a same-name send must be refused once M08 carries a conversation identity",
            0,
            DualAppFixture.sameNameProductionRef().effects,
        )
    }
}
