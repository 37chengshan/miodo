package dev.pocketagent.agent.mika

/**
 * F5C item 5: the loop's real turn and attempt, for every trace row one run writes.
 *
 * `EngineSession.mikaRunFactory` used to hand [MikaChatModel] a constant `MikaRunContext(turn = 0, attempt = 1)`,
 * because the model is built before the run exists. Every row of a twelve-step dress rehearsal therefore said
 * turn 0, and a reader could not tell which step a slow call belonged to — the thing the trace file exists for
 * (attempt 4 of the F7 emulator run: nineteen rows, all `turn=0`).
 *
 * The missing piece is only a join: the loop is built inside [MikaRun] and the model outside it, so the run
 * publishes the loop's own state here ([bind]) and the model asks here for its row's coordinates ([context]).
 * Read on the loop's coroutine, so the step is the one being worked on.
 *
 * [attempt] is counted here rather than sampled from the loop: Mika's `ModelCaller` retries a failed call inside
 * one step and does not tell the model which try it is, so the only fact available at the adapter is "this is the
 * nth call at step N". That is exactly the meaning the trace's `attempt` has for one run.
 */
class MikaTurnSource(private val runId: String, private val turnOffset: Int = 0) {

    /** The loop's state, published by [MikaRun] once it has built the loop; null before then. */
    @Volatile
    private var read: (() -> com.wangzan101.mika.core.agent.TaskState)? = null

    private var lastTurn = Int.MIN_VALUE
    private var attemptsAtTurn = 0

    /** Called once, by the run, with a reader of the loop's own state. */
    fun bind(read: () -> com.wangzan101.mika.core.agent.TaskState) {
        this.read = read
    }

    /**
     * The coordinates of the call being made now.
     *
     * The loop publishes `Running(step)` before each step's model call, which is the number the trace wants. A call
     * that arrives while the state is anything but `Running` (a closeout the loop already counted, a first call
     * before any step) keeps the last step seen rather than inventing one; with none seen yet, step 1 of 1.
     */
    fun context(phase: String = "screen"): MikaRunContext = synchronized(this) {
        val state = runCatching { read?.invoke() }.getOrNull()
        val running = (state as? com.wangzan101.mika.core.agent.TaskState.Running)?.step
        val turn = running ?: lastTurn.takeIf { it > 0 } ?: 1
        if (turn != lastTurn) {
            lastTurn = turn
            attemptsAtTurn = 0
        }
        attemptsAtTurn++
        MikaRunContext(runId = runId, turn = turnOffset + turn, phase = phase, attempt = attemptsAtTurn)
    }
}
