package dev.pocketagent.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo

/**
 * Answers [LaunchTarget]'s facts from the phone.
 *
 * Package visibility is limited to what the manifest declares (a MAIN/LAUNCHER intent filter), which is exactly
 * the set of apps a person can open. That matters for the refusal the owner sees: "not installed" here means
 * "you cannot open it", which is the honest answer for an app we are not allowed to see as well as for one that
 * is absent.
 */
class InstalledApps(private val context: Context) {

    /** Every app with a launcher icon, as the resolver wants them. */
    fun installed(): List<dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            context.packageManager.queryIntentActivities(intent, 0).mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching {
                    context.packageManager.getApplicationLabel(info.activityInfo.applicationInfo).toString()
                }.getOrDefault(pkg)
                dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp(pkg, label)
            }
        }.getOrDefault(emptyList())
    }

    /**
     * The package for the app the owner named, replacing the plan's guess.
     *
     * This is Poki's `find_app` rebuilt for Android (INV-POKI #9). The planner used to write `pkg` itself, and a
     * task about an app the model had never heard of produced a guessed id: the run then failed at launch with
     * "not installed", which blames the phone for the planner's mistake.
     *
     * Returns the plan unchanged when the owner named nothing, or when the name cannot be resolved — a plan that
     * already carries a working package must not be broken by a table that does not know the app.
     */
    fun resolveNamed(
        said: String,
        knowledge: dev.pocketagent.agent.knowledge.KnowledgeStore? = null,
    ): dev.pocketagent.agent.knowledge.AppNameResolver.Result? {
        if (said.isBlank()) return null
        return dev.pocketagent.agent.knowledge.AppNameResolver.resolve(said, installed(), knowledge)
    }

    /** Resolves the plan's app, or reports why it may not be opened. */
    fun resolve(pkg: String): Result {
        if (dev.pocketagent.engine.AppBlocklist.blocked(pkg)) {
            return Result.Refused(LaunchTarget.Refusal.BLOCKED)
        }
        if (pkg.isBlank()) return Result.Refused(LaunchTarget.Refusal.NOT_INSTALLED)
        val pm = context.packageManager
        val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        if (!installed) return Result.Refused(LaunchTarget.Refusal.NOT_INSTALLED)
        val launcher = launcherActivity(pkg)
            ?: return Result.Refused(LaunchTarget.Refusal.NO_LAUNCHER)
        val label = runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()
        return Result.Ready(LaunchTarget.Resolved(pkg, launcher, label))
    }

    /**
     * The activity a launcher starts for [pkg], as a fully qualified class name.
     *
     * Resolved from the launcher intent rather than by appending to the package id: many apps ship their entry
     * activity under a different name, and the inbox's own namespace differs from its application id.
     */
    private fun launcherActivity(pkg: String): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val best = runCatching {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrNull().orEmpty().firstOrNull { it.activityInfo.packageName == pkg }
        return best?.activityInfo?.let { info ->
            if (info.name.startsWith(".")) pkg + info.name else info.name
        }
    }

    sealed interface Result {
        data class Ready(val target: LaunchTarget.Resolved) : Result
        data class Refused(val reason: LaunchTarget.Refusal) : Result
    }
}
