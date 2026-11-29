package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.secrets.SecretCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Minimal private evidence, encrypted at rest; never a screenshot or a whole conversation. */
class SendRecoverySnapshot(
    val draft: ApprovedSend,
    val outgoingBefore: Int,
    val anchors: Set<String>,
    val capturedAt: Long,
) {
    override fun toString(): String = "SendRecoverySnapshot(***)"

    /** A later screen can prove a send; it cannot prove that an earlier send never happened. */
    fun classify(after: Observation, conversations: ConversationReader, bubbles: BubbleReader): DeliveryResult {
        val conversation = draft.conversation ?: return DeliveryResult.Unknown
        // A title alone cannot distinguish two WeChat contacts. Keep that reservation for owner review.
        if (conversation.route.startsWith(WeChatConversation.ROUTE_PREFIX)) return DeliveryResult.Unknown
        if ((conversations.of(after) as? ConversationRead.Found)?.ref != conversation) return DeliveryResult.Unknown
        if (after.capturedAt < capturedAt || !ObservationFacts.body(after, draft.pkg).isNullOrBlank()) {
            return DeliveryResult.Unknown
        }
        val shown = visibleBubbles(after, draft.pkg, bubbles)
        val outgoingNow = shown.count { (text, direction) -> direction == BubbleDirection.Outgoing && fold(text) == fold(draft.body) }
        val currentAnchors = shown.map { (text, direction) -> anchor(text, direction) }.toSet()
        // Preserve at least one neighbouring bubble across the two reads: scrolling to unrelated old history
        // must not turn a larger visible count into a new-message receipt.
        return if (outgoingNow > outgoingBefore && anchors.isNotEmpty() && currentAnchors.intersect(anchors).isNotEmpty()) {
            DeliveryResult.Delivered
        } else DeliveryResult.Unknown
    }

    companion object {
        fun capture(draft: ApprovedSend, before: Observation, conversations: ConversationReader, bubbles: BubbleReader): SendRecoverySnapshot? {
            if (draft.conversation == null ||
                (conversations.of(before) as? ConversationRead.Found)?.ref != draft.conversation ||
                fold(ObservationFacts.body(before, draft.pkg).orEmpty()) != fold(draft.body)
            ) return null
            val shown = visibleBubbles(before, draft.pkg, bubbles)
            return SendRecoverySnapshot(
                draft,
                shown.count { (text, direction) -> direction == BubbleDirection.Outgoing && fold(text) == fold(draft.body) },
                shown.filter { (text, _) -> fold(text) != fold(draft.body) }
                    .map { (text, direction) -> anchor(text, direction) }.toSet(),
                before.capturedAt,
            )
        }

        private fun visibleBubbles(observation: Observation, pkg: String, bubbles: BubbleReader): List<Pair<String, BubbleDirection>> =
            observation.elements.filter { it.pkg == pkg && it.visible && !it.sensitive && it.role == ElementRole.TEXT }
                .mapNotNull { element ->
                    val direction = bubbles.of(element)
                    element.label?.takeIf { it.isNotBlank() && direction != BubbleDirection.Unknown }?.let { it to direction }
                }

        private fun fold(text: String): String = text.trim().replace(Regex("\\s+"), " ")
        private fun anchor(text: String, direction: BubbleDirection): String = MessageDigest.getInstance("SHA-256")
            .digest((direction.name + ":" + fold(text)).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

/** Reuses the app's AES-GCM implementation; errors preserve the ledger's unknown reservation. */
class SendRecoveryCodec(private val crypto: SecretCrypto) {
    fun encode(snapshot: SendRecoverySnapshot): String {
        val d = snapshot.draft
        val plain = JSONObject().put("schema", 1).put("key", d.ledgerKey)
            .put("run", d.runId).put("approval", d.approvalId).put("epoch", d.epoch)
            .put("pkg", d.pkg).put("recipient", d.recipient).put("body", d.body)
            .put("activity", d.conversation?.activity).put("route", d.conversation?.route)
            .put("outgoing", snapshot.outgoingBefore).put("anchors", JSONArray(snapshot.anchors.toList()))
            .put("at", snapshot.capturedAt).toString().toByteArray(Charsets.UTF_8)
        val encrypted = crypto.encrypt(plain)
        return "v1.${Base64.getEncoder().encodeToString(encrypted.iv)}.${Base64.getEncoder().encodeToString(encrypted.ciphertext)}"
    }

    fun decode(key: String, encoded: String): SendRecoverySnapshot? = runCatching {
        val parts = encoded.split('.')
        require(parts.size == 3 && parts[0] == "v1")
        val root = JSONObject(String(crypto.decrypt(Base64.getDecoder().decode(parts[1]), Base64.getDecoder().decode(parts[2])), Charsets.UTF_8))
        require(root.getInt("schema") == 1 && root.getString("key") == key)
        val pkg = root.getString("pkg")
        val draft = ApprovedSend(
            runId = root.getString("run"), approvalId = root.optString("approval").takeIf { it.isNotBlank() },
            epoch = root.getLong("epoch"), pkg = pkg, recipientRef = null,
            recipient = root.getString("recipient"), body = root.getString("body"),
            conversation = ConversationRef(pkg, root.optString("activity").takeIf { it.isNotBlank() }, root.getString("route")),
        )
        require(draft.ledgerKey == key && draft.body.isNotBlank())
        val count = root.getInt("outgoing")
        require(count >= 0)
        val anchors = root.getJSONArray("anchors")
        SendRecoverySnapshot(draft, count, (0 until anchors.length()).map { anchors.getString(it) }.toSet(), root.getLong("at"))
    }.getOrNull()
}
