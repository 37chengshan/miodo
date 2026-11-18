package dev.pocketagent.agent

/** UI row model; mirrors appui's prototype types without depending on Compose. */
sealed interface Row {
    val id: Long

    data class User(override val id: Long, val text: String, val at: Long = System.currentTimeMillis()) : Row
    data class Assistant(override val id: Long, val text: String) : Row
    data class Task(
        override val id: Long,
        val title: String,
        val app: String,
        val pkg: String,
        val steps: List<Step>,
        val upcoming: List<String>,
        val state: TaskState,
        val startedAt: Long,
        val endedAt: Long? = null,
    ) : Row
}

enum class StepState { Done, Current, Waiting, Failed }
data class Step(val text: String, val state: StepState)

enum class TaskState { Running, NeedsYou, YourTurn, Done, Failed, Stopped }

sealed interface Waiting {
    /**
     * A send waiting for a human. [requestId] identifies *this* request, not its text: two sends to the
     * same person with the same body are still two decisions, and a confirmation given for one must
     * never be applied to the other.
     */
    data class Approve(
        val app: String,
        val to: String,
        val body: String,
        val requestId: Long = IDS.incrementAndGet(),
    ) : Waiting

    /** Process-local ids for pending approvals; unique per request for the life of the process. */
    private companion object {
        val IDS = java.util.concurrent.atomic.AtomicLong(0)
    }
    data object Handoff : Waiting
}

enum class Mood { Ready, Thinking, Working, Waiting, Done, Tripped }

data class AgentUiState(
    val rows: List<Row> = emptyList(),
    val mood: Mood = Mood.Ready,
    val thinking: Boolean = false,
    val waiting: Waiting? = null,
) {
    val started: Boolean get() = rows.isNotEmpty()
    val busy: Boolean
        get() = thinking || waiting != null ||
            // NeedsYou without a waiting card is a handoff the owner has dismissed: the engine is done, the field is free.
            (rows.lastOrNull { it is Row.Task } as? Row.Task)?.state == TaskState.Running
}

/** One planned task, produced by the planner and executed by M0-C. */
data class AgentPlan(
    val title: String,
    val app: String,
    val pkg: String,
    val to: String,
    val body: String,
    val steps: List<String>,
)

interface Planner {
    /** Blocking; called on an IO dispatcher. May throw PlannerUnavailable. */
    fun plan(userText: String, context: PlanContext): AgentPlan
}

data class PlanContext(val defaultPkg: String = "dev.pocketagent.m0target", val defaultApp: String = "M0 Inbox", val defaultTo: String = "测试收件人")

class PlannerUnavailable(message: String) : Exception(message)
