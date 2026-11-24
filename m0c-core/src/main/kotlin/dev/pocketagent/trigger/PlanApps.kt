package dev.pocketagent.trigger

/*
 * TOOLS-1124 §3 — the plan editor's app picker, as data.
 *
 * Mika's editor has no app field: `PlanDraft` carries the sentence, and the model's own `schedule_task` names the app
 * inside it (core/src/main/kotlin/com/wangzan101/mika/core/trigger/PlanEditor.kt, Apache-2.0, commit 6408516c). A
 * plan created by hand has no sentence to read a package out of, so the page has to offer one — and the list it
 * offers has to be searchable in the two directions a person thinks in: the name they see and the id an advanced
 * user pastes.
 *
 * The matching rule lives here, in the pure module, for the reason `installedAppLines` does: the device layer knows
 * what is installed, and this file decides how a query finds it, so the rule is testable without a Context.
 */
object PlanApps {

    /** One installed app as the picker shows it. */
    data class App(val pkg: String, val label: String)

    /**
     * The apps matching [query], sorted by label.
     *
     * An empty query is the whole list, which is what a picker shows before the owner types. A query that matches
     * nothing answers nothing — never the whole list, because a fallback to "show all" reads as "this app exists".
     *
     * Both fields are searched case-insensitively: a label is display copy, so its case carries no meaning, and a
     * package id is typed from memory, where nobody recalls the capitals in `AlipayGphone`.
     */
    fun search(query: String, apps: List<App>): List<App> {
        val q = query.trim().lowercase()
        val matched = if (q.isEmpty()) apps else apps.filter {
            it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
        return matched.sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
    }

    /** The label for [pkg], or the package itself when the app is not in [apps] (uninstalled since the plan was made). */
    fun labelFor(pkg: String?, apps: List<App>): String? = when {
        pkg.isNullOrBlank() -> null
        else -> apps.firstOrNull { it.pkg == pkg }?.label ?: pkg
    }
}
