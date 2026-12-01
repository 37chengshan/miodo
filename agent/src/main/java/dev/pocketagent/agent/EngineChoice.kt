package dev.pocketagent.agent

/**
 * F5-B: which loop drives a run.
 *
 * The decision is taken **once per task**, when the send starts, and stored on the session exactly like
 * [RunMode] (`activeRunMode`): a preference changed mid-run cannot move a task from one loop to the other, because
 * the running task never reads the preference again. That is the same rule the plan sets for the display mode, and
 * for the same reason — two loops behind one flag that can flip mid-run is two engines driving one screen.
 *
 * [Old] is the default and the only value a release build can produce: the preference reader lives in the debug entry
 * (`F5bEnginePref`), and the host passes `{ Old }` when it is not debuggable. Nothing in `:agent` reads an Intent, a
 * system property or a preference — a release APK has no way to ask for Mika.
 */
enum class EngineChoice {
    /** The loop that shipped before Mika: `DisplayRun` + `DisplayAgentLoop`. */
    Old,

    /** Mika's `AgentLoop`, through [dev.pocketagent.agent.mika.MikaRun] and the host's gate. */
    Mika;

    companion object {
        /** Default engine for single-entry fast execution. */
        val DEFAULT: EngineChoice = Mika
    }
}
