package dev.pocketagent.agent

/**
 * ENGINE-1124 hard rule, enforced by the type system rather than by a scanner.
 *
 * The first version of this rule was a source-line test: "no `Row.Assistant(...)` built from `texts.text(...)`". That
 * missed the obvious hole — `assistantRow(line)` where `line` was rendered from a `TextKey` three lines above — so
 * the guard is a value class now: an assistant row can only be built from a [ModelText], and its constructor is
 * `internal` so nothing outside this module can mint one either (review of ebd83e2: a public constructor made the
 * type a formality). Inside the module the two factory functions below are the only mint points.
 * Everything else in the app is copy, and copy goes to [SessionNotice] or [Row.Task].
 *
 * `AssistantIsModelTextTest` scans this file's declared entry points and the session for a constructor, so the rule
 * is still checked — but the check now asks "is this value a ModelText", not "does this line contain a known name".
 */
@JvmInline
value class ModelText internal constructor(
    val value: String,
) {
    override fun toString(): String = value
}

/**
 * The **only** sanctioned construction sites. Both are deliberately narrow:
 *
 *  - [modelText] is called by the code that has just parsed a provider's reply (`PlannerJson`, the display loop's
 *    tool result). It is public so those call sites are visible in one grep;
 *  - a demo/preview script builds its own, because a preview has no model to quote.
 *
 * Neither takes a `TextKey` and neither can: there is no overload. Rendering app copy into a `ModelText` would
 * need a deliberately new function here, which is the review boundary.
 */
object ModelTexts {
    /** Marks text that came out of a model reply. Never call this with a resource or a framework sentence. */
    fun modelText(reply: String): ModelText = ModelText(reply)

    /** A scripted preview/test reply. Same contract as [modelText]: it stands in for a model. */
    fun demoText(script: String): ModelText = ModelText(script)
}
