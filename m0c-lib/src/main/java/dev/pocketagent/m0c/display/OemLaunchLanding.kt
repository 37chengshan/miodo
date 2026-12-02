package dev.pocketagent.m0c.display

import dev.pocketagent.contracts.MAIN_DISPLAY_ID

/** Tracks the evidence that a vivo jump prompt, belonging to our launch, put a new task on main. */
internal class OemLaunchLanding(
    private val ownPackage: String,
    private val targetPackage: String,
    initialFront: String?,
    initialRoots: List<TaskMove.RootTask>?,
) {
    enum class MainLanding { Movable, Unverified, ForegroundChanged }

    private val priorTaskIds = initialRoots?.mapTo(HashSet()) { it.id }
    private var uninterrupted = initialFront == ownPackage
    private var sawPrompt = false

    /** Returns true for the first observed OEM prompt in this launch. */
    fun observe(front: String?): Boolean {
        if (!uninterrupted || front == null) return false
        if (front == VIVO_JUMP_PROMPT) {
            if (sawPrompt) return false
            sawPrompt = true
            return true
        }
        if (front != ownPackage && (front != targetPackage || !sawPrompt)) uninterrupted = false
        return false
    }

    fun escapedTask(front: String?, roots: List<TaskMove.RootTask>?): TaskMove.RootTask? {
        if (!uninterrupted || !sawPrompt || front != targetPackage || priorTaskIds == null) return null
        return roots?.singleOrNull {
            it.displayId == MAIN_DISPLAY_ID && it.pkg == targetPackage && it.id !in priorTaskIds
        }
    }

    fun mainLanding(front: String?, roots: List<TaskMove.RootTask>?): MainLanding = when {
        front != targetPackage -> MainLanding.ForegroundChanged
        escapedTask(front, roots) != null -> MainLanding.Movable
        else -> MainLanding.Unverified
    }

    private companion object {
        const val VIVO_JUMP_PROMPT = "com.vivo.appfilter"
    }
}
