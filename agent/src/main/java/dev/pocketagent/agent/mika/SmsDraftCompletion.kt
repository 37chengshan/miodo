package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.BeforeAccept
import com.wangzan101.mika.core.uistate.ActionResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.SmsObservationEvidence

/** Verify Messages' persisted draft before accepting the model's final answer. Back uses the normal host gate. */
internal class SmsDraftCompletion(
    goal: String,
    packageName: String,
    private val observe: () -> Observation,
    private val back: suspend () -> ActionResult,
) {
    private val enabled = packageName == SmsObservationEvidence.PACKAGE &&
        (goal.contains("\u8349\u7a3f") || Regex("\\bdrafts?\\b", RegexOption.IGNORE_CASE).containsMatchIn(goal))
    private var body = Regex("[\u300c\u201c\"]([^\u300d\u201d\"]+)[\u300d\u201d\"]").find(goal)?.groupValues?.get(1)
    private val recipient = Regex("(?:\u6536\u4ef6\u4eba|recipient)\\s*[:\uFF1A]?\\s*([+\\d][\\d ()-]{4,}\\d)",
        RegexOption.IGNORE_CASE).find(goal)?.groupValues?.get(1)?.filter(Char::isDigit)

    suspend fun check(): BeforeAccept {
        if (!enabled) return BeforeAccept.Accept
        var screen = observe()
        if (saved(screen)) return BeforeAccept.Accept
        if (!SmsObservationEvidence.isSms(screen)) return missing()
        val typed = SmsObservationEvidence.body(screen)?.takeIf { it.isNotBlank() } ?: return missing()
        if (body == null) body = typed
        if (fold(typed) != fold(body.orEmpty())) return missing()
        // First Back may only dismiss the IME. A second leaves the composer and persists the draft.
        repeat(2) {
            if (back() is ActionResult.Failed) return missing()
            screen = observe()
            if (saved(screen)) return BeforeAccept.Accept
            if (!SmsObservationEvidence.isSms(screen)) return missing()
        }
        return missing()
    }

    private fun saved(screen: Observation): Boolean {
        val expected = body?.let(::fold) ?: return false
        if (!SmsObservationEvidence.isSms(screen)) return false
        val rows = screen.elements.filter { it.visible && it.pkg == SmsObservationEvidence.PACKAGE }
        val drafts = rows.filter { it.label?.trim()?.let { label ->
            label.equals("Draft", ignoreCase = true) || label == "\u8349\u7a3f"
        } == true }
        return drafts.any { marker ->
            // A different row's old draft must not satisfy this run. Match the snippet and recipient in the
            // same conversation-list band as the Draft marker, rather than any three strings on the page.
            val band = rows.filter { row ->
                row.windowId == marker.windowId &&
                    kotlin.math.abs((row.bounds.top + row.bounds.bottom) / 2 -
                        (marker.bounds.top + marker.bounds.bottom) / 2) <= marker.bounds.let { (it.bottom - it.top).coerceAtLeast(1) * 4 }
            }
            band.any { row ->
                row.ref.contains("snippet") && fold(draftText(row.label.orEmpty())) == expected
            } && (recipient == null || band.any { row ->
                row.ref.contains("conversation_name") && row.label.orEmpty().filter(Char::isDigit) == recipient
            })
        }
    }

    private fun missing() = BeforeAccept.Continue(
        "The SMS draft is not verified as saved. Do not send it or claim completion. " +
            "Open the requested conversation, enter the requested body, then press Back to leave the composer. " +
            "Confirm the conversation list shows that recipient, the exact draft text and a Draft marker.",
    )

    private fun fold(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    private fun draftText(text: String): String {
        val prefix = listOf("You:", "\u6211\uFF1A", "\u6211:", "\u60a8\uFF1A", "\u60a8:", "\u4f60\uFF1A", "\u4f60:")
            .firstOrNull { text.startsWith(it) }
        return if (prefix == null) text else text.removePrefix(prefix).trim()
    }
}
