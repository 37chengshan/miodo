package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.BeforeAccept
import com.wangzan101.mika.core.uistate.ActionResult
import dev.pocketagent.agent.crossapp.SmsEvidence
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SmsObservationEvidence

/** Verify Messages' persisted draft before accepting the model's final answer. Back uses the normal host gate. */
internal class SmsDraftCompletion(
    goal: String,
    packageName: String,
    private val observe: () -> Observation,
    defaultSmsPkg: String? = null,
    context: android.content.Context? = null,
    private val back: suspend () -> ActionResult,
) {
    constructor(
        goal: String,
        packageName: String,
        observe: () -> Observation,
        back: suspend () -> ActionResult,
    ) : this(goal, packageName, observe, defaultSmsPkg = null, context = null, back = back)

    private val resolvedSmsPkg: String? = defaultSmsPkg?.trim()?.takeIf { it.isNotEmpty() }
        ?: context?.let(SmsEvidence::defaultSmsPackage)
    private fun matchesSmsPackage(pkg: String): Boolean =
        if (resolvedSmsPkg != null) pkg == resolvedSmsPkg else SmsObservationEvidence.isKnownSmsPackage(pkg)

    private val enabled = matchesSmsPackage(packageName) &&
        (goal.contains("\u8349\u7a3f") || Regex("\\bdrafts?\\b", RegexOption.IGNORE_CASE).containsMatchIn(goal))
    private var body = Regex("[\u300c\u201c\"]([^\u300d\u201d\"]+)[\u300d\u201d\"]").find(goal)?.groupValues?.get(1)
    private val recipient = Regex("(?:\u6536\u4ef6\u4eba|recipient)\\s*[:\uFF1A]?\\s*([+\\d][\\d ()-]{4,}\\d)",
        RegexOption.IGNORE_CASE).find(goal)?.groupValues?.get(1)?.filter(Char::isDigit)

    suspend fun check(): BeforeAccept {
        if (!enabled) return BeforeAccept.Accept
        var screen = observe()
        if (saved(screen)) return BeforeAccept.Accept
        val evidence = resolvedSmsPkg?.let(SmsObservationEvidence::forPackage)
        val onSms = evidence?.isSms(screen) ?: SmsObservationEvidence.isSms(screen)
        if (!onSms) return missing()
        val typed = (evidence?.body(screen) ?: SmsObservationEvidence.body(screen))
            ?.takeIf { it.isNotBlank() } ?: return missing()
        if (body == null) body = typed
        if (fold(typed) != fold(body.orEmpty())) return missing()
        // First Back may only dismiss the IME. A second leaves the composer and persists the draft.
        repeat(2) {
            if (back() is ActionResult.Failed) return missing()
            screen = observe()
            if (saved(screen)) return BeforeAccept.Accept
            val stillSms = evidence?.isSms(screen) ?: SmsObservationEvidence.isSms(screen)
            if (!stillSms) return missing()
        }
        return missing()
    }

    private fun saved(screen: Observation): Boolean {
        val expected = body?.let(::fold) ?: return false
        val fgPkg = ObservationFacts.foregroundPackage(screen) ?: return false
        if (!matchesSmsPackage(fgPkg)) return false
        val rows = screen.elements.filter { it.visible && it.pkg == fgPkg }
        val inlineDraftMatches = rows.any { row ->
            val rawLabel = row.label.orEmpty().trim()
            isSnippetRow(row.ref) &&
                INLINE_DRAFT_PREFIXES.any { rawLabel.startsWith(it, ignoreCase = true) } &&
                fold(draftText(rawLabel)) == expected &&
                (recipient == null || sameBandRows(rows, row).any { candidate ->
                    isConversationNameRow(candidate.ref) &&
                        candidate.label.orEmpty().filter(Char::isDigit) == recipient
                })
        }
        if (inlineDraftMatches) return true
        val drafts = rows.filter {
            val label = it.label?.trim().orEmpty()
            label.equals("Draft", ignoreCase = true) || label == "\u8349\u7a3f"
        }
        return drafts.any { marker ->
            // A different row's old draft must not satisfy this run. Match the snippet and recipient in the
            // same conversation-list band as the Draft marker, rather than any three strings on the page.
            val band = sameBandRows(rows, marker)
            band.any { row ->
                isSnippetRow(row.ref) && fold(draftText(row.label.orEmpty())) == expected
            } && (recipient == null || band.any { row ->
                isConversationNameRow(row.ref) && row.label.orEmpty().filter(Char::isDigit) == recipient
            })
        }
    }

    private fun sameBandRows(
        rows: List<dev.pocketagent.contracts.Element>,
        anchor: dev.pocketagent.contracts.Element,
    ): List<dev.pocketagent.contracts.Element> {
        val threshold = (anchor.bounds.bottom - anchor.bounds.top).coerceAtLeast(1) * 4
        val anchorCenterY = (anchor.bounds.top + anchor.bounds.bottom) / 2
        return rows.filter { row ->
            row.windowId == anchor.windowId &&
                kotlin.math.abs((row.bounds.top + row.bounds.bottom) / 2 - anchorCenterY) <= threshold
        }
    }

    private fun isSnippetRow(ref: String): Boolean {
        val id = ref.substringAfter(':')
        return id.contains("snippet") ||
            id.contains("subject") ||
            id.contains("tv_content") ||
            id.contains("message_body")
    }

    private fun isConversationNameRow(ref: String): Boolean {
        val id = ref.substringAfter(':')
        return id.contains("conversation_name") ||
            id.contains("conversation_title") ||
            id.contains("from") ||
            id.contains("title") ||
            id.contains("tv_name")
    }

    private fun missing() = BeforeAccept.Continue(
        "The SMS draft is not verified as saved. Do not send it or claim completion. " +
            "Open the requested conversation, enter the requested body, then press Back to leave the composer. " +
            "Confirm the conversation list shows that recipient, the exact draft text and a Draft marker.",
    )

    private fun fold(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    private fun draftText(text: String): String {
        val trimmed = text.trim()
        val prefix = (INLINE_DRAFT_PREFIXES + SENDER_PREFIXES)
            .firstOrNull { trimmed.startsWith(it, ignoreCase = true) }
        return if (prefix == null) trimmed else trimmed.substring(prefix.length).trim()
    }

    private companion object {
        val INLINE_DRAFT_PREFIXES = listOf("[\u8349\u7a3f]", "\u8349\u7a3f\uff1a", "\u8349\u7a3f:", "[Draft]", "Draft:")
        val SENDER_PREFIXES = listOf("You:", "\u6211\uFF1A", "\u6211:", "\u60a8\uFF1A", "\u60a8:", "\u4f60\uFF1A", "\u4f60:")
    }
}
