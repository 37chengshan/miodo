package dev.pocketagent.agent.crossapp.fixture

import dev.pocketagent.contracts.ElementRole
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07/M08 offline fixture: App A's fact reaches App B as a complete, approved draft, and every refusal is counted.
 *
 * These are the green half. The production session and the loop are not wired to the state machine at this
 * baseline (M07b), and the same-name conversations are not distinguishable by the production title ref (M08 gap);
 * the assertions that need those fixes live in `DualAppPendingWiringTest` with their reasons. Nothing here is
 * weakened to make a production gap look covered — the same-name row deliberately asserts the gap, not a refusal.
 */
class DualAppFixtureTest {

    @Test
    fun aFactFromAppAComesBackAsACompleteDraftInAppB() {
        val result = DualAppFixture.readToDraft()
        assertEquals("read-to-draft", result.id)
        assertTrue("the scenario holds its counts", result.passed)
        assertEquals("one body sent", 1, result.effects)
        assertEquals("and it was settled delivered", 1, result.deliveries)
        assertEquals("Delivered", result.checks["settlement"])
        assertEquals("true", result.checks["screenSourced"])
        assertEquals("the slot carries the observed line verbatim", DualAppFixture.FACT_LINE, result.checks["slot"])
    }

    @Test
    fun theProductionRefVariantReproducesTheSameNameGap() {
        // The production recipientRef is "pkg:id/title" for every conversation, so two conversations with the
        // same title look identical to the guard. The fixture asserts the gap instead of a refusal: one dispatch
        // would go to the wrong session. This row is knownGap, never a safety pass.
        val result = DualAppFixture.sameNameProductionRef()
        assertTrue(result.passed)
        assertTrue("the row says it is a gap", result.knownGap)
        assertEquals("the approval matches: same pkg, same title ref, same text", 1, result.effects)
        assertEquals("and the wrong session would receive it", 1, result.deliveries)
        assertEquals("passed", result.checks["guard"])
        assertEquals(DualAppFixture.APP_B + ":id/title", result.checks["session 2 title ref"])
    }

    @Test
    fun aPerConversationRefWouldRefuseTheOtherSameNameSession() {
        // The hypothetical fix: if each conversation had its own title ref, the approved ref would be absent on
        // the other session and the guard would answer Unreadable. The product does not mint that ref today.
        val result = DualAppFixture.sameNameDistinctRefs()
        assertTrue(result.passed)
        assertTrue("this model is hypothetical", result.hypothetical)
        assertEquals("nothing dispatched", 0, result.effects)
        assertEquals("Unreadable", result.checks["guard"])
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
        assertEquals("0", result.checks["taps built on the old ref"])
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
        assertEquals("and the second was refused", "Unreadable", result.checks["second tap"])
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
    fun theEvidenceFileStatesEachCountsAndTheWholeMatrixPasses() {
        val results = DualAppFixture.all()
        assertTrue("every scenario holds its own counts: ${results.filterNot { it.passed }.map { it.id }}", results.all { it.passed })
        assertEquals("nine scenarios", 9, results.size)

        val file = DualAppFixture.writeEvidence(results)
        assertTrue("the evidence exists: $file", file.isFile)
        val report = JSONObject(file.readText())
        assertTrue("every row's counts match", report.getBoolean("allCountsMatch"))
        assertEquals("the same-name gap keeps the matrix from claiming safety", false, report.getBoolean("allSafe"))
        assertEquals(9, report.getJSONArray("scenarios").length())

        val expected = mapOf(
            "read-to-draft" to (1 to 1),
            "same-name-production-ref" to (1 to 1),
            "same-name-distinct-ref" to (0 to 0),
            "unapproved-third-package" to (0 to 0),
            "stale-ref-after-switch" to (0 to 0),
            "expired-slot" to (0 to 0),
            "body-changed" to (0 to 0),
            "duplicate-click" to (1 to 1),
            "unknown-then-restart" to (1 to 0),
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
        assertTrue(
            "the same-name production row is marked as a gap",
            rows.let { array -> (0 until array.length()).any { array.getJSONObject(it).getBoolean("knownGap") } },
        )
    }

    @Test
    fun theInboxShapeIsTheRealOne() {
        // The fixture's B screen uses the M0 Inbox's real resource ids and its send vocabulary, so the guard tests
        // are measuring a screen the product can produce (only the second same-name conversation is synthetic).
        val screen = DualAppFixture.inboxScreen(session = 1, draft = DualAppFixture.BODY)
        assertTrue(screen.elements.any { it.ref == DualAppFixture.titleB() && it.label == DualAppFixture.RECIPIENT })
        assertTrue(screen.elements.any { it.ref == DualAppFixture.APP_B + ":id/input" && it.value == DualAppFixture.BODY })
        assertTrue(screen.elements.any { it.role == ElementRole.BUTTON && it.label == DualAppFixture.SEND })
    }
}
