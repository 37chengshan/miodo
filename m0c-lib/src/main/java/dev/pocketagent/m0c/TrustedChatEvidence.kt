package dev.pocketagent.m0c

import android.os.Bundle

/** Evidence published by the signed Inbox integrations. The caller verifies the node's package. */
internal object TrustedChatEvidence {
    private val keys = mapOf(
        "dev.pocketagent.chat.route" to "conv:",
        "dev.pocketagent.chat.outgoing" to "out:",
        "dev.pocketagent.chat.incoming" to "in:",
    )
    private val stableId = Regex("[A-Za-z0-9._:-]{1,96}")

    fun read(extras: Bundle): String? {
        val key = keys.keys.filter(extras::containsKey).singleOrNull() ?: return null
        val value = extras.getString(key)?.takeIf(stableId::matches) ?: return null
        return keys.getValue(key) + value
    }
}
