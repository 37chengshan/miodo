package dev.pocketagent.appui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.os.Bundle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import dev.pocketagent.appui.glass.LocalCovered
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import dev.pocketagent.appui.ui.*
import dev.pocketagent.appui.glass.GlassPalette
import dev.pocketagent.appui.glass.LocalGlassPalette
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.proto.Script
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.rememberNames
import dev.pocketagent.appui.ui.Tint
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R

/** A destructive conversation action waiting for the owner's yes (B9). */
private data class PendingConfirm(val kind: ConfirmKind, val action: () -> Unit)

private enum class ConfirmKind { NewChat, OpenChat, DeleteChat }

/**
 * One session per process, not per Activity: a running task holds a foreground service and keeps going while our
 * screen is gone, so a new Activity (notification tap, relaunch) must find the same session, not start a second.
 */
/** Set by the host so the drawer can persist conversations without touching the activity. */
object AppStorage {
    @Volatile var chats: dev.pocketagent.agent.history.ChatStorage? = null
}

object SessionHolder {
    private var notifier: TaskNotifier? = null
    /** Whether our screen is showing; a task that ends while it is shows no result notification. */
    private val shown = kotlinx.coroutines.flow.MutableStateFlow(false)
    var foreground: Boolean
        get() = shown.value
        set(v) { shown.value = v }
    var session: AgentSession? = null
        private set

    /** UI-gate tests only: each test gets a fresh scripted session. */
    internal fun resetForTest() {
        session = null
        dev.pocketagent.agent.runui.TaskRunHold.clear()
    }

    /**
     * Notification-receiver tests only: hand the holder a session without an Activity.
     *
     * The receiver reads [session] and nothing else, so a test of "does a stale intent change anything" needs exactly
     * this much and no more — building a real Activity to test a broadcast would test the wrong thing.
     */
    internal fun installForTest(s: AgentSession) { session = s }

    @Synchronized
    fun get(app: android.content.Context, create: () -> AgentSession): AgentSession = session ?: create().also { s ->
        val n = TaskNotifier(app).also { notifier = it }
        dev.pocketagent.agent.AgentRunService.notificationFactory = { n.foreground() }
        session = s
        kotlinx.coroutines.MainScope().launch {
            kotlinx.coroutines.flow.combine(s.state, s.waitingForOwner) { ui, owner -> ui to owner }
                .collect { (ui, owner) -> n.update(ui, foreground, owner) }
        }
        // VD: the live window follows the owner out of the app (falls back to the notification above).
        LiveOverlay(app).bind(s, shown)
        MainScreenBall(app).bind(s, shown)
    }
}

/**
 * Host. The real engine by default; `--ez fake true` runs the scripted gallery instead (screenshots), where
 * `--es step N` advances the script N times and the "next state" link does the same by hand.
 */
/** How long the welcome page takes to leave over the page colour before the chat comes up (BCD-D D1). */
/** How long a page takes to slide away before what is behind it moves (BCD-D D5). */
private const val SETTINGS_OUT_MS = 320

class MainActivity : ComponentActivity() {

    /**
     * F5-B: the one ledger the card collects. One instance for the whole activity, built before the session so both
     * the loop (through `TaskRunHold`) and `ChatPage` hold the same object — two ledgers would be two cards, one of
     * which never moves.
     */
    private val runLedger = dev.pocketagent.agent.runui.TaskRunHold.getOrCreate()

    override fun onStart() {
        super.onStart(); SessionHolder.foreground = true; dev.pocketagent.m0c.OwnChatVisibility.set(true)
        // B2: a run that goes on after the owner answered here asks the chat to step aside for the app it was on.
        dev.pocketagent.m0c.OwnChatVisibility.aside = { runOnUiThread { moveTaskToBack(true) }; true }
    }
    override fun onStop() {
        dev.pocketagent.m0c.OwnChatVisibility.aside = null
        SessionHolder.foreground = false; dev.pocketagent.m0c.OwnChatVisibility.set(false); super.onStop()
    }
    // Back from system settings, a permission dialog or the lock screen: that is when the phone's state may have
    // changed without an event we can hear. One source reads it; nothing polls.
    override fun onResume() { super.onResume(); dev.pocketagent.appui.ui.Readiness.refresh() }

    private var pendingDeepLinkPage by mutableStateOf<String?>(null)

    // singleTask: a share while Miodo is open arrives here, not in onCreate.
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        SharedIn.offer(intent)
        if (SharedIn.textOf(intent) == null && !intent.getBooleanExtra("autoSend", false)) {
            intent.getStringExtra("draft")?.takeIf { it.isNotBlank() }?.let { incoming ->
                SharedIn.pending.value = incoming
            }
        }
        intent.getStringExtra("page")?.trim()?.takeIf { it.isNotEmpty() }?.let { page ->
            pendingDeepLinkPage = page
        }
    }

    companion object {
        fun allowShortcutExecution(context: android.content.Context, intent: android.content.Intent): Boolean {
            if (!intent.getBooleanExtra("requires_unlock", false)) return true
            val km = context.getSystemService(android.app.KeyguardManager::class.java)
            return km == null || !km.isKeyguardLocked
        }
    }

    /**
     * tt 11-21: a test build carries its model (BuildConfig, from the git-ignored appui/seed-model.properties) and fills
     * an empty setup with it; a key the owner saved always wins. Not under Robolectric, where the gate tests decide
     * what is configured.
     */
    /** Debug replay can exercise the real staged session against the two owned Inbox fixtures without a provider. */
    private fun crossAppReplayPlan(): dev.pocketagent.agent.AgentPlan {
        val fact = dev.pocketagent.agent.SlotName("weather")
        val inbox = "dev.pocketagent.m0target"
        val read = "Read the fixture weather"
        val draft = "Fill the fixture draft"
        return dev.pocketagent.agent.AgentPlan(
            title = "Cross-app fixture",
            app = "Bundled Inbox",
            pkg = packageName,
            to = "测试收件人",
            body = "",
            steps = listOf(read, draft),
            subtasks = listOf(
                dev.pocketagent.agent.Subtask(read, "Bundled Inbox", packageName, produces = fact),
                dev.pocketagent.agent.Subtask(draft, "M0 Inbox", inbox,
                    needs = listOf(dev.pocketagent.agent.SlotNeed(fact, dev.pocketagent.agent.SlotShape.TEXT))),
            ),
        )
    }

    private fun seedModel() {
        if (BuildConfig.SEED_KEY.isEmpty() || android.os.Build.FINGERPRINT == "robolectric") return
        // tt 11-21: the test build's model is fixed, not a default. "Only when empty" let the vivo keep an old
        // deepseek-reasoner setup on the DeepSeek key, which tt pays for and allows for voice only — so the planner
        // is put back to the built-in model on every start, and the voice key goes to its own slot.
        val secrets = dev.pocketagent.model.ModelStorage.secrets(applicationContext)
        val prefs = dev.pocketagent.appui.ui.ModelPrefs(applicationContext)
        if (prefs.provider != dev.pocketagent.model.Providers.CUSTOM || prefs.model != BuildConfig.SEED_MODEL ||
            secrets.get(dev.pocketagent.secrets.SecretStore.LLM) != BuildConfig.SEED_KEY
        ) {
            prefs.save(dev.pocketagent.model.Providers.CUSTOM, BuildConfig.SEED_BASE_URL, BuildConfig.SEED_MODEL, BuildConfig.SEED_KEY)
        }
        if (BuildConfig.SEED_ASR_KEY.isNotEmpty() &&
            secrets.get(dev.pocketagent.secrets.SecretStore.ASR) != BuildConfig.SEED_ASR_KEY
        ) {
            secrets.put(dev.pocketagent.secrets.SecretStore.ASR, BuildConfig.SEED_ASR_KEY)
        }
        // tt 12-01: dedicated searchKey wins; when omitted, reuse the seeded DeepSeek key for web search.
        val searchSeed = BuildConfig.SEED_SEARCH_KEY.ifEmpty { BuildConfig.SEED_ASR_KEY }
        if (searchSeed.isNotEmpty() &&
            secrets.get(dev.pocketagent.secrets.SecretStore.SEARCH) != searchSeed
        ) {
            secrets.put(dev.pocketagent.secrets.SecretStore.SEARCH, searchSeed)
        }
        // T1 (12-01): the seed only reached the legacy file. On a fresh install the vision line below then saved an empty
        // account list, which reads as "the owner deleted every account", so no migration ever ran and the planner said
        // "LLM not configured"; on an older install a new seed key never reached the migrated account. The seeded
        // account (the id a migration would give it) is made to exist, carry the seed key and be main, every start.
        val store = dev.pocketagent.model.ProviderSettingsStore.forApp(application)
        val seeded = store.migrate(prefs.settings).accounts.single()
        val existing = store.accounts().firstOrNull { it.id == seeded.id }
        // 12-01: the eco model returns nothing for a picture (18 s, empty choices), so phone_describe timed out and the
        // model said it could not see. A seeded vision model is put on the same account, where the role can name it.
        val vision = BuildConfig.SEED_VISION_MODEL
        val base = existing ?: seeded
        val account = if (vision.isEmpty() || vision in base.typedModels) base else base.copy(
            models = base.models?.let { list -> if (list.any { it.id == vision }) list else list + dev.pocketagent.model.CachedModel(vision) },
            typedModels = base.typedModels + vision,
        )
        if (existing == null || account != existing || store.key(existing) != BuildConfig.SEED_KEY) store.saveAccount(account, BuildConfig.SEED_KEY)
        val main = dev.pocketagent.model.ModelRef(seeded.id, BuildConfig.SEED_MODEL)
        if (store.roles().main != main) store.setMain(main.accountId, main.modelId)
        val app = getSharedPreferences("app", MODE_PRIVATE)
        if (!app.getBoolean("seed_main_reasoning_none", false)) {
            val reasoning = dev.pocketagent.model.ModelStorage.config(applicationContext).reasoning
            if (reasoning.level(main, dev.pocketagent.model.ReasoningRole.Main) == null) {
                reasoning.setLevel(main, dev.pocketagent.model.ReasoningRole.Main, dev.pocketagent.model.ReasoningOptions.OFF)
            }
            app.edit().putBoolean("seed_main_reasoning_none", true).apply()
        }
        // Upgrade migration for eco models: older installs left "high"/"medium" persisted from earlier defaults,
        // causing 18-30s deep thinking per step. Reset once to "none"; later explicit user choices are preserved.
        if (!app.getBoolean("seed_main_reasoning_eco_v2", false)) {
            if (BuildConfig.SEED_MODEL.contains("eco", ignoreCase = true)) {
                val reasoning = dev.pocketagent.model.ModelStorage.config(applicationContext).reasoning
                val currentLevel = reasoning.level(main, dev.pocketagent.model.ReasoningRole.Main)?.trim()?.lowercase()
                if (currentLevel == null || currentLevel == "high" || currentLevel == "medium") {
                    reasoning.setLevel(main, dev.pocketagent.model.ReasoningRole.Main, dev.pocketagent.model.ReasoningOptions.OFF)
                }
            }
            app.edit().putBoolean("seed_main_reasoning_eco_v2", true).apply()
        }
        // Vision is set once per seeded choice ("main" when the seed names none, as since 11-30); the owner can change it
        // afterwards, and a new seed choice applies again.
        val want = vision.ifEmpty { "main" }
        if (app.getString("seed_vision", if (app.getBoolean("seed_vision_main", false)) "main" else null) != want) {
            val choice = if (vision.isEmpty()) dev.pocketagent.model.RoleChoice.SameAsMain
            else dev.pocketagent.model.RoleChoice.Model(dev.pocketagent.model.ModelRef(seeded.id, vision))
            if (store.setVision(choice) == null) app.edit().putString("seed_vision", want).apply()
        }
    }

    /**
     * One-time migration independent of BuildConfig.SEED_KEY: if the active main model is an `eco` model
     * and still carries legacy `high`/`medium`/unset reasoning effort, reset it once to `none` so per-step
     * LLM latency drops from 8-15s to 2-4s. Any subsequent explicit user choice is preserved.
     */
    private fun ensureEcoDefaultReasoningOff() {
        if (android.os.Build.FINGERPRINT == "robolectric") return
        val app = getSharedPreferences("app", MODE_PRIVATE)
        if (app.getBoolean("eco_reasoning_default_off_v1", false)) return
        runCatching {
            val store = dev.pocketagent.model.ProviderSettingsStore.forApp(application)
            val main = store.roles().main
            if (main != null && main.modelId.contains("eco", ignoreCase = true)) {
                val reasoning = dev.pocketagent.model.ModelStorage.config(applicationContext).reasoning
                val current = reasoning.level(main, dev.pocketagent.model.ReasoningRole.Main)?.trim()?.lowercase()
                if (current == null || current == "high" || current == "medium") {
                    reasoning.setLevel(main, dev.pocketagent.model.ReasoningRole.Main, dev.pocketagent.model.ReasoningOptions.OFF)
                }
            }
        }
        app.edit().putBoolean("eco_reasoning_default_off_v1", true).apply()
    }

    /** M12a: under memory pressure the mascot's decoded frames are the first thing to give back. */
    override fun onTrimMemory(level: Int) {
        dev.pocketagent.appui.mascot.MascotClips.trim(level)
        super.onTrimMemory(level)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) SharedIn.offer(intent)
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        seedModel()
        dev.pocketagent.appui.ui.Readiness.start(applicationContext)
        // VD-PROD-B: one link for the whole process, created here rather than per page — two instances would
        // mean two different answers to "is wireless debugging connected". Idempotent, so a resume is free.
        val steps = intent.getStringExtra("step")?.toIntOrNull() ?: 0
        val fake = intent.getBooleanExtra("fake", false)
        // The scripted (fake) mode drives the pages without a device layer, so it gets the in-memory link.
        dev.pocketagent.appui.ui.VdLink.port = if (fake) dev.pocketagent.m0c.display.FakeWirelessDebugging().also { f ->
                // --es pairState waiting|ready|link|disabled|revoked: renders each pairing-page state for screenshots.
                when (intent.getStringExtra("pairState")) {
                    "waiting" -> f.show(dev.pocketagent.m0c.display.DebugConnectionState.Pairing)
                    "ready" -> f.show(dev.pocketagent.m0c.display.DebugConnectionState.Ready(dev.pocketagent.m0c.display.DebugConnectionId("shot")))
                    "link" -> f.show(dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.LINK_FAILED))
                    "disabled" -> f.show(dev.pocketagent.m0c.display.DebugConnectionState.Disconnected(dev.pocketagent.m0c.display.DebugDisconnectReason.DEBUGGING_DISABLED))
                    "revoked" -> f.show(dev.pocketagent.m0c.display.DebugConnectionState.AuthorizationRevoked)
                }
            }
            else dev.pocketagent.m0c.display.VdPairing.install(applicationContext)
        // Old builds kept the key in plaintext prefs (`llm`); move it into the keystore-backed store.
        dev.pocketagent.model.LegacyModelMigration.migrateFrom(applicationContext)
        ensureEcoDefaultReasoningOff()
        // Debug only: --es voiceWav <path> feeds a WAV file through the real recognition chain.
        // The emulator runs with -no-audio, so this replaces the microphone (see VoiceSelfTest).
        val wav = intent.getStringExtra("voiceWav")
        if (wav != null && (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            dev.pocketagent.voice.VoiceTestHook.wavPath = wav
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                dev.pocketagent.voice.VoiceSelfTest.runAndLog(applicationContext, wav)
            }
        }
        // Debug builds only: plan every message as the fixed M0 Inbox test send (real-engine runs without a model key).
        val fixedPlanner = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 && intent.getBooleanExtra("fixedPlanner", false)
        // Debug only: --es planPkg <pkg> --es planApp <name> makes the fixed planner name that app, so a run
        // can prove what the engine does *before* the general loop exists (a refusal, not a launch).
        val planPkg = intent.getStringExtra("planPkg")?.takeIf { fixedPlanner }
        val planApp = intent.getStringExtra("planApp")?.takeIf { fixedPlanner }
        val fixedPlan = planPkg?.let {
            dev.pocketagent.agent.AgentPlan(
                title = "看看$planApp", app = planApp.orEmpty(), pkg = planPkg, to = "", body = "",
                steps = listOf("打开$planApp"),
            )
        }
        // Debug only: --es replayPlanner "tap:Network|done:wifi is home" drives the loop from a recording, so a
        // device run can prove the wiring without a model key. Release builds ignore it (the flag gates both).
        val replay = intent.getStringExtra("replayPlanner")
            ?.takeIf { (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
        // The route a replay run walks. A harness drives the loop from a recording, and the *plan* has to come
        // from the same place or the run still needs a model for its first turn — which the harness machine is
        // not allowed to have. `--es replayApp "com.android.settings"` names the app the route belongs to.
        val replayApp = intent.getStringExtra("replayApp")
        val replayPlan = replay?.let { spec ->
            if (intent.getBooleanExtra("replayCrossApp", false)) return@let crossAppReplayPlan()
            val pkg = replayApp?.takeIf { it.isNotBlank() } ?: "com.android.settings"
            // `--es replayTo <name>` makes it a single-app send of the draft's words, for the send-path checks.
            val to = intent.getStringExtra("replayTo").orEmpty()
            dev.pocketagent.agent.AgentPlan(
                title = "replay",
                app = pkg,
                pkg = pkg,
                to = to,
                body = if (to.isNotEmpty()) intent.getStringExtra("draft").orEmpty() else "",
                steps = spec.split(";").map { it.trim() }.filter { it.isNotEmpty() },
            )
        }
        // F5-B: the loop this launch uses. tt 11-28: the vivo gate (11-29) runs the Mika port, so Mika is the default
        // everywhere; a debug build can still pick the old loop by Intent or stored preference, a release APK cannot.
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val engineChoice = if (debuggable) {
            EnginePref.forLaunch(
                applicationContext,
                extra = intent.getStringExtra("engine"),
                persist = intent.getBooleanExtra("enginePersist", false),
            )
        } else {
            dev.pocketagent.agent.EngineChoice.Mika
        }
        // F7: a device case names its display mode (auto / full-vd / main); a debug build applies it here so the
        // manifest's mode is the mode the run used, not just a label. Persisted like the settings page does it.
        if (debuggable) {
            when (intent.getStringExtra("runMode")) {
                "auto" -> RunModePref.set(applicationContext, dev.pocketagent.agent.RunMode.Auto)
                "full-vd" -> RunModePref.set(applicationContext, dev.pocketagent.agent.RunMode.VirtualOnly)
                "main" -> RunModePref.set(applicationContext, dev.pocketagent.agent.RunMode.Foreground)
            }
        }
        // F5-B: the one ledger the card and the loop share. Built here so both the session's run and ChatPage see the
        // same instance; `TaskRunHold` is how the loop reaches it without :agent knowing about Compose.
        val session = SessionHolder.get(applicationContext) {
            if (fake) FakeSession(Script.forLanguage(resources.configuration.locales[0].language), later = { ms, step -> android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(step, ms) }, frames = true).also { s -> repeat(steps) { s.next() }; if (intent.getBooleanExtra("handoff", false)) s.handoff() }
            else engineSession(
                applicationContext,
                planner = if (fixedPlanner) dev.pocketagent.agent.FixedPlanner(fixedPlan, dev.pocketagent.agent.ResourcesTexts(applicationContext))
                else PrefsPlanner(applicationContext),
                loopPlanner = replay?.let { spec -> dev.pocketagent.agent.ReplayDisplayPlanner.parse(spec) },
                replayPlan = replayPlan,
                engineChoice = engineChoice,
                runLedger = runLedger,
            )
        }
        val gallery = session is FakeSession && intent.getBooleanExtra("gallery", true)
        // Each start (including a process restart) reads the saved conversations back (B3).
        if (AppStorage.chats == null) AppStorage.chats = dev.pocketagent.agent.history.FileChatStorage(applicationContext)
        val draft = intent.getStringExtra("draft").orEmpty()
        val autoSend = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent.getBooleanExtra("autoSend", false)
        val bStart = autoSend && intent.getBooleanExtra("bStart", false)
        // F7 harness only: a cross-app plan is a real owner decision. The probe reports it, and a debug entry may
        // stand in for the owner only when the runner explicitly asked; release builds never reach autoSend.
        val autoApproveCrossApp = autoSend && BuildConfig.DEBUG &&
            intent.getBooleanExtra("autoApproveCrossApp", false)
        // The benchmark harness also stands in for the owner on the gate's own approval card (Hold to Allow).
        // It must not drive the real UI: a uiautomator dump steals the accessibility service the run depends on.
        // Debug-only and only when the runner explicitly asks, exactly like autoApproveCrossApp.
        val autoApproveTap = autoSend && BuildConfig.DEBUG &&
            intent.getBooleanExtra("autoApproveTap", false)
        if (autoSend) {
            val probe = java.io.File(filesDir, "probe.txt")
            lifecycleScope.launch {
                // F7: the harness force-stops the app before every case, and the accessibility service binds a
                // moment *after* the activity starts. A fixed 800 ms raced that binding: the debug run sent
                // before the engine was reachable and the card said "the engine is not responding"
                // (msg01 20261129-121405, chr01 20261129-114604). Wait for the service, bounded, then send.
                val serviceWaitStarted = System.currentTimeMillis()
                val serviceDeadline = serviceWaitStarted + 15_000
                while (dev.pocketagent.m0c.M0cService.instance == null &&
                    System.currentTimeMillis() < serviceDeadline
                ) {
                    kotlinx.coroutines.delay(100) // clock: bounded wait for accessibility service bind
                }
                android.util.Log.i(
                    "M0C",
                    "debug-send service=${dev.pocketagent.m0c.M0cService.instance != null} " +
                        "waitedMs=${System.currentTimeMillis() - serviceWaitStarted}",
                )
                kotlinx.coroutines.delay(800) // clock: test harness send (and the card's first frame)
                session.send(draft.ifBlank { "给测试收件人发消息" })
                var bSent = false
                var autoAllowedRequestId: String? = null
                while (true) {
                    val st = session.state.value
                    val task = st.rows.lastOrNull { it is dev.pocketagent.agent.Row.Task } as? dev.pocketagent.agent.Row.Task
                    val text = buildString {
                        append("STATE=").append(task?.state ?: "none").append('\n')
                        // CAP-2: the harness answers this card, so the line must say whether it is a send.
                        // `send=false` is a non-send IME submit (a recipient confirmation); a send is denied.
                        append("WAITING=").append(when (val w = st.waiting) {
                            is dev.pocketagent.agent.Waiting.Approve ->
                                if (w.send) "Approve send=true" else "Approve send=false"
                            is dev.pocketagent.agent.Waiting.Handoff -> "Handoff"
                            null -> "none"
                        }).append('\n')
                        // F7: a cross-app plan waits on its own owner card, not on `Waiting.Approve`; without this
                        // the runner sees only STATE=none and calls a correct card a missing task.
                        append("CROSS_APP=").append(when (val c = st.crossApp) {
                            null -> "none"
                            else -> if (c.state == dev.pocketagent.agent.CrossAppPrompt.State.AwaitingOwner) {
                                "awaiting requestId=${c.requestId}"
                            } else {
                                "state=${c.state}"
                            }
                        }).append('\n')
                        val rejected = (session as? EngineSession)?.lastRejectedRunId ?: "none"
                        append("LAST_REJECTED=").append(rejected).append('\n')
                        task?.steps?.forEach { append(it.state).append(' ').append(it.text).append('\n') }
                    }
                    runCatching { probe.writeText(text) }
                    if (autoApproveTap) {
                        val gate = st.waiting as? dev.pocketagent.agent.Waiting.Approve
                        if (gate != null && gate.requestId != autoAllowedRequestId) {
                            autoAllowedRequestId = gate.requestId
                            // Debug harness approval: deliver AuthResult.SUCCESS directly to the pending gate
                            // request via M0cService so an unlocked/PIN-less bench emulator does not fail BiometricPrompt
                            // (`no_secure_lock`), bring ApprovalActivity over the target app, or need uiautomator dump.
                            val svc = dev.pocketagent.m0c.M0cService.instance
                            if (svc != null && dev.pocketagent.m0c.ApprovalSession.pendingApprovalId() != null) {
                                svc.handleDebugCommand(
                                    "approve",
                                    Intent("dev.pocketagent.m0c.CMD").putExtra("cmd", "approve"),
                                )
                            } else {
                                session.allow()
                            }
                            android.util.Log.i(
                                "M0C",
                                "debug-approve gate requestId=${gate.requestId} send=${gate.send} direct=${svc != null}",
                            )
                        }
                    }
                    if (autoApproveCrossApp) {
                        val card = st.crossApp
                        if (card?.state == dev.pocketagent.agent.CrossAppPrompt.State.AwaitingOwner) {
                            // The probe line above names the request; this answer is the owner's role for this one
                            // debug run. `approveCrossApp` is the same entry the card's button uses.
                            session.approveCrossApp(card.requestId)
                            android.util.Log.i(
                                "M0C",
                                "debug-cross-app approve requestId=${card.requestId}",
                            )
                        }
                    }
                    if (bStart && !bSent && st.waiting is dev.pocketagent.agent.Waiting.Approve) {
                        bSent = true
                        val svc = dev.pocketagent.m0c.M0cService.instance
                        if (svc != null) {
                            svc.handleDebugCommand("start", Intent("dev.pocketagent.m0c.CMD").apply {
                                putExtra("cmd", "start")
                                putExtra("scenario", "M1-send")
                                putExtra("nonce", "B")
                                putExtra("runId", "B")
                                putExtra("agentPackage", packageName)
                                putExtra("body", "B-body")
                            })
                        }
                    }
                    kotlinx.coroutines.delay(200) // clock: test harness poll
                }
            }
        }
        setContent {
            val lang = resources.configuration.locales[0].language
            // AUDIT-H #3: the appearance page decides light/dark and the accent; the system decides only when the
            // owner asked it to. The tokens themselves are unchanged.
            val look = remember { dev.pocketagent.appui.ui.AppearancePrefs(applicationContext) }
            val systemDark = isSystemInDarkTheme()
            // M04: AppearancePrefs listens to its store, so a theme changed by a sentence (or the page) applies at once.
            val dark = when (look.mode) {
                dev.pocketagent.appui.ui.ThemeMode.System -> systemDark
                dev.pocketagent.appui.ui.ThemeMode.Light -> false
                dev.pocketagent.appui.ui.ThemeMode.Dark -> true
            }
            val t = Tint(dark).withAccent(look.accent)
            // H1: the window under Compose is the page colour, and the system keeps the owner's choice for the next
            // cold start's starting window. uiMode is handled here (manifest), so changing the theme recreates nothing.
            LaunchedEffect(look.mode) {
                getSystemService(android.app.UiModeManager::class.java).setApplicationNightMode(when (look.mode) {
                    dev.pocketagent.appui.ui.ThemeMode.System -> android.app.UiModeManager.MODE_NIGHT_AUTO
                    dev.pocketagent.appui.ui.ThemeMode.Light -> android.app.UiModeManager.MODE_NIGHT_NO
                    dev.pocketagent.appui.ui.ThemeMode.Dark -> android.app.UiModeManager.MODE_NIGHT_YES
                })
            }
            LaunchedEffect(dark) {
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(if (dark) 0xFF05070D.toInt() else 0xFFEDEFF3.toInt()))
                // Nothing is recreated on a theme change any more, so the bar icons follow it here.
                val bars = androidx.activity.SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
                enableEdgeToEdge(bars, bars)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                    window.isStatusBarContrastEnforced = false
                }
            }
            val names = rememberNames()
            MiodoTheme(dark = dark, tintOverride = t) {
            CompositionLocalProvider(LocalNames provides names) {
                val prefs = remember { getSharedPreferences("app", MODE_PRIVATE) }
                var welcomed by remember { mutableStateOf(prefs.getBoolean("welcomed", false) || intent.getBooleanExtra("skipWelcome", false)) }
                val initialPage = remember { intent.getStringExtra("page")?.trim()?.lowercase() }
                val mappedInitialPage = remember(initialPage) {
                    when (initialPage) {
                        "vd", "vdpages" -> "pairing"
                        "liveview" -> "live"
                        else -> initialPage
                    }
                }
                // F8-FILE: "folders" opens the granted-folder page directly (a notification or a debug deep link).
                var settings by remember { mutableStateOf(mappedInitialPage in setOf("settings", "model", "pairing", "folders", "memory", "routines", "backup", "appearance", "shortcuts", "approval", "live", "care", "runmode", "setup", "voice")) }
                // Settings opened to fix the model (or by the debug deep link) starts on the model page.
                var settingsAtModel by remember { mutableStateOf(mappedInitialPage == "model") }
                var settingsAtPairing by remember { mutableStateOf(mappedInitialPage == "pairing") }
                var drawer by remember { mutableStateOf(mappedInitialPage == "drawer") }
                // M04: "打开模型设置" from a sentence lands on that page; back from it closes settings again.
                var settingsStart by remember { mutableStateOf<String?>(mappedInitialPage?.takeIf { it != "settings" && it != "drawer" && it != "model" && it != "pairing" && it != "schedules" && it != "voicecall" }) }
                var schedules by remember { mutableStateOf(mappedInitialPage == "schedules") }
                LaunchedEffect(initialPage) {
                    if (initialPage == "voicecall") {
                        if (dev.pocketagent.appui.voice.CallSession.hasPermission(this@MainActivity)) {
                            dev.pocketagent.appui.voice.CallHolder.get(applicationContext, session).start()
                        } else {
                            settingsStart = "voice"
                            settings = true
                        }
                    }
                }
                LaunchedEffect(pendingDeepLinkPage) {
                    val askedRaw = pendingDeepLinkPage?.trim()?.lowercase() ?: return@LaunchedEffect
                    pendingDeepLinkPage = null
                    val asked = when (askedRaw) {
                        "vd", "vdpages" -> "pairing"
                        "liveview" -> "live"
                        else -> askedRaw
                    }
                    when (asked) {
                        "drawer" -> { settings = false; schedules = false; drawer = true }
                        "schedules" -> { drawer = false; settings = false; schedules = true }
                        "voicecall" -> {
                            drawer = false; schedules = false; settings = false
                            if (dev.pocketagent.appui.voice.CallSession.hasPermission(this@MainActivity)) {
                                dev.pocketagent.appui.voice.CallHolder.get(applicationContext, session).start()
                            } else {
                                settingsAtModel = false; settingsAtPairing = false; settingsStart = "voice"; settings = true
                            }
                        }
                        "settings" -> { drawer = false; schedules = false; settingsAtModel = false; settingsAtPairing = false; settingsStart = null; settings = true }
                        "model" -> { drawer = false; schedules = false; settingsAtModel = true; settingsAtPairing = false; settingsStart = null; settings = true }
                        "pairing" -> { drawer = false; schedules = false; settingsAtModel = false; settingsAtPairing = true; settingsStart = null; settings = true }
                        "folders", "memory", "routines", "backup",
                        "appearance", "shortcuts", "approval", "live", "care", "runmode", "setup", "voice" -> {
                            drawer = false; schedules = false; settingsAtModel = false; settingsAtPairing = false; settingsStart = asked; settings = true
                        }
                    }
                }
                DisposableEffect(Unit) {
                    val port = dev.pocketagent.appui.settings.AppSettings.port
                    port?.openPage = { page -> settingsStart = page.wire; drawer = false; settings = true }
                    onDispose { port?.openPage = null }
                }
                var modelFromWelcome by remember { mutableStateOf(false) }
                // BCD-D D1: 「开始使用」used to cross-dissolve straight onto the message field — a black button and a
                // white field sat in the same place for 300 ms, which read as "the button turned into a black input
                // box". The welcome page now leaves over the page colour with nothing behind it, and the chat fades
                // up only once that is done (at once when the app opens straight into the chat).
                // The welcome's own visibility, so the chat waits for it to have left (its spring settled), not a timer.
                val welcomeShown = remember { androidx.compose.animation.core.MutableTransitionState(!welcomed) }
                welcomeShown.targetState = !welcomed
                val chats = remember { Chats(AppStorage.chats ?: dev.pocketagent.agent.history.MemoryChatStorage()) }
                // B9: any action that would replace a running task asks first, and "new chat" on an
                // empty home says what to do instead of doing nothing.
                var pending by remember { mutableStateOf<PendingConfirm?>(null) }
                var hint by remember { mutableStateOf<String?>(null) }
                val confirmNew = stringResource(R.string.confirm_new_title)
                val confirmOpenTitle = stringResource(R.string.confirm_open_title)
                val confirmNewBody = stringResource(R.string.confirm_new_body)
                val confirmOpenBody = stringResource(R.string.confirm_open_body)
                val confirmDelete = stringResource(R.string.confirm_delete_title)
                val confirmDeleteBody = stringResource(R.string.confirm_delete_body)
                val confirmStop = stringResource(R.string.confirm_stop_and_go)
                val cancelWord = stringResource(R.string.cancel)
                val needsInput = stringResource(R.string.new_chat_needs_input)
                fun requestNew() {
                    dev.pocketagent.appui.ui.ReadAloud.stop()
                    when (chats.startNew(session)) {
                        ChatAction.Done -> Unit
                        ChatAction.RunningNeedsStop -> pending = PendingConfirm(ConfirmKind.NewChat) { chats.startNew(session, confirmed = true) }
                    }
                }
                LaunchedEffect(hint) { if (hint != null) { kotlinx.coroutines.delay(2200); hint = null } } // clock: how long the hint is said
                val missing = rememberMissing()
                val fix = rememberFixer(openModel = { settingsAtModel = true; settingsAtPairing = false; settings = true }, openPairing = { settingsAtPairing = true; settingsAtModel = false; settings = true })
                // The chat stays composed under settings / welcome; once they have fully slid in, its motion stops.
                var settingsCover by remember { mutableStateOf(false) }
                // Covered once the welcome has fully arrived (its own transition settled), not after a guessed 400 ms.
                val welcomeCover = !welcomed && welcomeShown.isIdle && welcomeShown.currentState
                val covered = settingsCover || welcomeCover
                // Read-aloud belongs to the chat on screen: a page over it (settings, schedules, welcome) silences it,
                // as switching or leaving the conversation does (closeout R2: these paths keep ChatPage composed).
                LaunchedEffect(settings, schedules, welcomeShown.targetState) { if (settings || schedules || welcomeShown.targetState) dev.pocketagent.appui.ui.ReadAloud.stop() }
                // tt 11-27: back in a conversation goes to the home page (the conversation stays in the drawer); back on
                // home leaves the app as before. Declared before the drawer, pages and in-chat viewers, so their own
                // BackHandlers (composed later) win while they are open. A running task is never stopped by back: the app
                // only goes to the background, as the system back would.
                val ui by session.state.collectAsState()
                // Kept when a turn settles and when the app leaves the screen, not only when the drawer opens: emulator
                // 11-28, a reply followed by a process kill (install, force-stop, low memory) lost the whole conversation.
                LaunchedEffect(ui.busy) { if (!ui.busy) chats.keep(session) }
                androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { chats.keep(session) }
                BackHandler(enabled = welcomed && ui.started && !drawer && !settings && !schedules && pending == null) {
                    if (ui.busy) moveTaskToBack(true) else { dev.pocketagent.appui.ui.ReadAloud.stop(); chats.startNew(session) }
                }
                Box(Modifier.fillMaxSize()) {
                    // The chat under settings / welcome is still composed; once covered, TalkBack must not reach it.
                    Box(Modifier.fillMaxSize().then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                    DrawerHost(drawer, { drawer = it },
                        panel = { DrawerPanel(chats,
                            onPick = { chat -> dev.pocketagent.appui.ui.ReadAloud.stop(); if (chats.open(session, chat) == ChatAction.RunningNeedsStop) {
                                pending = PendingConfirm(ConfirmKind.OpenChat) { chats.open(session, chat, confirmed = true) }
                            } else drawer = false },
                            onNew = { requestNew(); drawer = false },
                            onDelete = { chat -> if (chats.delete(session, chat) == ChatAction.RunningNeedsStop) {
                                pending = PendingConfirm(ConfirmKind.DeleteChat) { chats.delete(session, chat, confirmed = true) }
                            } },
                            onSettings = { settingsAtModel = false; settingsAtPairing = false; settings = true },
                            onSchedules = { drawer = false; schedules = true }) },
                    ) {
                        CompositionLocalProvider(LocalCovered provides (LocalCovered.current || covered)) { ChatPage(session, lang, onGalleryNext = if (gallery) ({ (session as FakeSession).next() }) else null, initialDraft = if (autoSend) "" else draft,
                            runProjection = runLedger,
                            onMenu = { chats.keep(session); drawer = true }, onNew = { if (session.started) requestNew() else hint = needsInput },
                            missing = missing, fix = fix) }
                    }
                    // P1-7: fades in and out above the keyboard, and keeps its words while it fades.
                    var lastHint by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(hint) }
                    if (hint != null) lastHint = hint
                    androidx.compose.animation.AnimatedVisibility(hint != null, Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
                        enter = androidx.compose.animation.fadeIn(dev.pocketagent.appui.ui.Physics.quick()),
                        exit = androidx.compose.animation.fadeOut(dev.pocketagent.appui.ui.Physics.quick())) {
                        val words = lastHint ?: return@AnimatedVisibility
                        // A short line above the composer: "say something first" when there is nothing to
                        // start over (B9), never a silent no-op.
                        Box(Modifier.fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(bottom = 96.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                            BasicText(words, Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
                                .background(t.card).padding(horizontal = 14.dp, vertical = 8.dp),
                                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                        }
                    }
                    pending?.let { request ->
                        ConfirmCard(
                            title = when (request.kind) {
                                ConfirmKind.NewChat -> confirmNew
                                ConfirmKind.OpenChat -> confirmOpenTitle
                                ConfirmKind.DeleteChat -> confirmDelete
                            },
                            body = when (request.kind) {
                                ConfirmKind.NewChat -> confirmNewBody
                                ConfirmKind.OpenChat -> confirmOpenBody
                                ConfirmKind.DeleteChat -> confirmDeleteBody
                            },
                            confirm = confirmStop,
                            cancel = cancelWord,
                            onConfirm = { pending = null; request.action() },
                            onCancel = { pending = null },
                        )
                    }
                    }
                    // tt 11-23: its own page from the drawer, pushed in from the right while the drawer closes (Poki's show()).
                    AnimatedVisibility(schedules,
                        enter = androidx.compose.animation.slideInHorizontally(dev.pocketagent.appui.ui.pushSpring(androidx.compose.ui.unit.IntOffset(1, 1))) { it },
                        exit = androidx.compose.animation.slideOutHorizontally(dev.pocketagent.appui.ui.pushSpring(androidx.compose.ui.unit.IntOffset(1, 1))) { it }) {
                        Box(Modifier.fillMaxSize().background(t.page)) { dev.pocketagent.appui.ui.SchedulesPage(dev.pocketagent.appui.SessionHolder.session?.scheduled) { schedules = false } }
                    }
                    RisingSheet(settings, onDismiss = { settings = false }, onSettled = { settingsCover = it }) {
                        androidx.compose.runtime.key(settingsAtModel, settingsAtPairing, settingsStart) { SettingsScreen(onClose = { settings = false; settingsStart = null }, onWelcome = { settings = false; settingsStart = null; drawer = false; welcomed = false }, startAtModel = settingsAtModel, startAtPairing = settingsAtPairing, startAt = settingsStart) }
                    }
                    // BCD-D D1: it leaves on its own over the page colour (a fade, no scale-out over the field).
                    AnimatedVisibility(welcomeShown, enter = fadeIn(dev.pocketagent.appui.ui.Physics.quick()), exit = androidx.compose.animation.fadeOut(dev.pocketagent.appui.ui.Physics.quick())) {
                        val welcomeStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                        // AUDIT B7: the model page pushes in from the side like a settings sub-page, not a hard cut.
                        dev.pocketagent.appui.ui.PushContent(modelFromWelcome, forward = modelFromWelcome, Modifier.fillMaxSize(), label = "welcomeModel") { atModel ->
                            if (atModel) SettingsScreen(onClose = { modelFromWelcome = false }, onWelcome = { modelFromWelcome = false }, startAtModel = true)
                            // Coming back lands on the page it left (the checklist), not page 1.
                            else welcomeStates.SaveableStateProvider("welcome") { Welcome(onDone = { prefs.edit().putBoolean("welcomed", true).apply(); welcomed = true }, openModel = { modelFromWelcome = true }) }
                        }
                    }
                }
            }
            }
        }
        // U11: let the Activity root view hold initial window focus so launching home never hands focus
        // straight to the first BasicTextField and pops the soft keyboard before the owner taps the field.
        findViewById<android.view.ViewGroup>(android.R.id.content)?.apply {
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS
            requestFocus()
        }
    }
}
