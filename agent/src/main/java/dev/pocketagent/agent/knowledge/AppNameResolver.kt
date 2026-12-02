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

    /**
     * Extracts a single clearly-named installed app from a natural-language sentence without calling an LLM.
     *
     * Prefers the longest alias match so a specific app wins over a shorter prefix (e.g. WeCom over WeChat),
     * enforces ASCII word boundaries, and returns [Failure.NoSuchApp] when zero or multiple distinct apps match.
     */
    fun resolveFromSentence(
        sentence: String,
        installed: List<InstalledApp>,
        knowledge: KnowledgeStore? = null,
    ): Result {
        if (sentence.isBlank() || installed.isEmpty()) return Result.Unresolved(Failure.NoSuchApp)
        val exact = resolve(sentence, installed, knowledge)
        if (exact is Result.Resolved) return exact

        val byPkg = installed.associateBy { it.pkg }
        val foldedSentence = sentence.lowercase()
        val compactSentence = key(sentence)

        val candidates = LinkedHashMap<String, MutableSet<String>>()
        fun addAlias(pkg: String, raw: String) {
            if (pkg !in byPkg) return
            val trimmed = raw.trim()
            if (trimmed.length < 2) return
            candidates.getOrPut(pkg) { LinkedHashSet() }.add(trimmed)
        }

        installed.forEach { app -> addAlias(app.pkg, app.label) }
        KnownApps.all.forEach { app -> app.names.forEach { alias -> addAlias(app.pkg, alias) } }
        knowledge?.let { store ->
            installed.forEach { app ->
                store.byPackage(app.pkg)?.let { entry ->
                    addAlias(app.pkg, entry.display)
                    entry.aliases.forEach { alias -> addAlias(app.pkg, alias) }
                }
            }
        }

        data class Hit(val pkg: String, val aliasLen: Int)
        val hits = ArrayList<Hit>()
        for ((pkg, aliases) in candidates) {
            var bestLen = 0
            for (alias in aliases) {
                val compact = key(alias)
                if (matchesSentenceAlias(alias, foldedSentence, compactSentence) && compact.length > bestLen) {
                    bestLen = compact.length
                }
            }
            if (bestLen > 0) hits += Hit(pkg, bestLen)
        }
        if (hits.isEmpty()) return Result.Unresolved(Failure.NoSuchApp)
        val maxLen = hits.maxOf { it.aliasLen }
        val top = hits.filter { it.aliasLen == maxLen }
        if (top.size != 1 || (hits.size > 1 && hits.any { it.pkg != top[0].pkg && it.aliasLen >= maxLen - 1 })) {
            return Result.Unresolved(Failure.NoSuchApp)
        }
        val chosen = byPkg[top[0].pkg] ?: return Result.Unresolved(Failure.NoSuchApp)
        return Result.Resolved(chosen.pkg, chosen.label)
    }

    /**
     * Detects when [sentence] clearly asks to operate a single known app that is **not** installed on this phone.
     *
     * Returns `(pkg, displayName)` only when no installed app matched [resolveFromSentence], the sentence contains
     * an action/launch cue (so pure factual Q&A like "who founded WeChat?" is not misclassified), and exactly one
     * uninstalled known app matches unambiguously.
     */
    fun resolveMissingFromSentence(
        sentence: String,
        installed: List<InstalledApp>,
        knowledge: KnowledgeStore? = null,
    ): Pair<String, String>? {
        if (sentence.isBlank()) return null
        if (resolveFromSentence(sentence, installed, knowledge) is Result.Resolved) return null
        val foldedSentence = sentence.lowercase()
        val compactSentence = key(sentence)
        val hasActionCue = MISSING_APP_ACTION_CUES.any { cue ->
            if (cue.all { it.code < 128 }) {
                cue in foldedSentence
            } else {
                cue in compactSentence
            }
        }
        if (!hasActionCue) return null

        val installedPkgs = installed.mapTo(HashSet()) { it.pkg }
        val candidates = LinkedHashMap<String, MutableSet<String>>()
        fun addAlias(pkg: String, raw: String) {
            if (pkg in installedPkgs) return
            val trimmed = raw.trim()
            if (trimmed.length < 2) return
            candidates.getOrPut(pkg) { LinkedHashSet() }.add(trimmed)
        }
        KnownApps.all.forEach { app -> app.names.forEach { alias -> addAlias(app.pkg, alias) } }
        knowledge?.all()?.forEach { entry ->
            entry.packages.forEach { pkg ->
                addAlias(pkg, entry.display)
                entry.aliases.forEach { alias -> addAlias(pkg, alias) }
            }
        }

        data class Hit(val pkg: String, val aliasLen: Int)
        val hits = ArrayList<Hit>()
        for ((pkg, aliases) in candidates) {
            var bestLen = 0
            for (alias in aliases) {
                val compact = key(alias)
                if (matchesSentenceAlias(alias, foldedSentence, compactSentence) && compact.length > bestLen) {
                    bestLen = compact.length
                }
            }
            if (bestLen > 0) hits += Hit(pkg, bestLen)
        }
        if (hits.isEmpty()) return null
        val maxLen = hits.maxOf { it.aliasLen }
        val top = hits.filter { it.aliasLen == maxLen }
        if (top.size != 1 || (hits.size > 1 && hits.any { it.pkg != top[0].pkg && it.aliasLen >= maxLen - 1 })) {
            return null
        }
        val pkg = top[0].pkg
        val label = knownDisplayName(pkg, knowledge) ?: pkg
        return pkg to label
    }

    /** Friendly display name for a known package (even when not installed). */
    fun knownDisplayName(pkg: String, knowledge: KnowledgeStore? = null): String? {
        if (pkg.isBlank()) return null
        return knowledge?.byPackage(pkg)?.display?.takeIf { it.isNotBlank() }
            ?: KnownApps.all.firstOrNull { it.pkg == pkg }?.names?.firstOrNull()
    }

    /**
     * Checks whether [sentence] refers to [pkg] by package id, installed launcher label,
     * [KnownApps] alias, or [knowledge] alias while honoring ASCII word boundaries and generic-word guards.
     */
    fun sentenceNamesPackage(
        sentence: String,
        pkg: String,
        installed: List<InstalledApp>,
        knowledge: KnowledgeStore? = null,
    ): Boolean {
        if (sentence.isBlank() || pkg.isBlank()) return false
        if (sentence.contains(pkg, ignoreCase = true)) return true
        val foldedSentence = sentence.lowercase()
        val compactSentence = key(sentence)
        val aliases = LinkedHashSet<String>()
        fun addAlias(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.length >= 2) aliases.add(trimmed)
        }
        installed.filter { it.pkg == pkg }.forEach { addAlias(it.label) }
        KnownApps.all.firstOrNull { it.pkg == pkg }?.names?.forEach(::addAlias)
        knowledge?.byPackage(pkg)?.let { entry ->
            addAlias(entry.display)
            entry.aliases.forEach(::addAlias)
        }
        return aliases.any { alias -> matchesSentenceAlias(alias, foldedSentence, compactSentence) }
    }

    private fun matchesSentenceAlias(alias: String, foldedSentence: String, compactSentence: String): Boolean {
        val folded = alias.lowercase()
        val compact = key(alias)
        if (compact.length < 2) return false
        if (compact in GENERIC_SENTENCE_ALIASES && !matchesGenericAppReference(foldedSentence, compactSentence, compact)) {
            return false
        }
        return if (alias.all { it.code < 128 }) {
            matchesAsciiBoundary(foldedSentence, folded)
        } else {
            compact in compactSentence
        }
    }

    private fun matchesAsciiBoundary(sentence: String, token: String): Boolean {
        var idx = sentence.indexOf(token)
        while (idx >= 0) {
            val leftOk = idx == 0 || !sentence[idx - 1].isAsciiWordChar()
            val end = idx + token.length
            val rightOk = end >= sentence.length || !sentence[end].isAsciiWordChar()
            if (leftOk && rightOk) return true
            idx = sentence.indexOf(token, idx + 1)
        }
        return false
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

    private fun matchesGenericAppReference(
        sentence: String,
        compactSentence: String,
        alias: String,
    ): Boolean {
        if (alias !in GENERIC_SENTENCE_ALIASES) return true
        return GENERIC_PREFIXES.any { prefix ->
            "$prefix$alias" in sentence || (!prefix.all { it.code < 128 } && "$prefix$alias" in compactSentence)
        } || GENERIC_SUFFIXES.any { suffix ->
            "$alias$suffix" in sentence ||
                (!suffix.all { it.code < 128 } && "$alias$suffix" in compactSentence) ||
                (suffix == "app" && "$alias app" in sentence)
        }
    }

    private val GENERIC_SENTENCE_ALIASES = setOf(
        "设置", "設定", "settings", // i18n-allow: app name disambiguation token, never shown
        "浏览器", "browser", "相机", "camera", "相册", "日历", "calendar", "时钟", "clock", // i18n-allow: app name disambiguation token, never shown
        "短信", "电话", "邮件", "文件", "天气", "音乐", "视频", // i18n-allow: app name disambiguation token, never shown
    )

    private val GENERIC_PREFIXES = listOf(
        "打开", "进入", "去", "在", "系统", "手机", "open ", "in ", // i18n-allow: app name disambiguation token, never shown
    )

    private val GENERIC_SUFFIXES = listOf(
        "里", "中", "页面", "页", "应用", "app", // i18n-allow: app name disambiguation token, never shown
    )

    private val MISSING_APP_ACTION_CUES = listOf(
        "打开", "启动", "进入", "切到", "去", "在", "用", "从", "帮我", "查", "看", "搜", "发", "给", "买", "订", "找", "点", "登录", // i18n-allow: missing app intent cue, never shown
        "open ", "launch ", "check ", "search ", "send ", "buy ", "order ", "use ", "from ", "in ", "on ",
    )

    /** Whitespace and case do not distinguish two app names. */
    private fun key(s: String) = s.filterNot(Char::isWhitespace).lowercase()
}
