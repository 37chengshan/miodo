package dev.pocketagent.agent.knowledge

/**
 * Turns the name a person said into the package to open.
 *
 * This is Poki's `find_app` (INV-POKI #9) rebuilt for Android, and the failure it fixes is specific: the planner
 * used to write `pkg` itself, so a task about an app the model had never heard of produced a guessed package id
 * and the run failed at launch with "not installed" — an error that blames the phone for the planner's mistake.
 *
 * The order is deliberate:
 *
 *  1. **The phone's own list.** What is installed is what can be opened; a name that matches two installed apps
 *     is ambiguous and says so rather than picking one.
 *  2. **Known aliases** ([KnownApps]) for apps the knowledge base has no guide for.
 *  3. **The knowledge base's aliases** (36 apps, the ones with guides).
 *
 * An alias never overrides an installed app's own label: if the owner's phone calls something 抖音, that is what
 * 抖音 means, whatever a bundled table says.
 */
object AppNameResolver {

    /** What an installed app looks like to this resolver. */
    data class InstalledApp(val pkg: String, val label: String)

    /** Why a name could not be resolved. Each one is a different thing for the owner to do. */
    sealed interface Failure {
        /** Nothing on the phone, and no alias, matches what was said. */
        data object NoSuchApp : Failure

        /** Two installed apps answer to the name. Picking one would be a guess about the owner's data. */
        data class Ambiguous(val candidates: List<String>) : Failure

        /** The name maps to a known package that is not installed. */
        data class NotInstalled(val pkg: String) : Failure
    }

    sealed interface Result {
        data class Resolved(val pkg: String, val label: String?) : Result
        data class Unresolved(val reason: Failure) : Result
    }

    /**
     * Resolves [said] against what is installed.
     *
     * [knowledge] is optional so the resolver works before the catalogue is loaded, and so a test can supply a
     * two-entry store instead of 36 files.
     */
    fun resolve(
        said: String,
        installed: List<InstalledApp>,
        knowledge: KnowledgeStore? = null,
    ): Result {
        val q = key(said)
        if (q.isEmpty()) return Result.Unresolved(Failure.NoSuchApp)

        // 1. What the phone itself calls things. Exact label first, then "the label contains what was said" only
        //    when a single app matches — a substring hit on several apps is exactly the ambiguity that must not
        //    be resolved by picking the first one.
        val exact = installed.filter { key(it.label) == q }
        if (exact.size == 1) return Result.Resolved(exact[0].pkg, exact[0].label)
        if (exact.size > 1) return Result.Unresolved(Failure.Ambiguous(exact.map { it.pkg }))

        // One direction only: the phone's label may be longer than what was said ("微信" is enough for a label
        // "微信（工作）"), but a *longer* phrase must not match a shorter label — that is how 企业微信 would be
        // answered with plain 微信, and the task would run in an app the owner did not name.
        val byName = installed.filter { key(it.label).contains(q) && q.length >= 2 }
        if (byName.size == 1) return Result.Resolved(byName[0].pkg, byName[0].label)
        if (byName.size > 1) return Result.Unresolved(Failure.Ambiguous(byName.map { it.pkg }))

        // 2. Known aliases, then 3. the knowledge base's. Both are name tables; the difference is only which
        //    upstream they came from.
        val pkg = KnownApps.packageFor(said) ?: knowledge?.packageFor(said)
        if (pkg == null) return Result.Unresolved(Failure.NoSuchApp)
        val onPhone = installed.firstOrNull { it.pkg == pkg }
        return if (onPhone != null) {
            Result.Resolved(pkg, onPhone.label)
        } else {
            // A known app that is not installed is a different message from an unknown one: the owner can see
            // the name was understood, and the answer is "install it" rather than "which app?".
            Result.Unresolved(Failure.NotInstalled(pkg))
        }
    }

    /** Whitespace and case do not distinguish two app names. */
    private fun key(s: String) = s.filterNot(Char::isWhitespace).lowercase()
}
