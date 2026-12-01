package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6/B7 wiring: the SMS evidence and the phone contract are reachable from the two shared seams that decide a send.
 *
 * The behaviour is pinned by `SmsSendTargetTest` (the real port and gate), `PhoneApprovalContractTest` and
 * `SmsEvidenceTest`; these are the parameters that would silently fall back to the raw WeChat/inbox readers — the
 * defect the B7 logs measured as `recipient=周五见, body=""`.
 */
class SmsWiringTest {
    private val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
    private val service = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt").readText()

    @Test
    fun theGateBackendAndRecipientRefUseTheSmsEvidence() {
        assertTrue(
            "the engine's backend enriches Messages observations",
            "SmsEvidenceObservationBackend" in service && "SmsObservationEvidence.withEvidence(delegate.observe" in service,
        )
        assertTrue(
            "the config's recipient ref is the synthetic one for Messages",
            "SmsObservationEvidence.RECIPIENT_REF" in service,
        )
        assertTrue(
            "the stage's package reaches the backend selection",
            "observationBackendFor(displayId, stageTarget)" in service,
        )
    }

    @Test
    fun theSessionReadersAndTheStageGuardKnowMessages() {
        val conversations = session.substringAfter("private val sendConversations = ConversationReader", "")
            .substringBefore("private val sendBubbles")
        assertTrue(
            "Messages uses dynamic SMS package resolution or known evidence",
            "SmsEvidence.defaultSmsPackage" in conversations || "SmsObservationEvidence.PACKAGE" in conversations,
        )
        assertTrue(
            "and SmsEvidence supplies it",
            "SmsEvidence.conversations" in conversations || ".conversations()" in conversations,
        )
        assertTrue(
            "from the enriched stage screen",
            "SmsEvidence.withEvidence(observation" in conversations || ".withEvidence(observation)" in conversations,
        )

        val bubbles = session.substringAfter("private val sendBubbles = BubbleReader", "")
            .substringBefore("/**", "")
        assertTrue(
            "Messages bubbles use the SMS direction evidence",
            "SmsEvidence.bubbles" in bubbles,
        )

        val sendStage = session.substringAfter("private suspend fun runCrossAppSend(", "")
            .substringBefore("private fun launchPkgOnTaskDisplay")
        assertTrue("the SMS stage uses Lane B's phone contract", "phoneApproval.sendGuard()" in sendStage)
        assertTrue(
            "only for Messages",
            "SmsEvidence.isSmsPackage" in sendStage || "currentDefaultSmsPkg" in sendStage || "SmsObservationEvidence.PACKAGE" in sendStage,
        )
    }
}
