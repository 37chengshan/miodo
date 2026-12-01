package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SmsObservationEvidence

/**
 * The conversation evidence for Google Messages' real tree.
 *
 * The observation rules live in [SmsObservationEvidence], in the engine core, so `M0cService`'s observation backend
 * and this app-layer reader agree by construction. This object adds the agent-side readers the send guard and the
 * cross-app stages use, and keeps the names the rest of the app already calls.
 *
 * SMS has no `conv:<route>` marker in the accessibility tree and a conversation title is not an identity: two
 * contacts can share a display name. The recipient is the **number in the To field** (compose) or the **number/contact
 * on the conversation header** (chat); the route is that normalized number, or a folded contact name only when no
 * number is readable. The message body is the composer field (`compose_message_text`), never the To field.
 *
 * The adapter only enriches an [Observation]; the gate and the send guard stay the production ones in
 * [DraftSendGuard]/[SendEvidence]. It does not send, and it never invents a route from the app name or a title
 * alone.
 */
object SmsEvidence {

    const val PACKAGE = SmsObservationEvidence.PACKAGE

    /** The synthetic recipient ref shared with `EngineConfig.recipientRef` (exact wiring in the B6 report). */
    const val RECIPIENT_REF = SmsObservationEvidence.RECIPIENT_REF

    /** A route uses the existing `conv:` prefix so [ConversationReader] and the cross-app check read one language. */
    const val ROUTE_PREFIX = SmsObservationEvidence.ROUTE_PREFIX

    fun isSmsPackage(pkg: String, defaultSmsPkg: String? = null): Boolean =
        SmsObservationEvidence.isSmsPackage(pkg, defaultSmsPkg)

    fun isSms(observation: Observation): Boolean = SmsObservationEvidence.isSms(observation)

    fun isSms(observation: Observation, defaultSmsPkg: String?): Boolean =
        SmsObservationEvidence.isSms(observation, defaultSmsPkg)

    fun withEvidence(observation: Observation): Observation =
        SmsObservationEvidence.withEvidence(observation)

    fun withEvidence(observation: Observation, defaultSmsPkg: String?): Observation =
        SmsObservationEvidence.withEvidence(observation, defaultSmsPkg)

    /** The message composer field's text, or null when this page has no composer (for example after a send). */
    fun body(observation: Observation): String? = SmsObservationEvidence.body(observation)

    /** The recipient the page names, or null when it is only a title with no number/contact field. */
    fun recipient(observation: Observation): String? = SmsObservationEvidence.recipient(observation)

    /** Reads the platform default SMS app package dynamically, falling back to [PACKAGE] if unavailable. */
    fun defaultSmsPackage(context: android.content.Context): String =
        runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(context) }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: PACKAGE

    /** Parameterized SMS evidence facade bound to a single [defaultSmsPkg] (pure JVM testable). */
    fun forPackage(defaultSmsPkg: String?): SmsPackageEvidence =
        SmsPackageEvidence(SmsObservationEvidence.forPackage(defaultSmsPkg))

    /** Context-bound SMS evidence facade using [Telephony.Sms.getDefaultSmsPackage]. */
    fun forContext(context: android.content.Context): SmsPackageEvidence =
        forPackage(defaultSmsPackage(context))

    class SmsPackageEvidence internal constructor(
        private val core: SmsObservationEvidence.PackageEvidence,
    ) {
        val packageName: String get() = core.packageName
        val defaultPackage: String? get() = core.defaultPackage

        fun isSms(observation: Observation): Boolean = core.isSms(observation)

        fun withEvidence(observation: Observation): Observation = core.withEvidence(observation)

        fun body(observation: Observation): String? = core.body(observation)

        fun recipient(observation: Observation): String? = core.recipient(observation)

        fun conversations(): ConversationReader = SmsEvidence.conversations(core.defaultPackage)

        fun bubbles(): BubbleReader = SmsEvidence.bubbles(core.defaultPackage)
    }

    /**
     * The production conversation reader over the `chatEvidence` route.
     *
     * The observation must already carry [withEvidence]'s synthetic recipient (the device backend enriches the gate's
     * reads, and callers that read a stage screen directly apply it). This reader does not enrich on its own: a
     * reader that silently changed the screen it was asked about would make "this page has no conversation" unaskable.
     */
    fun conversations(): ConversationReader =
        ConversationReader { observation -> ConversationReader.byEvidence { it.chatEvidence }.of(observation) }

    fun conversations(defaultSmsPkg: String?): ConversationReader = ConversationReader { observation ->
        val fgPkg = ObservationFacts.foregroundPackage(observation)
        if (fgPkg == null || !isSmsPackage(fgPkg, defaultSmsPkg)) {
            ConversationRead.Unreadable
        } else {
            ConversationReader.byEvidence { it.chatEvidence }.of(observation)
        }
    }

    /** The production bubble reader over the `out:`/`in:` markers [withEvidence] adds. */
    fun bubbles(): BubbleReader = BubbleReader.byEvidence { element -> element.chatEvidence }

    fun bubbles(defaultSmsPkg: String?): BubbleReader = BubbleReader { element ->
        if (!isSmsPackage(element.pkg, defaultSmsPkg)) {
            BubbleDirection.Unknown
        } else {
            BubbleReader.byEvidence { it.chatEvidence }.of(element)
        }
    }
}
