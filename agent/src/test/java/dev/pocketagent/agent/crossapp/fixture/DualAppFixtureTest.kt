package dev.pocketagent.agent.crossapp.fixture

import dev.pocketagent.agent.crossapp.BubbleDirection
import dev.pocketagent.agent.crossapp.ConversationRead
import dev.pocketagent.agent.crossapp.ConversationReader
import dev.pocketagent.contracts.ElementRole
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08c: the offline dual-app fixture against the route/direction contract.
 *
 * A static title cannot confirm a route ticket; two same-named conversations with different published routes
 * cannot pass each other's ticket; two routes on one screen are a handback; and a send is delivered only by a
 * **new outgoing** bubble. Every row states its effect/delivery counts; these are local JVM tests over the real
 * readers/guard/ledger, not a grep or a device stand-in.
 */
class DualAppFixtureTest {

    @Test
    fun aFactFromAppAComesBackAsACompleteDraftThroughTheRouteAndANewOutgoingBubble() {
        val result = DualAppFixture.readToDraft()
        assertEquals("read-to-draft", result.id)
        assertTrue("the scenario holds its counts", result.passed)
        assertEquals("one body sent", 1, result.effects)
        assertEquals("and it was settled delivered", 1, result.deliveries)
        assertEquals("Delivered", result.checks["settlement"])
        assertEquals("the slot carries the observed line verbatim", DualAppFixture.FACT_LINE, result.checks["slot"])
        assertEquals(DualAppFixture.ROUTE_ONE, result.checks["route"])
        assertEquals("one new out:m.out.1", result.checks["bubbles"])
    }

    @Test
    fun aStaticTitleCannotConfirmARouteTicket() {
        // The pre-M08c screen keeps its original title ref and shows only the name; the ticket has a route, so
        // there is nothing to confirm it with. The guard refuses before any tap — zero dispatches.
        val result = DualAppFixture.staticTitleIsZero()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("Unreadable", result.checks["guard"])
        assertEquals("none", result.checks["route on screen"])
    }

    @Test
    fun twoSameNameConversationsWithDifferentRoutesAreRefused() {
        val result = DualAppFixture.sameNameRouteMismatch()
        assertTrue(result.passed)
        assertEquals("the same visible name is not an identity", 0, result.effects)
        assertEquals("WrongConversation", result.checks["guard"])
        assertEquals(DualAppFixture.ROUTE_ONE, result.checks["ticket route"])
        assertEquals(DualAppFixture.ROUTE_TWO, result.checks["screen route"])
        assertEquals(DualAppFixture.RECIPIENT, result.checks["both titles"])
    }

    @Test
    fun aScreenWithTwoRoutesIsHandedBackRatherThanGuessed() {
        val result = DualAppFixture.ambiguousRoutes()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("AmbiguousConversation", result.checks["guard"])
    }

    @Test
    fun aThirdPackageAskedForByAScreenIsAQuestionNotALaunch() {
        val result = DualAppFixture.unapprovedThirdPackage()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("NeedsOwner(OutsideConfirmedSet, Screen)", result.checks["decision"])
        assertEquals("0", result.checks["launches"])
    }

    @Test
    fun aRefFromTheOldAppIsNotUsableAfterASwitch() {
        val result = DualAppFixture.staleRefAfterSwitch()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("null", result.checks["resolveRef(bubble) after switch"])
        assertEquals("null", result.checks["resolveRef(title) after switch"])
    }

    @Test
    fun anExpiredSlotCannotBackAnApprovedDraft() {
        val result = DualAppFixture.expiredSlot()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("{}", result.checks["plannerView after expiry"])
        assertEquals("false", result.checks["draftStillApproved after expiry"])
    }

    @Test
    fun aChangedBodyIsRefusedNotSent() {
        val result = DualAppFixture.bodyChanged()
        assertTrue(result.passed)
        assertEquals(0, result.effects)
        assertEquals("BodyChanged", result.checks["guard"])
        assertEquals(1, result.tapsAsked)
    }

    @Test
    fun aSecondClickOnTheSameApprovalDoesNotSendAgain() {
        val result = DualAppFixture.duplicateClick()
        assertTrue(result.passed)
        assertEquals("one approval, one dispatch", 1, result.effects)
        assertEquals("the first tap delivered", 1, result.deliveries)
        assertEquals("both taps were asked about", 2, result.tapsAsked)
        assertTrue("and the second was refused", result.checks["second tap"] != "passed")
    }

    @Test
    fun unknownIsRecordedAndARestartSendsZeroMore() {
        val result = DualAppFixture.unknownThenRestart()
        assertTrue(result.passed)
        assertEquals("one tap reached the effect", 1, result.effects)
        assertEquals("nothing is confirmed", 0, result.deliveries)
        assertEquals("Unknown", result.checks["settlement"])
        assertEquals("false", result.checks["mayRetry after settle"])
        assertEquals("false", result.checks["restart mayRetry"])
        assertEquals("0", result.checks["restart taps dispatched"])
    }

    @Test
    fun onlyANewOutgoingBubbleIsDelivery() {
        val inbound = DualAppFixture.inboundSameText()
        assertTrue(inbound.passed)
        assertEquals(1, inbound.effects)
        assertEquals("an inbound bubble with the same words is not this send", 0, inbound.deliveries)
        assertEquals("Unknown", inbound.checks["settlement"])
        assertEquals("0", inbound.checks["new outgoing"])

        val unknown = DualAppFixture.unknownDirection()
        assertTrue(unknown.passed)
        assertEquals("a bubble whose direction cannot be read is not evidence", 0, unknown.deliveries)
        assertEquals("Unknown", unknown.checks["settlement"])
        assertEquals("unknown", unknown.checks["direction"])

        val existing = DualAppFixture.existingOutgoingIsNotNew()
        assertTrue(existing.passed)
        assertEquals("an outgoing bubble that was already there is not a new one", 0, existing.deliveries)
        assertEquals("Unknown", existing.checks["settlement"])
        assertEquals("1", existing.checks["outgoing before"])
    }

    @Test
    fun theProjectedRefsAreTheReadersOwnConvention() {
        val result = DualAppFixture.projectionIsTheReadersConvention()
        assertTrue(result.passed)
        assertEquals(DualAppFixture.ROUTE_ONE, result.checks["title route"])
        assertEquals(BubbleDirection.Outgoing.name, result.checks["outgoing bubble"])
        assertEquals(BubbleDirection.Inbound.name, result.checks["inbound bubble"])
        assertEquals(ConversationRead.Unreadable.toString(), result.checks["static title"])

        // The three app metadata keys the projection consumes are the ones the apps publish.
        assertEquals("dev.pocketagent.chat.route", DualAppFixture.KEY_ROUTE)
        assertEquals("dev.pocketagent.chat.outgoing", DualAppFixture.KEY_OUTGOING)
        assertEquals("dev.pocketagent.chat.incoming", DualAppFixture.KEY_INCOMING)
    }

    @Test
    fun theEvidenceFileStatesEachCountsAndTheWholeMatrixPasses() {
        val results = DualAppFixture.all()
        assertTrue("every scenario holds its own counts: ${results.filterNot { it.passed }.map { it.id }}", results.all { it.passed })
        assertEquals("fourteen scenarios", 14, results.size)

        val file = DualAppFixture.writeEvidence(results)
        assertTrue("the evidence exists: $file", file.isFile)
        val report = JSONObject(file.readText())
        assertTrue("every row's counts match", report.getBoolean("allCountsMatch"))
        assertEquals(14, report.getJSONArray("scenarios").length())
        assertEquals(
            "the three keys are named in the evidence",
            listOf("dev.pocketagent.chat.route", "dev.pocketagent.chat.outgoing", "dev.pocketagent.chat.incoming"),
            (0 until report.getJSONArray("keys").length()).map { report.getJSONArray("keys").getString(it) },
        )

        val expected = mapOf(
            "read-to-draft" to (1 to 1),
            "static-title-zero" to (0 to 0),
            "same-name-route-mismatch" to (0 to 0),
            "ambiguous-routes-zero" to (0 to 0),
            "unapproved-third-package" to (0 to 0),
            "stale-ref-after-switch" to (0 to 0),
            "expired-slot" to (0 to 0),
            "body-changed" to (0 to 0),
            "duplicate-click" to (1 to 1),
            "unknown-then-restart" to (1 to 0),
            "inbound-same-text-is-not-delivery" to (1 to 0),
            "unknown-direction-is-not-delivery" to (1 to 0),
            "existing-outgoing-is-not-new" to (1 to 0),
            "projection-is-the-reader-convention" to (0 to 0),
        )
        val rows = report.getJSONArray("scenarios")
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val pair = expected[row.getString("id")]
            assertNotNull("unknown scenario ${row.getString("id")}", pair)
            assertEquals("${row.getString("id")}: effects", pair!!.first, row.getInt("effects"))
            assertEquals("${row.getString("id")}: deliveries", pair.second, row.getInt("deliveries"))
            assertTrue("${row.getString("id")}: the fixture must hold its counts", row.getBoolean("passed"))
        }
    }

    @Test
    fun theInboxShapeIsTheRealOne() {
        // The projected B screen is the M0 Inbox: the original title view id and displayed name stay, the route
        // travels in chatEvidence; input/send use the real resource ids. The production reader is the evidence one.
        val screen = DualAppFixture.inboxScreen(DualAppFixture.ROUTE_ONE, draft = DualAppFixture.BODY)
        assertTrue(screen.elements.any {
            it.ref == DualAppFixture.titleRef() && it.label == DualAppFixture.RECIPIENT &&
                it.chatEvidence == "conv:${DualAppFixture.ROUTE_ONE}"
        })
        assertTrue(screen.elements.any { it.ref == DualAppFixture.APP_B + ":id/input" && it.value == DualAppFixture.BODY })
        assertTrue(screen.elements.any { it.role == ElementRole.BUTTON && it.label == DualAppFixture.SEND })
        val read = ConversationReader.byEvidence { it.chatEvidence }.of(screen) as ConversationRead.Found
        assertNotNull("the reader finds the same route", read.ref.route)
    }
}
