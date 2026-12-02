package dev.pocketagent.m0c.display

import dev.pocketagent.contracts.MAIN_DISPLAY_ID

/** Tracks the evidence that a vivo jump prompt, belonging to our launch, put a new task on main. */
internal class OemLaunchLanding(
    private val ownPackage: String,
    private val targetPackage: String,
    initialFront: String?,
    initialRoots: List<TaskMove.RootTask>?,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class MainLanding { Movable, Unverified, ForegroundChanged }

    private val priorTaskIds = initialRoots?.mapTo(HashSet()) { it.id }
    private var uninterrupted = initialFront == ownPackage
    private var sawPrompt = false
    private var systemTransitionAt: Long? = null

    /** Returns true for the first observed OEM prompt in this launch. */
    fun observe(front: String?): Boolean {
        if (!uninterrupted || front == null) return false
        if (front == VIVO_JUMP_PROMPT) {
            systemTransitionAt = null
            if (sawPrompt) return false
            sawPrompt = true
            return true
        }
        val isSystemTransition = front in SYSTEM_TRANSITION_PACKAGES
        if (sawPrompt && (isSystemTransition || systemTransitionAt != null)) {
            val time = now()
            val startedAt = systemTransitionAt ?: time
            if (time - startedAt > SYSTEM_TRANSITION_MS) {
                uninterrupted = false
                return false
            }
            systemTransitionAt = startedAt.takeIf { isSystemTransition }
            if (isSystemTransition) return false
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
        const val SYSTEM_TRANSITION_MS = 300L
        val SYSTEM_TRANSITION_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.vivo.permissionmanager",
        )
    }
}
