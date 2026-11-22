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
 * baseline (M07b), so the assertions that need *that* wiring live in `DualAppPendingWiringTest` with their
 * reasons. Nothing here is weakened to make a production gap look covered.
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
        assertEquals(DualAppFixture.FACT, result.checks["slot"])
    }

    @Test
    fun twoSessionsWithTheSameRecipientAreToldApartByTheirRef() {
        val result = DualAppFixture.sameNameSessions()
        assertTrue(result.passed)
        assertEquals("a session-1 approval is not a session-2 send", 0, result.effects)
        assertEquals("Unreadable", result.checks["guard"])
        assertEquals(
            "the same name is on both sessions; the ref is the identity",
            DualAppFixture.RECIPIENT,
            result.checks["session2 title-s2 lookup"],
        )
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
        assertEquals("null", result.checks["resolveRef a-open after switch"])
        assertEquals("null", result.checks["resolveRef a-temp after switch"])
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
        assertEquals("eight scenarios", 8, results.size)

        val file = DualAppFixture.writeEvidence(results)
        assertTrue("the evidence exists: $file", file.isFile)
        val report = JSONObject(file.readText())
        assertTrue(report.getBoolean("allPassed"))
        assertEquals(8, report.getJSONArray("scenarios").length())

        val expected = mapOf(
            "read-to-draft" to (1 to 1),
            "same-name-two-sessions" to (0 to 0),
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
            assertTrue("${row.getString("id")}: evidence says failed", row.getBoolean("passed"))
        }
    }

    @Test
    fun theInboxShapeIsTheRealOne() {
        // The fixture's B screen must have the M0 Inbox's send vocabulary and an edit box, or the guard tests
        // would be measuring a screen no app produces.
        val screen = DualAppFixture.inboxScreen(session = 1, draft = DualAppFixture.BODY)
        assertTrue(screen.elements.any { it.role == ElementRole.EDIT_TEXT && it.value == DualAppFixture.BODY })
        assertTrue(screen.elements.any { it.role == ElementRole.BUTTON && it.label == "发送" })
    }
}
