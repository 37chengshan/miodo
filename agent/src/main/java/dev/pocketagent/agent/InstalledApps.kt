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
     * The phone's **actual** launcher packages (c13c K7).
     *
     * `NEVER_ADOPTED` hard-codes the AOSP ids, which is right on the emulator and wrong on the phone: vivo's HOME
     * handler is not `com.android.launcher3`, and adopting the owner's home screen means acting on the phone rather
     * than on a task's app. The session asks here instead of guessing.
     */
    fun homeHandlers(): Set<String> = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        context.packageManager.queryIntentActivities(intent, 0)
            // Settings answers HOME too (FallbackHome, priority -1000: the screen before the phone is unlocked). It
            // is an app a task drives, and a negative priority is how the platform marks "only when there is no launcher".
            .filter { it.priority >= 0 }
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * The enabled input methods (c13c K7), for the same reason as [homeHandlers]: an IME is drawn over the task and
     * a hard-coded Latin keyboard id is not the one a Chinese phone uses.
     */
    fun enabledInputMethods(): Set<String> = runCatching {
        val manager = context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        manager?.enabledInputMethodList?.map { it.packageName }?.toSet().orEmpty()
    }.getOrDefault(emptySet())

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

    fun resolveFromSentence(
        sentence: String,
        knowledge: dev.pocketagent.agent.knowledge.KnowledgeStore? = null,
    ): dev.pocketagent.agent.knowledge.AppNameResolver.Result? {
        if (sentence.isBlank()) return null
        return dev.pocketagent.agent.knowledge.AppNameResolver.resolveFromSentence(sentence, installed(), knowledge)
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
