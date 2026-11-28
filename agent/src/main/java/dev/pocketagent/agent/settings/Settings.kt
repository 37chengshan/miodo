package dev.pocketagent.agent.settings

/**
 * M04: the app's own settings the owner may change by saying so.
 *
 * A **closed** set on purpose. The model proposes one of these ids; the runtime, not the model, decides what the
 * id means, what values it accepts and which store it reaches. An id outside this set can never reach a store,
 * because [SettingsJson] turns it into a question instead of a write.
 *
 * The first batch is names, appearance and the live preview rate: all local preferences with no outside effect.
 */
enum class SettingId(val wire: String) {
    /** The assistant's own name: 「你的名字就是澄闪了」. */
    AgentName("persona.agentName"),

    /** What the assistant calls the owner: 「以后叫我澄闪」. */
    OwnerName("persona.ownerName"),

    /** The appearance mode, spelled exactly like the appearance page's ids. */
    Theme("appearance.theme"),

    /** The live preview's target rate, in frames per second. */
    LiveFps("live.fps"),

    /**
     * M13a: the cat's little answers, on or off.
     *
     * A switch the owner can say (turn the cat's little answers off): the policy reads the same store the setting writes, so the
     * sentence and the page cannot disagree. The values are `on` / `off`, and nothing else — a delight is either
     * allowed or it is not.
     */
    DelightEnabled("delight.enabled"),

    // ---- M04b: the second batch, all existing stores ----
    /** Voice input: automatic, on-device only, or the configured cloud service. */
    AsrMode("asr.mode"),

    /** The cloud voice id (`stella`, `tide`). */
    TtsVoice("tts.voice"),

    /** Whether an unheard cloud voice may fall back to the phone's own voice. */
    TtsSystemFallback("tts.systemFallback"),

    /** Every action asks, or low-risk actions may be approved without the owner. */
    ApprovalMode("approval.mode"),

    /** Whether screen-derived sends show the recipient and text for review before sending. */
    ApprovalSendPreview("approval.sendPreview"),

    /** Where the next task runs by default: auto, virtual display only, or the owner's screen. */
    RunMode("device.runMode"),

    /** The live preview window outside the app. */
    LiveOverlay("live.overlay"),

    /** Keep the screen on while a task runs. */
    KeepAwake("device.keepAwake"),

    /** Mute the app being driven while a task runs in the background. */
    MuteTaskApp("device.muteTaskApp"),

    /** Whether a lost accessibility service is repaired automatically, or only after asking. */
    AccessibilityRepair("device.accessibilityRepair"),

    // ---- M-model: the model settings page's own choices, so a sentence can reach them too ----

    /**
     * Which model the main role uses, as `accountId:modelId`.
     *
     * The value names a stored account, so the runtime cannot validate it the way it validates a theme: the sentence
     * is checked against [dev.pocketagent.model.ModelSettingsController] when it is applied, which is the only
     * component that knows which accounts exist.
     */
    ModelMain("model.main"),

    /** The vision role: `off`, `main`, or `accountId:modelId`. A screenshot costs a call, so this defaults to off. */
    ModelVision("model.vision"),

    /**
     * The main model's first or second fallback, as `accountId:modelId`; an empty value clears that slot.
     *
     * Two ids rather than one list because a settings change is one value by construction (see [SettingChange]).
     */
    ModelFallback1("model.fallback1"),
    ModelFallback2("model.fallback2"),

    /** Whether a provider's model list is refreshed when it is a day old. Per-account, by account id. */
    ModelAutoRefresh("model.autoRefresh"),

    // ---- M5 (tt 11-28): thinking depth, auto-detected and selectable per model ----
    /**
     * The reasoning level for the main model in force: one of [ReasoningCatalog.GENERIC]'s wires, `none`, or
     * `budget:<n>` on a protocol whose levels are token budgets.
     *
     * The value is read back from the same store the model page writes ([ReasoningStore]), so a sentence and a chip
     * cannot disagree. An empty value restores the provider's own default (Mika's "send no field").
     */
    ReasoningLevel("model.reasoningLevel"),

    // ---- M9: what the tasks have cost ----
    /**
     * The tokens today and over the last seven days, read-only.
     *
     * `get` only: a write is refused as [SettingProblem.PolicyLocked], because a number the owner said out loud is not
     * a bill. The settings page and a person asking "how much have I used today" read the same answer.
     */
    UsageSummary("usage.summary");

    /**
     * The value this id stores, after the normalisation every writer shares, or null when the value is not one
     * this id accepts. An empty name is the deliberate "clear, go back to the default"; no other id has a clear.
     *
     * Normalisation is here rather than in the adapter so two stores (the chat path and the settings page) cannot
     * disagree about what "a valid name" is.
     */
    fun normalize(raw: String): String? = when (this) {
        AgentName, OwnerName -> normalizeName(raw)
        Theme -> raw.trim().lowercase().takeIf { it in THEMES }
        LiveFps -> raw.trim().takeIf { it in FPS }
        DelightEnabled -> when (raw.trim().lowercase()) {
            "on", "true" -> "on"
            "off", "false" -> "off"
            else -> null
        }
        AsrMode -> canonical(raw, ASR_MODES) { it == "on_device" || it == "on-device" }
        TtsVoice -> canonical(raw, TTS_VOICES)
        ApprovalMode -> canonical(raw, APPROVAL_MODES) { it == "hands-off" }
        RunMode -> canonical(raw, RUN_MODES) { it == "virtual-only" }
        AccessibilityRepair -> canonical(raw, REPAIR_CONSENTS) { it == "ask-first" }
        // A model id can contain ':' and '/', so these are validated by shape only here — whether the account and the
        // model exist is the controller's question, and it answers with its own problem.
        ModelMain -> ModelRefShape.normalizeMain(raw)
        ModelVision -> RoleChoiceShape.normalize(raw)
        ModelFallback1, ModelFallback2 -> if (raw.isBlank()) "" else ModelRefShape.normalizePair(raw)
        ModelAutoRefresh -> when (raw.trim().lowercase()) {
            "on", "true" -> "on"
            "off", "false" -> "off"
            else -> null
        }
        // M5: a level is a level here, not a protocol decision — the store validates against the protocol in force, so
        // this only refuses what no protocol can carry at all.
        ReasoningLevel -> reasoningLevel(raw)
        // Read-only by construction; a write is refused before it reaches here.
        UsageSummary -> null
        // Booleans are stored as the same two words everywhere; "yes"/"no" would be a third spelling of a
        // switch, and a model that writes one is asking the runtime to guess.
        TtsSystemFallback, ApprovalSendPreview, LiveOverlay, KeepAwake, MuteTaskApp ->
            raw.trim().lowercase().takeIf { it == "true" || it == "false" }
    }

    companion object {
        /** The same limit the naming card uses (`MAX_NAME` in the app). */
        const val NAME_MAX = 20

        val THEMES: List<String> = listOf("system", "light", "dark")

        /** The live preview's existing choices: 30 / 60 / 90 / 120. The phone's own refresh rate caps them. */
        val FPS: List<String> = listOf("30", "60", "90", "120")

        val ASR_MODES: List<String> = listOf("auto", "offline", "cloud")
        val TTS_VOICES: List<String> = listOf("stella", "tide")
        val APPROVAL_MODES: List<String> = listOf("every", "hands_off")
        val RUN_MODES: List<String> = listOf("auto", "virtual_only", "foreground")
        val REPAIR_CONSENTS: List<String> = listOf("ask_first", "allowed")

        fun ofWire(value: String?): SettingId? = entries.firstOrNull { it.wire == value }

        /** The model-setting ids, so an adapter can route them together rather than by a second list. */
        val MODEL: List<SettingId> = listOf(ModelMain, ModelVision, ModelFallback1, ModelFallback2, ModelAutoRefresh)

        /**
         * One spelling for a closed value set: lowercase, trimmed, with a single stated alias (the hyphenated
         * form a person writes). Anything else is null, which the parser turns into a question.
         */
        private fun canonical(raw: String, values: List<String>, alias: (String) -> Boolean = { false }): String? {
            val trimmed = raw.trim().lowercase()
            if (trimmed in values) return trimmed
            if (alias(trimmed)) return values.first { value -> value.replace('_', '-') == trimmed }
            return null
        }

        /**
         * A reasoning level, in the one form every writer shares ([ReasoningCatalog.normalize]).
         *
         * An empty string is the deliberate "restore the provider's default" (no field is sent). `none` and a
         * `budget:<n>` are accepted here because whether they suit the model is the *store's* answer, computed against
         * the protocol in force; refusing a budget for an effort provider belongs there, where the provider is known.
         */
        private fun reasoningLevel(raw: String): String? {
            val clean = raw.trim().lowercase()
            if (clean.isEmpty()) return ""
            if (clean == "none") return clean
            if (clean.startsWith("budget:")) return dev.pocketagent.model.ReasoningCatalog.budgetOf(clean)?.let {
                dev.pocketagent.model.ReasoningCatalog.budgetWire(it)
            }
            return clean.takeIf { it in dev.pocketagent.model.ReasoningCatalog.GENERIC }
        }

        private fun normalizeName(raw: String): String? {
            val trimmed = raw.trim()
            // Control characters are refused rather than stripped: a name that needs invisible characters to
            // look right is a paste accident, and silently keeping a cleaned version is the kind of guess the
            // parser is not allowed to make.
            if (trimmed.any { it.isISOControl() }) return null
            val normalized = java.text.Normalizer.normalize(trimmed, java.text.Normalizer.Form.NFC).trim()
            if (normalized.any { it.isISOControl() }) return null
            if (normalized.length > NAME_MAX) return null
            return normalized
        }
    }
}

/**
 * One change the owner explicitly asked for, with its already-normalized value.
 *
 * `value` empty means "clear that setting back to the default"; only the name ids accept it (see [SettingId]).
 */
data class SettingChange(val id: SettingId, val value: String) {
    val clears: Boolean get() = value.isEmpty()
}

/** Why a settings proposal could not be carried out as it arrived. */
enum class SettingProblem {
    UnknownSetting,
    UnknownPage,
    InvalidValue,
    MissingValue,
    BadShape,
    TooManyIds,

    /**
     * The change is not the owner's to make by sentence: this app's own policy keeps it on, and a sentence
     * cannot turn it off (send-derived previews always ask).
     */
    PolicyLocked,
}

/**
 * A page that belongs to Android, not to this app: the only way to change it is the system's own screen.
 *
 * M04b: the overlay switch needs "display over other apps", which no app may grant itself.
 */
enum class SystemPage(val wire: String) {
    OverlayPermission("overlay");

    companion object {
        fun ofWire(value: String?): SystemPage? = entries.firstOrNull { it.wire == value }
    }
}

/** The pages the settings tools may navigate to. Navigation only: the page itself does the work. */
enum class SettingsPage(val wire: String) {
    Model("model"),
    Voice("voice"),
    Pairing("pairing"),
    Approval("approval"),
    Appearance("appearance"),
    Schedules("schedules"),
    Shortcuts("shortcuts"),
    Live("live"),
    // M04b: pages the second batch navigates to when the owner has to act there.
    Care("care"),
    RunMode("runmode");

    companion object {
        fun ofWire(value: String?): SettingsPage? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * What the planner's `settings` object asked for, after the runtime's own validation.
 *
 * [Clarify] is a first-class outcome rather than an exception: an unknown id or an impossible value is the
 * owner's sentence not being specific enough, and the honest answer is one question — never a guess at a value.
 */
sealed interface SettingsRequest {
    data class Set(val change: SettingChange) : SettingsRequest
    // Fully qualified: inside SettingsRequest, the unqualified `Set` is this interface's own `Set` proposal.
    data class Get(val ids: kotlin.collections.Set<SettingId>) : SettingsRequest
    data class Open(val page: SettingsPage) : SettingsRequest
    data class Clarify(val problem: SettingProblem) : SettingsRequest
}

/** The result of a write that has already been read back. */
sealed interface SettingWriteResult {
    data class Written(val value: String) : SettingWriteResult
    data class Failed(val problem: SettingProblem) : SettingWriteResult
    /**
     * Nothing was written: the owner has to make this change where they can see what it means.
     *
     * [page] is one of this app's settings pages, [systemPage] is Android's own screen. The session opens the
     * target and says why, never pretending the sentence changed it.
     */
    data class NeedsOwner(
        val page: SettingsPage? = null,
        val systemPage: SystemPage? = null,
    ) : SettingWriteResult
}

/**
 * Where settings live. The engine speaks this interface; the app supplies its SharedPreferences-backed adapter.
 *
 * [write] must read the value back before answering: a store that silently kept the old value is a failed write,
 * not a success the owner was told about.
 */
interface SettingsPort {
    fun read(ids: Set<SettingId>): Map<SettingId, String?>
    fun write(change: SettingChange): SettingWriteResult
    fun open(page: SettingsPage)

    /** Open a system screen whose switch this app cannot flip (the overlay grant, today). */
    fun openSystem(page: SystemPage)
}

/**
 * Where the sentence being planned came from.
 *
 * Only [Owner] — something the owner typed or said in this run — may change a setting. A line replayed from the
 * queue, or a goal a schedule fired, is not a fresh request: the owner is not looking at it now, and a change
 * made there would tell them about something they never asked for at that moment.
 */
enum class OwnerInputOrigin { Owner, Queue, Schedule }

/**
 * The wire shape of a model choice, validated by *shape* only.
 *
 * Deliberately not a store: whether the account and model exist is [dev.pocketagent.model.ModelSettingsController]'s
 * question, and it answers with a typed problem. What this half must catch is a sentence that could never be meant —
 * a name with no separator, an empty model, a control character — so the model is never asked to try again for
 * something no store would accept.
 */
object ModelRefShape {

    /** `accountId:modelId`, with a non-empty model that may itself contain ':' or '/'. */
    fun normalizePair(raw: String): String? {
        val text = raw.trim()
        if (text.any { it.isISOControl() }) return null
        val at = text.indexOf(':')
        if (at <= 0 || at == text.length - 1) return null
        val account = text.substring(0, at).trim()
        val model = text.substring(at + 1).trim()
        if (account.isEmpty() || model.isEmpty()) return null
        return "$account:$model"
    }

    /** The main role's value: a pair. "off" is not a thing a run can be made with. */
    fun normalizeMain(raw: String): String? = normalizePair(raw)
}

/** The vision role's three answers, in the words a sentence uses. */
object RoleChoiceShape {

    /** `off`, `main` / `same`, or a pair. */
    fun normalize(raw: String): String? = when (raw.trim().lowercase()) {
        "off", "none", "关", "关闭" -> "off" // i18n-allow: recognised owner inputs
        "main", "same", "同主模型", "跟主模型一样" -> "main" // i18n-allow: recognised owner inputs
        else -> ModelRefShape.normalizePair(raw)
    }
}
