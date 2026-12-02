package dev.pocketagent.appui

import android.content.Context
import androidx.annotation.StringRes
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.m0c.AppLocale
import dev.pocketagent.m0c.M0cService
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** What the floating ball does for one moment of a task. */
internal sealed interface BallMove {
    /** [step] null: the task waits for the owner and has no step worth naming. */
    data class Show(val step: String?, val needsYou: Boolean) : BallMove
    data class Finish(val ok: Boolean, @param:StringRes val text: Int) : BallMove
    data object Hide : BallMove
    data object Keep : BallMove
}

/** [up]: the ball is out. A finished task keeps it only if it was out: a task the owner watched in the app needs no word. */
internal fun ballMove(task: Row.Task?, actual: ScreenActual, inApp: Boolean, up: Boolean, waiting: Boolean = false): BallMove {
    val active = task != null && (task.state == TaskState.Running || task.state == TaskState.NeedsYou || task.state == TaskState.YourTurn)
    return when {
        active && actual == ScreenActual.Main && !inApp -> {
            val needsYou = waiting || task.state != TaskState.Running
            val now = task.steps.lastOrNull { it.state != StepState.Done } ?: task.steps.lastOrNull()
            BallMove.Show(if (needsYou) null else now?.text ?: task.title, needsYou)
        }
        !up -> BallMove.Keep
        inApp || actual == ScreenActual.Virtual || task == null -> BallMove.Hide
        // The screen is given back a moment before the task's last state arrives.
        active -> BallMove.Keep
        else -> when (task.state) {
            TaskState.Done -> BallMove.Finish(true, R.string.ball_done)
            TaskState.Stopped -> BallMove.Finish(false, R.string.ball_stopped)
            else -> BallMove.Finish(false, R.string.ball_failed)
        }
    }
}

/**
 * A task on the owner's own screen, while they are out of the app: the accessibility ball says which step it is on
 * and stops it. It needs no extra permission: such a task cannot run without the service that draws the ball.
 */
class MainScreenBall(private val app: Context) {
    private var up = false

    fun bind(session: AgentSession, shown: StateFlow<Boolean>) {
        MainScope().launch { shown.collect { inApp -> if (inApp) CapsuleHostCoordinator.ownerInApp() } }
        MainScope().launch {
            combine(session.state, session.screenStatus, shown, session.waitingForOwner) { ui, screen, inApp, owner ->
                val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
                Triple(task, screen.actual, ballMove(task, screen.actual, inApp, up, waiting = owner != null))
            }.collect { (task, _, move) ->
                val service = M0cService.instance ?: return@collect
                val ball = service.capsuleUi
                val ctx = AppLocale.context(app)
                when (move) {
                    is BallMove.Show -> {
                        up = true
                        val stepText = move.step ?: ctx.getString(R.string.ball_needs_you)
                        if (task != null) {
                            CapsuleHostCoordinator.publishRunning(CapsuleHostCoordinator.Source.Main, task, stepText, move.needsYou)
                        }
                        ball.showStep(stepText, move.needsYou) { session.stop() }
                    }
                    is BallMove.Finish -> {
                        up = false
                        val msg = ctx.getString(move.text)
                        CapsuleHostCoordinator.publishFinish(CapsuleHostCoordinator.Source.Main, move.ok, msg)
                        ball.finishStep(move.ok, msg)
                    }
                    BallMove.Hide -> {
                        up = false
                        CapsuleHostCoordinator.hide(CapsuleHostCoordinator.Source.Main)
                        ball.hideStep()
                    }
                    BallMove.Keep -> Unit
                }
            }
        }
    }
}
