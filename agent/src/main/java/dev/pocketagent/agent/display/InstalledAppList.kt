package dev.pocketagent.agent.display

import dev.pocketagent.agent.knowledge.AppNameResolver

/**
 * TOOLS-1124 §2: the installed apps, as a tool result.
 *
 * The prompt already carries the whole list (`LlmPlanner.installedAppLines`), which fixed C4/C6 for the *entry*
 * planner — the model no longer denies that 淘宝 is installed. The loop had no such list: a task that starts in one app
 * and needs to name another could only guess a package id, and a wrong id fails at launch with "not installed", which
 * blames the phone for the model's mistake.
 *
 * Two shapes of answer, because the two callers want different things:
 *  - **no query**: every app, `label = package` (the same line format the prompt uses, so the model has one shape to
 *    read), sorted by label so two turns produce identical bytes;
 *  - **a query**: the apps whose label or package contains it, capped — a search that dumps 300 lines is the whole
 *    list again with extra steps.
 */
object InstalledAppList {

    /** How many rows a query returns before the answer says it was cut. */
    const val QUERY_LIMIT = 20

    /**
     * The apps matching [query], as `label = package` lines and whether the list was cut.
     *
     * Pure, so the matching rule is testable without a Context: the device layer supplies what is installed
     * ([dev.pocketagent.agent.InstalledApps.installed]) and this decides what to show. An empty query is the whole
     * list, uncut — the model asked "what is installed", and a cap there would be the same lie C4 was.
     */
    fun render(query: String, apps: List<AppNameResolver.InstalledApp>): Result {
        val distinct = apps.distinctBy { it.pkg }
        val q = query.trim()
        if (q.isEmpty()) {
            return Result(
                lines = distinct.sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
                    .map { "${it.label} = ${it.pkg}" },
                total = distinct.size,
                truncated = false,
            )
        }
        val needle = q.lowercase()
        val matched = distinct
            .filter { it.label.lowercase().contains(needle) || it.pkg.lowercase().contains(needle) }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
        return Result(
            lines = matched.take(QUERY_LIMIT).map { "${it.label} = ${it.pkg}" },
            total = matched.size,
            truncated = matched.size > QUERY_LIMIT,
        )
    }

    /**
     * @param lines the `label = package` rows to show, in the order the prompt uses
     * @param total how many apps matched before the cap (the full count, so "showing 20 of 40" is answerable)
     * @param truncated whether [lines] was cut
     */
    data class Result(val lines: List<String>, val total: Int, val truncated: Boolean)
}
