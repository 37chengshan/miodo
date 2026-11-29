package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SendRecoverySnapshotTest {
    private val pkg = "test.chat"
    private val draft = ApprovedSend("run", "approval", 1, pkg, null, "Test peer", "private test body",
        conversation = ConversationRef(pkg, null, "chat-42"))
    private val crypto = object : SecretCrypto {
        private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        override fun encrypt(plain: ByteArray): CipherBlob {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return CipherBlob(c.iv, c.doFinal(plain))
        }
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return c.doFinal(ciphertext)
        }
    }
    private val codec = SendRecoveryCodec(crypto)
    private val store = MemoryKeyValueStore()
    private fun ledger() = SendLedger(store, recoveryCodec = codec)
    private fun screen(body: String = "", sent: Boolean = false, inbound: Boolean = false, route: String = "chat-42", anchor: Boolean = true) = Observation(
        taskId = "run", epoch = 1, generation = 1, capturedAt = 1_000,
        windows = listOf(Window(pkg, WindowType.APPLICATION)),
        elements = buildList {
            add(Element("conv:$route", ElementRole.TEXT, label = "Test peer", pkg = pkg, windowId = 10, bounds = dev.pocketagent.contracts.Bounds(0, 0, 200, 100)))
            add(Element("input", ElementRole.EDIT_TEXT, value = body, pkg = pkg, windowId = 10, bounds = dev.pocketagent.contracts.Bounds(0, 0, 200, 100)))
            if (anchor) add(Element("in:previous", ElementRole.TEXT, label = "earlier context", pkg = pkg, windowId = 10, bounds = dev.pocketagent.contracts.Bounds(0, 0, 200, 100)))
            if (sent || inbound) add(Element(if (inbound) "in:new" else "out:new", ElementRole.TEXT, label = draft.body, pkg = pkg, windowId = 10, bounds = dev.pocketagent.contracts.Bounds(0, 0, 200, 100)))
        },
    )
    private fun reserve(): SendLedger {
        val ledger = ledger()
        assertTrue(ledger.beginDispatch(draft, before = screen(draft.body)) is SendLedger.DispatchBegin.Recorded)
        return ledger
    }

    @Test fun evidenceAndReservationSurviveRestartWithoutPlaintextInPrefs() {
        reserve()
        val encoded = store.get("send.recovery.${draft.ledgerKey}")!!
        assertFalse(encoded.contains(draft.body))
        assertFalse(encoded.contains(draft.recipient))
        val restored = ledger().recoverySnapshot(draft.ledgerKey)!!
        assertEquals(draft.body, restored.draft.body)
        assertFalse(restored.toString().contains(draft.body))
        assertNull("ciphertext is bound to its ticket", codec.decode("other-key", encoded))
        assertTrue(ledger().conflicts(draft.copy(runId = "new-run")))
    }

    @Test fun aRestartCanSettleOnlyFromFreshOutgoingEvidenceInTheSameConversation() {
        reserve().record(draft.ledgerKey, DeliveryResult.Unknown)
        val restarted = ledger()
        assertEquals(DeliveryResult.Delivered, restarted.reconcilePersisted(draft.ledgerKey, screen(sent = true), ConversationReader.ByRef, BubbleReader.ByRef))
        assertEquals(DeliveryResult.Delivered, ledger().outcome(draft.ledgerKey))
        assertEquals(SendLedger.ResolutionSource.ObservedScreen, ledger().resolutionSourceOf(draft.ledgerKey))
        assertNull("settled private evidence is deleted", store.get("send.recovery.${draft.ledgerKey}"))
        assertNull("settled results cannot be rewritten", restarted.reconcilePersisted(draft.ledgerKey, screen(draft.body), ConversationReader.ByRef, BubbleReader.ByRef))
    }

    @Test fun ambiguousReadsKeepBlockingAndNeverInferNotSentAfterRestart() {
        reserve()
        for (after in listOf(screen(inbound = true), screen(draft.body), screen(sent = true, route = "chat-other"), screen(sent = true, anchor = false), screen(sent = true).copy(capturedAt = 999))) {
            assertEquals(DeliveryResult.Unknown, ledger().reconcilePersisted(draft.ledgerKey, after, ConversationReader.ByRef, BubbleReader.ByRef))
            assertTrue(ledger().conflicts(draft.copy(runId = "next")))
        }
    }

    @Test fun aKeystoreFailureRefusesBeforeTheReservationAndPreservesOlderUnknowns() {
        reserve()
        val broken = object : SecretCrypto by crypto { override fun encrypt(plain: ByteArray): CipherBlob = error("locked") }
        val next = draft.copy(runId = "next", approvalId = "next", body = "different body")
        val failed = SendLedger(store, recoveryCodec = SendRecoveryCodec(broken)).beginDispatch(next, before = screen(next.body))
        assertTrue(failed is SendLedger.DispatchBegin.Refused)
        assertNull(ledger().state(next.ledgerKey))
        assertEquals(listOf(draft.ledgerKey), ledger().unconfirmed())
    }

    @Test fun legacyAndUndecryptableRecordsRemainPending() {
        SendLedger(store).beginDispatch(draft)
        assertNull(ledger().recoverySnapshot(draft.ledgerKey))
        store.put("send.recovery.${draft.ledgerKey}", "v1.invalid.ciphertext")
        assertNull(ledger().recoverySnapshot(draft.ledgerKey))
        assertTrue(ledger().conflicts(draft))
    }

    @Test fun aFailedDurableSettleCannotLeaveAnOptimisticDeliveredInMemory() {
        reserve()
        store.failAfterApplying = true
        assertEquals(DeliveryResult.Unknown, ledger().reconcilePersisted(draft.ledgerKey, screen(sent = true), ConversationReader.ByRef, BubbleReader.ByRef))
        assertEquals(SendLedger.State.Dispatching, ledger().state(draft.ledgerKey))
        assertTrue(ledger().conflicts(draft))
        assertNotNull(store.get("send.recovery.${draft.ledgerKey}"))
    }

    @Test fun aLocalOwnerReviewCanSettleOnceButCannotSendOrUndoAnEarlierReceipt() {
        reserve()
        val proof = ledger().recoverySnapshot(draft.ledgerKey)!!
        assertFalse(ledger().resolveFromOwner(proof, DeliveryResult.Unknown))
        assertTrue(ledger().resolveFromOwner(proof, DeliveryResult.NotSent))
        assertEquals(DeliveryResult.NotSent, ledger().outcome(draft.ledgerKey))
        assertEquals("reviewing is not the original biometric approval", ApprovalOrigin.Unknown, ledger().originOf(draft.ledgerKey))
        assertEquals(SendLedger.ResolutionSource.OwnerReview, ledger().resolutionSourceOf(draft.ledgerKey))
        assertFalse(ledger().resolveFromOwner(proof, DeliveryResult.Delivered))
        assertFalse(ledger().conflicts(draft.copy(runId = "new-request")))
    }

    @Test fun anAtSignInTheConversationRouteCannotBreakPersistentDuplicateDetection() {
        val withAt = draft.copy(conversation = ConversationRef(pkg, null, "project@office"))
        assertTrue(ledger().beginDispatch(withAt, before = screen(withAt.body, route = "project@office")) is SendLedger.DispatchBegin.Recorded)
        assertTrue(ledger().conflicts(withAt.copy(runId = "restarted")))
        assertNotNull(ledger().recoverySnapshot(withAt.ledgerKey))
    }

    @Test fun aLateLinkDropCannotUndoASettledDelivery() {
        val ledger = reserve()
        assertTrue(ledger.record(draft.ledgerKey, DeliveryResult.Delivered))
        assertFalse(ledger.record(draft.ledgerKey, DeliveryResult.Unknown))
        assertEquals(DeliveryResult.Delivered, ledger.outcome(draft.ledgerKey))
    }

    @Test fun anOlderApkStillRecognizesAnOrdinaryPendingSendAfterRollback() {
        reserve()
        val fields = store.get("send.${draft.ledgerKey}")!!.split('@')
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(draft.body.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val oldIdentity = draft.pkg + "\u0001" + draft.conversation!!.route + "\u0001" + hash
        assertEquals("dispatching", fields[0])
        assertEquals("the original reader splits on @ without decoding", oldIdentity, fields[1])
    }
}
