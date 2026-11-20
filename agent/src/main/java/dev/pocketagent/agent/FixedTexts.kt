package dev.pocketagent.agent

/**
 * Fixed, English copy: the default for code that must not touch Android resources, and the reference the gate
 * test compares `values-en` against.
 *
 * English, not Chinese, on purpose: this is also the fallback when nothing has been injected, and a Chinese
 * sentence appearing on an English phone is the exact bug this task exists to prevent.
 */
object FixedTexts : Texts {

    override fun text(key: TextKey, vararg args: Any?): String = when (key) {
        TextKey.AutoApproved -> "Approved automatically: to ${args.getOrNull(0)}"
        TextKey.LoopNotReady -> "I cannot drive ${args.getOrNull(0)} yet. Nothing was opened."
        TextKey.PlanReadyApp -> "Opening ${args.getOrNull(0)} and working through what is on screen."
        TextKey.LoopDone -> "Done: ${args.getOrNull(0)}"
        TextKey.LoopAsk -> "I need you: ${args.getOrNull(0)}"
        TextKey.LoopHandedBack -> "I stopped: ${args.getOrNull(0)}"
        TextKey.LoopLaunchRefused -> "I did not open ${args.getOrNull(0)}: ${args.getOrNull(1)}"
        TextKey.VirtualFellBack -> "I could not open a hidden screen, so this task runs on yours."
        TextKey.VirtualUnavailable -> "I can only run this on a hidden screen, and I could not open one."
        TextKey.ReasonTurns -> "this task has used up its steps"
        TextKey.ReasonTime -> "this task has run out of time"
        TextKey.ReasonStranded -> "the screen stopped changing"
        TextKey.ReasonEngine -> "the phone would not carry out the step"
        TextKey.ReasonUncertain -> "I could not tell whether the last step happened, so I did not repeat it"
        TextKey.ReasonNoView -> "I could not read the screen of ${args.getOrNull(0)}"
        TextKey.ReasonDeclined -> "you didn’t allow it, so I didn’t do it"
        TextKey.ReasonNoLock -> "this phone has no screen lock, so I can’t check it’s you. Set a PIN and try again"
        TextKey.LoopStopped -> "Stopped."
        TextKey.StepTapped -> "Tapped “${args.getOrNull(0)}”"
        TextKey.StepTyped -> "Typed into “${args.getOrNull(0)}”"
        TextKey.StepScrolled -> "Scrolled"
        TextKey.StepWentBack -> "Went back"
        TextKey.RefusalNotInstalled -> "it is not installed on this phone"
        TextKey.RefusalNoLauncher -> "it has no app to open"
        TextKey.RefusalBlocked -> "it is on the list of apps I never touch (bank, wallet, password manager)"
        TextKey.UnsupportedPkg -> "I can only do this in the test app for now; ${args.getOrNull(0)} is not supported yet."
        TextKey.Busy -> "I am still working on the previous task. Wait for it or tap stop."
        TextKey.PlannerUnconfigured -> "No model is configured yet. Add one in settings and try again."
        TextKey.PlannerNetwork -> "I cannot reach the model service. Check the network and try again."
        TextKey.PlannerAuth -> "The model key is invalid. Save it again."
        TextKey.PlannerParse -> "I could not understand the model reply. Please try again."
        TextKey.PlannerRateLimited -> "The model service is busy or rate-limited. Try again shortly."
        TextKey.PlannerNoCredit -> "The model account is out of credit. Top it up with your provider, then try again."
        TextKey.EngineUnreachable -> "The engine is not responding. Check that accessibility and the engine are enabled."
        TextKey.BlockedApp -> "“${args.getOrNull(0)}” is a banking, payment or password app — I don’t work inside it."
        TextKey.Rejected -> "The engine rejected this task: ${args.getOrNull(0)}"
        TextKey.CommandNotDelivered -> "That action did not reach the engine. Check accessibility and try again."
        TextKey.TargetLaunchBlocked -> "Android blocked opening the target app. Allow Miodo to open windows in the background, then try again."
        TextKey.PlanReady -> "Opening ${args.getOrNull(0)} and sending this message to “${args.getOrNull(1)}”."
        TextKey.NotSent -> "This message was not sent."
        TextKey.TerminalSent -> "Sent."
        TextKey.TerminalStoppedNotDispatched -> "Stopped. This message was not sent."
        TextKey.TerminalStoppedUnknown -> "Stopped; whether it went out needs a human check."
        TextKey.TerminalNeedsYouNotDispatched -> "This message was not sent."
        TextKey.TerminalNeedsYouUnknown -> "A human has to confirm whether this message went out."
        TextKey.TerminalFailed -> "The task failed. This message was not sent."
        TextKey.TerminalUnknown -> "The task state is unknown; please confirm whether this message went out."
        TextKey.TerminalBodyEqualsHint ->
            "The body equals the field’s hint text, so the hint and the real content cannot be told apart safely. Sending was refused."
        TextKey.DemoTitle -> "Message the test recipient"
        TextKey.DemoApp -> "M0 Inbox"
        TextKey.DemoTo -> "test recipient"
        TextKey.DemoBody -> "Hi, this is a test message"
        TextKey.DemoStepOpen -> "Open M0 Inbox"
        TextKey.DemoStepFill -> "Type the message"
        TextKey.DemoStepApprove -> "Wait for approval"
        TextKey.DemoStepSend -> "Send"
        TextKey.DemoWorking -> "Sure, I’ll send this message."
        TextKey.DemoApproved -> "Sent to ${args.getOrNull(0)}."
        TextKey.DemoDenied -> "OK, that message was not sent."
    }
}
