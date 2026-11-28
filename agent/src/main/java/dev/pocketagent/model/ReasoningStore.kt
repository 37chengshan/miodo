/*
 * Ported from wangzan101/Mika, app/src/main/java/com/wangzan101/mika/settings/ProviderStore.kt and
 * RolesSection (`roles.reasoningEffort(role)`), Apache-2.0, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763.
 * See NOTICE.
 *
 * What was taken: one place stores "the level chosen for a role", the choice is nullable (null = send no field, the
 * provider's own default), and the settings page reads the same store the request does.
 * What was rewritten: the key is (account, model, role) rather than a role alone, and there is a second value — the
 * owner's own level list per (account, model) — which Mika keeps as a UI-only constant.
 */
package dev.pocketagent.model

import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore

/**
 * The reasoning state for every model this app has a setting about.
 *
 * Three values, because they answer three questions:
 *
 *  - **the choice** is one level per (account, model, role): the main model, the vision model and each fallback take
 *    their own, and `null` means "send no field at all" — the provider's default, which is what every build before
 *    M5 sent. Keyed by role so a fallback answering a step does not inherit the main model's level.
 *  - **the manual ladder** is the owner's own list of levels for one (account, model). It outlives being picked and
 *    makes [ReasoningCatalog.detect] answer [ReasoningSource.Manual], so a gateway that declared nothing still gets
 *    a ladder its owner chose.
 *  - **the restored marker** is not stored: clearing either value by hand is exactly "restore auto-detection".
 *
 * ## Keys
 *
 * All in the [ModelConfigStore] prefs file, so a model setting has one home. `A`, `P` and `M` are the escaped
 * account/model strings: `%`, `|` and `/` are percent-escaped, since a gateway may name a model `org/model:latest`
 * and an account id may hold a slash too.
 *
 * | key | value | why |
 * |---|---|---|
 * | `thinking_depth` | `Fast`/`Standard`/`Deep` | the existing three-way shortcut; M5 keeps it working |
 * | `reasoning_level:A\|M\|role` | a [ReasoningCatalog.normalize] value, e.g. `high` or `budget:8192` | the chosen level |
 * | `reasoning_custom:A\|M` | levels joined by `|` | the owner's own ladder for that model |
 * | `reasoning_refs` | `A\|M` pairs joined by `,` | one row per model, so a reset needs no file listing |
 *
 * A read is a handful of `SharedPreferences.getString`s, not a file read: the planner asks for one pair per call.
 * Values are normalised on the way out as well as in, so a hand-edited file cannot produce a level this build would
 * never have written.
 */
class ReasoningStore(private val store: KeyValueStore) {

    // ---- the chosen level, per role -------------------------------------------------------------

    /** The chosen level for [ref] in [role], or null when the provider's own default applies. */
    fun level(ref: ModelRef, role: ReasoningRole = ReasoningRole.Main): String? =
        store.get(levelKey(ref, role))?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Stores (or clears, when [wire] is null or blank) the level for [ref] in [role].
     *
     * A blank or `null` [wire] is "restore auto": no field is sent, which is the provider's own default. The value is
     * expected to be normalised already ([ReasoningCatalog.normalize]); a caller that skips that gets the raw text
     * back, so a bad write is visible rather than silently rewritten into a different level.
     *
     * @return true when it reads back as what was written.
     */
    fun setLevel(ref: ModelRef, role: ReasoningRole = ReasoningRole.Main, wire: String?): Boolean {
        val clean = wire?.trim()?.takeIf { it.isNotEmpty() }
        val key = levelKey(ref, role)
        val ok = if (clean == null) store.remove(key) else store.put(key, clean)
        if (ok && clean != null) addRef(ref)
        if (ok && clean == null && !hasAnyEntry(ref)) removeRef(ref)
        return ok && level(ref, role) == clean
    }

    /** Every role's chosen level for [ref], with only the roles that have one. */
    fun levels(ref: ModelRef): Map<ReasoningRole, String> =
        ReasoningRole.entries.mapNotNull { role -> level(ref, role)?.let { role to it } }.toMap()

    /** Forgets every role's choice for [ref]; the manual ladder is a separate value with its own clear. */
    fun forgetLevels(ref: ModelRef): Boolean =
        ReasoningRole.entries.fold(true) { ok, role -> store.remove(levelKey(ref, role)) && ok }

    // ---- the owner's own ladder, per model -----------------------------------------------------

    /** The owner's own ladder for [ref], or null when they never typed one. */
    fun custom(ref: ModelRef): List<String>? =
        store.get(customKey(ref))?.split(SEPARATOR_LEVEL)?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }

    /**
     * Stores the owner's ladder for [ref]; an empty list removes it, which is "restore auto-detection".
     *
     * The caller validates first ([ReasoningLadder.validate]); this only refuses values that cannot be stored at all.
     *
     * @return true when it reads back as what was written.
     */
    fun setCustom(ref: ModelRef, levels: List<String>): Boolean {
        val clean = levels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val key = customKey(ref)
        val ok = if (clean.isEmpty()) store.remove(key) else store.put(key, clean.joinToString(SEPARATOR_LEVEL))
        if (ok && clean.isNotEmpty()) addRef(ref)
        if (ok && clean.isEmpty() && !hasAnyEntry(ref)) removeRef(ref)
        return ok && custom(ref) == clean.takeIf { it.isNotEmpty() }
    }

    /** True when the owner typed their own ladder for [ref]. */
    fun hasCustom(ref: ModelRef): Boolean = custom(ref) != null

    /**
     * Validates and stores one level for [ref] in [role], which is what both the settings sentence and the model page
     * do — one implementation, so a level the page accepts cannot be refused by the sentence or the reverse.
     *
     * A blank or `null` [wire] is "restore the provider's default" (no field sent), and `none` is a level every
     * protocol can switch thinking off with, so both are stored as they arrive. Anything else is checked against the
     * protocol [provider]/[model] actually speaks: an effort field does not take a number, and a budget has a
     * documented range.
     *
     * @return the value stored, or the problem that refused it.
     */
    fun writeLevel(
        ref: ModelRef,
        role: ReasoningRole,
        wire: String?,
        provider: String,
        model: String,
        hints: ReasoningHints? = null,
    ): LevelWrite {
        val clean = wire?.trim()?.takeIf { it.isNotEmpty() }
        if (clean == null) {
            return if (setLevel(ref, role, null)) LevelWrite.Written("") else LevelWrite.Refused(ReasoningProblem.UnknownLevel)
        }
        if (clean.lowercase() == ReasoningOptions.OFF) {
            return if (setLevel(ref, role, clean.lowercase())) {
                LevelWrite.Written(clean.lowercase())
            } else {
                LevelWrite.Refused(ReasoningProblem.UnknownLevel)
            }
        }
        val checked = when (val ladder = ReasoningLadder.validate(provider, model, listOf(clean), hints)) {
            is ReasoningLadder.Checked.Refused -> return LevelWrite.Refused(ladder.problem)
            is ReasoningLadder.Checked.Ok -> ladder.levels.single()
        }
        return if (setLevel(ref, role, checked)) LevelWrite.Written(checked) else LevelWrite.Refused(ReasoningProblem.UnknownLevel)
    }

    /** The result of [writeLevel]: the stored value, or the rule that refused it. */
    sealed interface LevelWrite {
        data class Written(val value: String) : LevelWrite

        data class Refused(val problem: ReasoningProblem) : LevelWrite
    }

    // ---- the index, so a reset finds every key without listing the prefs file ---------------------

    /**
     * Every (account, model) pair this store has an entry for, in the order first written, with a pair that has
     * neither a level nor a ladder filtered out (a hand-cleared key leaves an index entry behind).
     */
    fun refs(): List<ModelRef> =
        (store.get(KEY_REFS) ?: "").split(SEPARATOR_REF).filter { it.isNotBlank() }.mapNotNull(::parseRef)
            .filter(::hasAnyEntry)

    /** Forgets every level and ladder this store wrote (a store reset; the settings page's "restore everything"). */
    fun forget(): Boolean {
        var ok = true
        for (ref in refs()) {
            ok = forgetLevels(ref) && ok
            ok = store.remove(customKey(ref)) && ok
        }
        return store.remove(KEY_REFS) && ok
    }

    fun levelKey(ref: ModelRef, role: ReasoningRole): String =
        "$KEY_LEVEL_PREFIX${escape(ref.accountId)}$SEPARATOR_ID${escape(ref.modelId)}$SEPARATOR_ID${role.wire}"

    fun customKey(ref: ModelRef): String =
        "$KEY_CUSTOM_PREFIX${escape(ref.accountId)}$SEPARATOR_ID${escape(ref.modelId)}"

    private fun hasAnyEntry(ref: ModelRef): Boolean =
        custom(ref) != null || ReasoningRole.entries.any { level(ref, it) != null }

    private fun addRef(ref: ModelRef) {
        val id = refId(ref)
        val current = refIdList()
        if (id !in current) store.put(KEY_REFS, (current + id).joinToString(SEPARATOR_REF))
    }

    private fun removeRef(ref: ModelRef) {
        val id = refId(ref)
        val current = refIdList()
        if (id in current) store.put(KEY_REFS, (current - id).joinToString(SEPARATOR_REF))
    }

    private fun refId(ref: ModelRef): String = "${escape(ref.accountId)}$SEPARATOR_ID${escape(ref.modelId)}"

    private fun refIdList(): List<String> =
        store.get(KEY_REFS)?.split(SEPARATOR_REF)?.filter { it.isNotBlank() }.orEmpty()

    private fun parseRef(raw: String): ModelRef? {
        val at = raw.indexOf(SEPARATOR_ID)
        if (at <= 0) return null
        val account = unescape(raw.substring(0, at))
        val model = unescape(raw.substring(at + 1))
        return if (account.isEmpty() || model.isEmpty()) null else ModelRef(account, model)
    }

    companion object {
        /**
         * The app's own store: the prefs file [ModelConfigStore] already owns, so a level has one home.
         *
         * A named entry point rather than each caller building one, because a second file for the same key would be
         * two answers to one question — which is the defect this whole change is about.
         */
        fun forApp(context: android.content.Context): ReasoningStore = ReasoningStore(
            PrefsKeyValueStore(
                context.applicationContext.getSharedPreferences(ModelConfigStore.PREFS, android.content.Context.MODE_PRIVATE),
            ),
        )

        /** The chosen level for one (ref, role); suffix is `|account|model|role` after escaping. */
        const val KEY_LEVEL_PREFIX = "reasoning_level"

        /** The owner's own ladder for one ref. */
        const val KEY_CUSTOM_PREFIX = "reasoning_custom"

        /** Every ref with an entry. */
        const val KEY_REFS = "reasoning_refs"

        /** Separates the ids inside one key (`account|model|role`); ids are escaped, so it is unambiguous. */
        const val SEPARATOR_ID = "|"

        /** Separates the levels inside one value. */
        const val SEPARATOR_LEVEL = "|"

        /** Separates the refs in [KEY_REFS]; a ref itself is `account|model`. */
        const val SEPARATOR_REF = ","

        /** Ids are free text, so the four characters that could make a key ambiguous are percent-escaped. */
        internal fun escape(raw: String): String = raw
            .replace("%", "%25")
            .replace(SEPARATOR_ID, "%7C")
            .replace(SEPARATOR_REF, "%2C")
            .replace("/", "%2F")

        internal fun unescape(raw: String): String = raw
            .replace("%2F", "/")
            .replace("%2C", SEPARATOR_REF)
            .replace("%7C", SEPARATOR_ID)
            .replace("%25", "%")
    }
}
