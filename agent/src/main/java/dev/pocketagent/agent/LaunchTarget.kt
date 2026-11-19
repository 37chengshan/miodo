package dev.pocketagent.agent

import dev.pocketagent.engine.AppBlocklist

/**
 * Whether a plan's app may be opened, decided without touching the platform.
 *
 * The loop can drive any app the owner actually has, so "may I open this?" stopped being a package allowlist
 * and became a set of facts about the phone: the app is installed, it has something to launch, and it is not on
 * the blocklist. Every one of those is a refusal the owner reads, so each has its own reason rather than a
 * shared "no".
 *
 * What is deliberately *not* here: any judgement about which apps are appropriate. The blocklist is the only
 * policy, it lives in `AppBlocklist`, and this asks it rather than restating it.
 */
object LaunchTarget {

    /** What the plan named, resolved against what is installed. */
    data class Resolved(
        val pkg: String,
        val activity: String,
        val label: String?,
    )

    /** Why a plan's app may not be opened. Each maps to one sentence for the owner. */
    enum class Refusal {
        /** Nothing installed under that package id. */
        NOT_INSTALLED,

        /** Installed, but it has no launcher activity the agent could open. */
        NO_LAUNCHER,

        /** On the blocklist: banks, wallets, password managers. Nothing is opened at all. */
        BLOCKED,
    }

    /**
     * @param pkg the package the plan named
     * @param installed whether the package is installed and visible to us
     * @param launcherActivity its launcher activity, when it has one
     */
    fun check(pkg: String, installed: Boolean, launcherActivity: String?): Refusal? = when {
        // The blocklist is checked first: a blocked app must not even be resolved, because the fact that it is
        // installed is itself something the owner did not ask us to look at.
        AppBlocklist.blocked(pkg) -> Refusal.BLOCKED
        pkg.isBlank() || !installed -> Refusal.NOT_INSTALLED
        launcherActivity.isNullOrBlank() -> Refusal.NO_LAUNCHER
        else -> null
    }

    /** The resolved target, or null when [check] would refuse. */
    fun resolve(pkg: String, installed: Boolean, launcherActivity: String?, label: String?): Resolved? =
        if (check(pkg, installed, launcherActivity) != null) {
            null
        } else {
            Resolved(pkg, launcherActivity!!, label)
        }

    /**
     * The component a launch passes to the lease shell.
     *
     * The inbox is the one target whose class name cannot be appended to the package id: the app id is
     * `...appui.proto` while the code namespace is `...appui`, so a built name is a class that does not exist and
     * every launch fails with `Error type 3`.
     */
    fun component(resolved: Resolved): String = "${resolved.pkg}/${resolved.activity}"
}
