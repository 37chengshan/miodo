package dev.pocketagent.appui.settings

import android.content.Context
import android.net.Uri
import android.provider.Settings
import dev.pocketagent.agent.settings.SettingChange
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingProblem
import dev.pocketagent.agent.settings.SettingWriteResult
import dev.pocketagent.agent.settings.SettingsPage
import dev.pocketagent.agent.settings.SettingsPort
import dev.pocketagent.agent.settings.SystemPage
import dev.pocketagent.agent.RunMode
import dev.pocketagent.appui.LiveOverlay
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.AppearancePrefs
import dev.pocketagent.appui.mascot.DelightPrefs
import dev.pocketagent.appui.ui.LiveFpsPref
import dev.pocketagent.appui.ui.RunModePref
import dev.pocketagent.m0c.HandsOffPref
import dev.pocketagent.m0c.SendPreviewPref
import dev.pocketagent.m0c.care.AccessibilityConsentPrefs
import dev.pocketagent.m0c.care.CareSettings
import dev.pocketagent.m0c.care.RepairConsent
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsProblem
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.voice.TtsInput
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings

/**
 * M04/M04b: Miodo's own settings, read and written through the stores the pages already use.
 *
 * Compatible by construction: it writes the same SharedPreferences files and keys as the naming card, the
 * appearance page, the live preview, the run-mode page, the approval switch and the care page. A value set by
 * saying it and a value set on a page are therefore one value, and a preference written here survives a restart
 * exactly like one written by a page.
 *
 * [write] reads the value back before answering, and never reports a write that needs the owner as done: some
 * changes return [SettingWriteResult.NeedsOwner] with the page (or Android's screen) where the owner can see what
 * it means. Nothing is written in that case.
 */
class AppSettingsPort(
    context: Context,
    /**
     * Where "open the settings page" goes.
     *
     * Navigation is the host's, not this class's: the pages live in Compose, and this port must stay a plain
     * store adapter. Until the host installs a handler, an open request fails honestly (see [open]).
     */
    var openPage: ((SettingsPage) -> Unit)? = null,
    /** Where a system screen goes; null falls back to the matching Android intent. */
    var openSystemPage: ((SystemPage) -> Unit)? = null,
    /**
     * Whether Android lets this app draw over other apps. A seam because the OS permission has no unit-test
     * answer; production reads the same `Settings.canDrawOverlays` the preview itself asks.
     */
    private val canDrawOverlays: () -> Boolean = { Settings.canDrawOverlays(context.applicationContext) },
) : SettingsPort {

    private val app = context.applicationContext
    private val names = app.getSharedPreferences(SettingsKeys.NAMES, Context.MODE_PRIVATE)
    private val look = app.getSharedPreferences(AppearancePrefs.PREFS, Context.MODE_PRIVATE)
    private val main = app.getSharedPreferences(SettingsKeys.APP, Context.MODE_PRIVATE)
    private val voice = VoiceSettings(
        PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)),
    )

    /** The same file the mascot's policy reads: one store, so the sentence and the page cannot disagree. */
    private val delight = DelightPrefs(
        PrefsKeyValueStore(app.getSharedPreferences(DelightPrefs.PREFS, Context.MODE_PRIVATE)),
    )

    /**
     * The model settings the page writes, so a sentence changes the same accounts and roles.
     *
     * Lazy: every launch reads settings (the session reads approval mode on each lock), and opening a keystore for the
     * model accounts on the first `read(approval.mode)` would make the model store a cost of saying anything at all.
     */
    private val models by lazy {
        ProviderSettingsStore.forApp(app).let { store ->
            // One store, one first read: the legacy fold happens here too, so a sentence that sets `model.main`
            // before the page was ever opened still finds the upgraded owner's account.
            store.read(legacyModelSettings())
            store
        }
    }

    /** The pre-existing single-provider configuration, when this launch has one. */
    private fun legacyModelSettings(): dev.pocketagent.model.ModelSettings? = runCatching {
        val config = dev.pocketagent.model.ModelStorage.config(app)
        if (config.hasSaved()) config.read() else null
    }.getOrNull()

    override fun read(ids: Set<SettingId>): Map<SettingId, String?> = ids.associateWith { id ->
        when (id) {
            // Effective values, not raw ones: an unset agent name is the app's own name on screen, and a query
            // that answered "nothing" would send the owner looking for a setting they never had.
            SettingId.AgentName -> names.getString(SettingsKeys.NAMES_AGENT, "").orEmpty().trim()
                .ifBlank { app.getString(R.string.agent_name) }
            SettingId.OwnerName -> names.getString(SettingsKeys.NAMES_USER, "").orEmpty().trim()
            SettingId.Theme ->
                look.getString(AppearancePrefs.K_MODE, null)?.takeIf { it in SettingId.THEMES } ?: "system"
            SettingId.LiveFps -> {
                val fps = main.getInt(LiveFpsPref.KEY, DEFAULT_FPS)
                if (fps.toString() in SettingId.FPS) fps.toString() else DEFAULT_FPS.toString()
            }
            SettingId.DelightEnabled -> if (delight.enabled) "on" else "off"

            // ---- M04b: second batch, each mapped from the store's own vocabulary to the wire words ----
            SettingId.AsrMode -> when (voice.mode) {
                VoiceMode.Auto -> "auto"
                VoiceMode.OnDevice -> "offline"
                VoiceMode.Cloud -> "cloud"
            }
            SettingId.TtsVoice -> TtsInput.settings(app).voice.trim().lowercase()
                .takeIf { it in SettingId.TTS_VOICES } ?: DEFAULT_TTS_VOICE
            SettingId.TtsSystemFallback -> TtsInput.settings(app).systemFallback.toString()
            SettingId.ApprovalMode -> if (HandsOffPref.get(app)) "hands_off" else "every"
            SettingId.ApprovalSendPreview -> SendPreviewPref.get(app).toString()
            SettingId.RunMode -> when (RunModePref.get(app)) {
                RunMode.Auto -> "auto"
                RunMode.VirtualOnly -> "virtual_only"
                RunMode.Foreground -> "foreground"
            }
            SettingId.LiveOverlay -> LiveOverlay.enabled(app).toString()
            SettingId.KeepAwake -> CareSettings(app).keepAwakeEnabled.toString()
            SettingId.MuteTaskApp -> CareSettings(app).muteEnabled.toString()
            SettingId.AccessibilityRepair ->
                if (AccessibilityConsentPrefs(app).consent == RepairConsent.Allowed) "allowed" else "ask_first"

            // ---- M-model: the same accounts and roles the model page writes ----
            SettingId.ModelMain -> models.read().roles.main?.wire().orEmpty()
            SettingId.ModelVision -> when (val choice = models.read().roles.vision) {
                is RoleChoice.Model -> choice.ref.wire()
                RoleChoice.SameAsMain -> "main"
                RoleChoice.Off -> "off"
            }
            SettingId.ModelFallback1 -> models.read().roles.mainFallbacks.getOrNull(0)?.wire().orEmpty()
            SettingId.ModelFallback2 -> models.read().roles.mainFallbacks.getOrNull(1)?.wire().orEmpty()
            SettingId.ModelAutoRefresh -> {
                // Per account, so a single answer is "on when any account still wants it". A setting with one value
                // cannot express five answers, and inventing "on" for a store with no accounts is the honest default.
                val accounts = models.read().accounts
                if (accounts.isEmpty() || accounts.any { it.autoRefreshDaily }) "on" else "off"
            }
            // ---- M5/M9: the agent's own stores. Read here as well as in the session, so the model page and a
            // sentence answer from one place rather than from two that can drift. ----
            SettingId.ReasoningLevel -> reasoningStore().let {
                it.level(reasoningRef(), dev.pocketagent.model.ReasoningRole.Main)
            }
            SettingId.UsageSummary -> usageLine()
        }
    }

    override fun write(change: SettingChange): SettingWriteResult {
        when (change.id) {
            SettingId.AgentName -> names.edit().putString(SettingsKeys.NAMES_AGENT, change.value).apply()
            SettingId.OwnerName -> names.edit().putString(SettingsKeys.NAMES_USER, change.value).apply()
            SettingId.Theme -> look.edit().putString(AppearancePrefs.K_MODE, change.value).apply()
            SettingId.LiveFps -> {
                val fps = change.value.toIntOrNull()
                    ?: return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                main.edit().putInt(LiveFpsPref.KEY, fps).apply()
            }
            SettingId.DelightEnabled -> delight.enabled = change.value == "on"

            // ---- M04b ----
            SettingId.AsrMode -> voice.mode = when (change.value) {
                "auto" -> VoiceMode.Auto
                "offline" -> VoiceMode.OnDevice
                else -> VoiceMode.Cloud
            }
            SettingId.TtsVoice -> TtsInput.settings(app).setVoice(change.value)
            SettingId.TtsSystemFallback ->
                TtsInput.settings(app).setSystemFallback(change.value.toBooleanStrict())
            SettingId.ApprovalMode -> {
                // Loosening the approval never happens by sentence: the owner has to see the page that says what
                // hands-off skips. Tightening (back to "every") is safe and applies at once.
                if (change.value == "hands_off") {
                    return SettingWriteResult.NeedsOwner(page = SettingsPage.Approval)
                }
                HandsOffPref.set(app, false)
            }
            SettingId.ApprovalSendPreview -> {
                // §5: the screen-derived preview is locked on. A sentence cannot turn it off; the page cannot
                // either, because the gate it protects is the one that shows the owner what is about to be sent.
                if (change.value == "false") {
                    return SettingWriteResult.Failed(SettingProblem.PolicyLocked)
                }
                SendPreviewPref.set(app, true)
            }
            SettingId.RunMode -> {
                // A mode that can take the owner's screen is a change they have to confirm where the page can
                // explain it; virtual-only never takes over the main screen, so it applies directly.
                if (change.value != "virtual_only") {
                    return SettingWriteResult.NeedsOwner(page = SettingsPage.RunMode)
                }
                RunModePref.set(app, RunMode.VirtualOnly)
            }
            SettingId.LiveOverlay -> {
                val on = change.value.toBooleanStrict()
                if (on && !canDrawOverlays()) {
                    return SettingWriteResult.NeedsOwner(systemPage = SystemPage.OverlayPermission)
                }
                LiveOverlay.setEnabled(app, on)
            }
            SettingId.KeepAwake -> CareSettings(app).keepAwakeEnabled = change.value.toBooleanStrict()
            SettingId.MuteTaskApp -> CareSettings(app).muteEnabled = change.value.toBooleanStrict()
            SettingId.AccessibilityRepair -> {
                // Persistently repairing a connection writes a system setting; that is the owner's call on the
                // page. Turning it back to "ask first" is the tighter direction and applies at once.
                if (change.value == "allowed") {
                    return SettingWriteResult.NeedsOwner(page = SettingsPage.Care)
                }
                AccessibilityConsentPrefs(app).apply {
                    consent = RepairConsent.AskFirst
                    asked = true
                }
            }
            // ---- M5: the agent's own reasoning store, through its own validation (one implementation, so the page and
            // a sentence cannot disagree about what a storable level is). ----
            SettingId.ReasoningLevel -> {
                val settings = dev.pocketagent.model.ModelStorage.config(app).read()
                return when (val written = reasoningStore().writeLevel(
                    ref = reasoningRef(),
                    role = dev.pocketagent.model.ReasoningRole.Main,
                    wire = change.value,
                    provider = settings.provider,
                    model = settings.model,
                )) {
                    is dev.pocketagent.model.ReasoningStore.LevelWrite.Written ->
                        SettingWriteResult.Written(written.value)
                    is dev.pocketagent.model.ReasoningStore.LevelWrite.Refused ->
                        SettingWriteResult.Failed(SettingProblem.InvalidValue)
                }
            }
            // ---- M9: usage is a measurement, never a preference. A sentence cannot set it. ----
            SettingId.UsageSummary -> return SettingWriteResult.Failed(SettingProblem.PolicyLocked)

            // ---- M-model ----
            SettingId.ModelMain -> {
                val ref = ModelRef.ofWire(change.value)
                    ?: return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                if (models.read().account(ref.accountId) == null) {
                    return SettingWriteResult.NeedsOwner(page = SettingsPage.Model)
                }
                models.setMain(ref.accountId, ref.modelId)
                    ?: return SettingWriteResult.Failed(SettingProblem.InvalidValue)
            }
            SettingId.ModelVision -> {
                val choice = when (change.value) {
                    "off" -> RoleChoice.Off
                    "main" -> RoleChoice.SameAsMain
                    else -> ModelRef.ofWire(change.value)?.let { RoleChoice.Model(it) }
                        ?: return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                }
                if (models.setVision(choice) != null) return SettingWriteResult.Failed(SettingProblem.InvalidValue)
            }
            SettingId.ModelFallback1, SettingId.ModelFallback2 -> {
                val slot = if (change.id == SettingId.ModelFallback1) 0 else 1
                val ref = change.value.takeIf { it.isNotBlank() }?.let(ModelRef::ofWire)
                    ?: if (change.value.isBlank()) null else return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                if (models.setFallback(slot, ref) != null) {
                    return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                }
            }
            SettingId.ModelAutoRefresh -> {
                if (models.setAutoRefresh(change.value == "on") != null) {
                    return SettingWriteResult.Failed(SettingProblem.InvalidValue)
                }
            }
        }
        // Read back what the store *holds*, not just what a getter would say: a store that silently kept the old
        // value is a failed write, not a success the owner was told about.
        val stored = when (change.id) {
            SettingId.AgentName -> names.getString(SettingsKeys.NAMES_AGENT, "").orEmpty()
            SettingId.OwnerName -> names.getString(SettingsKeys.NAMES_USER, "").orEmpty()
            SettingId.Theme -> look.getString(AppearancePrefs.K_MODE, null)
            SettingId.LiveFps -> main.getInt(LiveFpsPref.KEY, -1).toString()
            else -> read(setOf(change.id))[change.id]
        }
        return if (stored == change.value) SettingWriteResult.Written(change.value)
        else SettingWriteResult.Failed(SettingProblem.InvalidValue)
    }

    /** The app's reasoning store: the same prefs file the agent's session reads, so a level has one home. */
    private fun reasoningStore(): dev.pocketagent.model.ReasoningStore =
        dev.pocketagent.model.ReasoningStore(
            dev.pocketagent.secrets.PrefsKeyValueStore(
                app.getSharedPreferences(dev.pocketagent.model.ModelConfigStore.PREFS, Context.MODE_PRIVATE),
            ),
        )

    /** The main model in force, as the store keys a level by. */
    private fun reasoningRef(): dev.pocketagent.model.ModelRef {
        val settings = dev.pocketagent.model.ModelStorage.config(app).read()
        return dev.pocketagent.model.ModelRef(settings.provider, settings.model)
    }

    /**
     * M9's answer.
     *
     * The numbers only, in a form both a page and a sentence can use: the session composes its own sentence from its
     * own resources (the agent module's strings are not visible here), and a page reads these four fields to draw the
     * row. Returning a pre-formatted English sentence from this port would put copy in the app's adapter, which is the
     * one place the copy gate forbids it.
     */
    private fun usageLine(): String? = runCatching {
        val book = dev.pocketagent.agent.usage.UsageBook(java.io.File(app.filesDir, "usage/usage.json"))
        val summary = book.summary(days = 7)
        val today = summary.today
        // `tokens|calls|windowTokens|topModel` — a wire form the settings page splits; empty parts stay empty.
        listOf(
            today.tokens.toString(),
            today.cost.calls.toString(),
            summary.window.tokens.toString(),
            summary.byModel.firstOrNull()?.key.orEmpty(),
        ).joinToString("|")
    }.getOrNull()

    override fun open(page: SettingsPage) {
        val handler = openPage ?: error("no settings navigation is wired yet")
        handler(page)
    }

    override fun openSystem(page: SystemPage) {
        openSystemPage?.let { handler ->
            handler(page)
            return
        }
        when (page) {
            SystemPage.OverlayPermission -> app.startActivity(
                android.content.Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${app.packageName}"),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private companion object {
        const val DEFAULT_FPS = 60
        const val DEFAULT_TTS_VOICE = "stella"
    }
}

/**
 * The process's one settings port, so the host (which creates the session) and the UI (which wires navigation)
 * are looking at the same store adapter.
 */
object AppSettings {
    @Volatile
    var port: AppSettingsPort? = null
}

/**
 * The SharedPreferences names and keys the pages already wrote before M04. One copy, so the adapter and the state
 * holders cannot drift apart.
 */
internal object SettingsKeys {
    const val NAMES = "names"
    const val NAMES_AGENT = "agent"
    const val NAMES_USER = "user"
    const val NAMES_ASKED = "asked"

    /** The app's own preferences file: the live preview rate, run mode, hands-off and care switches live here. */
    const val APP = "app"
}
