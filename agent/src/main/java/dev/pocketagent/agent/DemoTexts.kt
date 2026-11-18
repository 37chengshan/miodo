package dev.pocketagent.agent

/**
 * The demo plan the preview/demo sessions hand out, in whatever language [Texts] speaks.
 *
 * It lives here rather than in a string resource per field because the ids and the package are not copy — only
 * the words around them are, and those are already keys.
 */
object DemoTexts {

    /** The scripted plan: title, app, package, recipient, body, steps. */
    fun plan(texts: Texts): AgentPlan = AgentPlan(
        title = texts.text(TextKey.DemoTitle),
        app = texts.text(TextKey.DemoApp),
        pkg = "dev.pocketagent.m0target",
        to = texts.text(TextKey.DemoTo),
        body = texts.text(TextKey.DemoBody),
        steps = listOf(
            texts.text(TextKey.DemoStepOpen),
            texts.text(TextKey.DemoStepFill),
            texts.text(TextKey.DemoStepSend),
        ),
    )

    /** The same plan with the approval step spelled out: the demo run shows the owner where it waits. */
    fun planWithApproval(texts: Texts): AgentPlan = plan(texts).copy(
        steps = listOf(
            texts.text(TextKey.DemoStepOpen),
            texts.text(TextKey.DemoStepFill),
            texts.text(TextKey.DemoStepApprove),
            texts.text(TextKey.DemoStepSend),
        ),
    )
}
