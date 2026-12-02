package dev.pocketagent.agent

import dev.pocketagent.agent.AllowedApps

/**
 * Review #3 (b): which packages one run may start through `open_app`.
 *
 * A single-app plan has no approval card, so `approvedPackagesForThisRun` is null — and the old check read that as
 * "anything goes", letting the model put any installed app in front of the owner. The rule here is the plan's own
 * scope: its app, the apps its subtasks name, an app the owner named in the sentence, or the approved set when the
 * card exists. Everything else is a typed refusal, not a launch.
 */
object OpenAppPolicy {

    sealed interface Decision {
        data object Allow : Decision
        data class Refuse(val reason: String) : Decision
    }

    fun decide(
        pkg: String,
        planPkg: String,
        subtaskPkgs: Set<String>,
        approved: AllowedApps?,
        ownerNamed: Boolean,
        singleEntryDynamic: Boolean = false,
    ): Decision = when {
        pkg.isBlank() -> Decision.Refuse("blank_package")
        // The owner's card is the authorisation whenever it exists; a plan scope must not widen it.
        approved != null -> if (approved.allows(pkg)) Decision.Allow else Decision.Refuse("not_approved")
        pkg == planPkg -> Decision.Allow
        pkg in subtaskPkgs -> Decision.Allow
        ownerNamed -> Decision.Allow
        // Single-entry Mika runs bypass LlmPlanner, so tasks that imply an app without naming it (or
        // multi-app flows) enter AgentLoop with an empty planPkg; allow dynamic launch of non-blocked apps.
        singleEntryDynamic && planPkg.isBlank() && subtaskPkgs.isEmpty() -> Decision.Allow
        else -> Decision.Refuse("not_in_plan")
    }
}
