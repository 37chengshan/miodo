package dev.pocketagent.appui.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.mascot.MascotState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/*
 * Getting ready (merged spec #15, #28, #29, #30, #42; Android only keeps what Android needs):
 * the welcome pages on first launch, the checklist of what the phone must allow, and the one-line
 * notice in the chat that names the most important thing still missing.
 */

/** What must be in place, most important first. The order is the order the chat notice picks from. */
enum class Need { Network, Accessibility, Model, Unlock, Notifications, Pairing, Battery, Overlay }

/** The needs the checklist shows (being offline is told in the chat, not fixed in a list). */
val checklist = listOf(Need.Accessibility, Need.Pairing, Need.Battery, Need.Model, Need.Unlock, Need.Notifications, Need.Overlay)

/** Optional: the checklist shows it, but it never counts as missing (the notification is the fallback). */
val optionalNeeds = setOf(Need.Overlay)

/**
 * Reads the phone's settings, in one place, for everything that shows them (the chat notice, the checklist, Settings).
 *
 * One reader, no polling: the values are read when the process starts and then only when something that can change
 * them says so — our own preferences (the model key), the accessibility setting (a content observer), the network
 * (a connectivity callback) — and when the screen comes back to the front ([refresh], from `onResume`), which is how
 * coming back from system settings, a permission dialog or the lock screen is picked up.
 */
object Readiness {
    private fun engine(ctx: Context) = "${ctx.packageName}/dev.pocketagent.m0c.M0cService"

    fun ok(ctx: Context, need: Need): Boolean = when (need) {
        Need.Network -> ctx.getSystemService(android.net.ConnectivityManager::class.java)?.let { cm ->
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } ?: true
        Need.Accessibility -> Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().contains(engine(ctx))
        Need.Model -> ModelHub.ready(ctx)
        // A screen lock is what the approval page falls back to; fingerprint is optional on top of it.
        Need.Unlock -> ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure == true
        Need.Notifications -> Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        // Connecting is neither: the row says so itself, and the card must not pop in for the moment it takes.
        Need.Pairing -> VdLink.link.let { it == VdLink.Link.Up || it == VdLink.Link.Connecting }
        Need.Battery -> ctx.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) != false
        Need.Overlay -> Settings.canDrawOverlays(ctx)
    }

    /** What is missing right now. The app reads this, never the phone, once it is started. */
    private val _missing = MutableStateFlow<List<Need>>(emptyList())
    val missing: StateFlow<List<Need>> = _missing.asStateFlow()

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false

    /** Idempotent: observers and the one reader are set up on the first call, and the first read happens now. */
    fun start(context: Context) {
        if (started) return
        started = true
        val ctx = context.applicationContext
        // One reader for everything that asks: a request only wakes it, so a burst of changes costs one read.
        _missing.value = Need.entries.filterNot { ok(ctx, it) }
        scope.launch {
            for (ignored in wake) {
                val m = withContext(Dispatchers.Default) { Need.entries.filterNot { ok(ctx, it) } }
                if (m != _missing.value) _missing.value = m
            }
        }
        runCatching {
            ctx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false,
                object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) { refresh() }
                },
            )
        }
        scope.launch { VdLink.links.collect { refresh() } }
        // The model key is ours, so it reaches us as a preference change rather than a system event.
        ctx.getSharedPreferences("llm", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener { _, _ -> refresh() }
        runCatching {
            ctx.getSystemService(android.net.ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { refresh() }
                    override fun onLost(network: android.net.Network) { refresh() }
                    override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) { refresh() }
                },
            )
        }
    }

    /** Asks the one reader for a fresh look (screen resumed, a system event). Cheap: it coalesces. */
    fun refresh() { if (started) wake.trySend(Unit) }
}

/** What the app shows: the one shared answer, read where the screens already read state. */
@Composable
fun rememberMissing(): List<Need> {
    val ctx = LocalContext.current.applicationContext
    remember(ctx) { Readiness.start(ctx) }
    LaunchedEffect(ctx) { Readiness.refresh() }
    return Readiness.missing.collectAsState().value
}

/** Opens the place that fixes a need. Notifications ask in place; the model opens our own page. */
@Composable
fun rememberFixer(openModel: () -> Unit, openPairing: (() -> Unit)? = null): (Need) -> Unit {
    val ctx = LocalContext.current
    val activity = ctx.findActivity()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return { need ->
        when (need) {
            Need.Accessibility -> ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Need.Unlock -> ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Need.Notifications -> {
                val fallback = notificationFallback(activity, ctx)
                if (fallback == null) {
                    NotificationAsk.rememberAsked(ctx)
                    ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ctx.startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            Need.Model -> openModel()
            Need.Network -> ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Need.Pairing -> openPairing?.invoke() ?: ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // The app's own page: battery ("Unrestricted") is one tap in from there on every skin we know.
            Need.Battery -> ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Need.Overlay -> ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/**
 * What "Set up" does for notifications (AUDIT B8): null means "ask the system now"; otherwise this
 * is the page to open. Denied twice, or revoked in settings, the system dialog would not appear at
 * all, and a silent tap is exactly the bug.
 */
internal fun notificationFallback(activity: android.app.Activity?, ctx: Context): Intent? =
    if (canAskNotifications(activity, ctx)) null else notificationSettings(ctx)

/**
 * Whether the system dialog can still do anything (AUDIT B8).
 *
 * Android gives no direct "permanently denied" answer: `shouldShowRequestPermissionRationale` is
 * false both before the first ask and after a final denial. The one thing that separates them is
 * whether we asked before, so that is remembered. Granted, or asked-and-still-denied → false, and
 * the caller opens the app's notification settings instead of a tap that does nothing.
 */
internal fun canAskNotifications(activity: android.app.Activity?, ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < 33) return false
    if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return false
    if (activity == null) return false
    return !NotificationAsk.hasAsked(ctx)
}

/** Whether we ever showed the system notification dialog; only the fallback needs to know. */
internal object NotificationAsk {
    private const val PREFS = "app"
    private const val KEY = "notification_asked"

    fun hasAsked(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY, false)

    fun rememberAsked(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY, true).commit()
    }

    /** Tests only: forget the flag so the "first ask" path can be exercised again. */
    fun resetForTest(ctx: Context) {
        prefs(ctx).edit().remove(KEY).commit()
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** The system page for this app's notifications, on every API level we support. */
internal fun notificationSettings(ctx: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)

private fun Context.findActivity(): android.app.Activity? {
    var c: Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return null
}

@Composable
internal fun needTitle(n: Need, link: VdLink.Link) = stringResource(when (n) {
    Need.Accessibility -> R.string.need_access; Need.Model -> R.string.need_model; Need.Unlock -> R.string.need_unlock; Need.Notifications -> R.string.need_notify; Need.Network -> R.string.need_network
    Need.Pairing -> when (link) {
        VdLink.Link.Down -> R.string.need_pairing_down
        VdLink.Link.Connecting -> R.string.need_pairing_connecting
        else -> R.string.need_pairing
    }
    Need.Battery -> R.string.need_battery; Need.Overlay -> R.string.need_overlay
})

@Composable
internal fun vdLink(): VdLink.Link = VdLink.links.collectAsState(VdLink.link).value

/** Ticked means true right now: a pairing that is not connected has no tick. [link] is read by the caller, once and always. */
internal fun needOk(n: Need, missing: List<Need>, link: VdLink.Link): Boolean = n !in missing && (n != Need.Pairing || link == VdLink.Link.Up)

/** The one filled "go fix it" capsule: the word and a Lucide chevron, never the word alone. */
@Composable
internal fun GoChip(text: String, modifier: Modifier = Modifier, fontSize: androidx.compose.ui.unit.TextUnit = IosType.footnote) {
    val t = tint
    Row(modifier.heightIn(min = 32.dp).clip(CircleShape).background(t.solid).padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(text, style = TextStyle(color = t.onSolid, fontSize = fontSize, fontWeight = FontWeight.SemiBold))
        GlyphIcon(Glyph.Chevron, t.onSolid, size = IconSize.small, weight = IconStroke.bold)
    }
}

internal fun needFix(n: Need, link: VdLink.Link): Int = if (n == Need.Pairing && link == VdLink.Link.Down) R.string.mode_reconnect else R.string.need_fix

@Composable
private fun needWhy(n: Need) = stringResource(when (n) {
    Need.Accessibility -> R.string.need_access_why; Need.Model -> R.string.need_model_why; Need.Unlock -> R.string.need_unlock_why; Need.Notifications -> R.string.need_notify_why; Need.Network -> R.string.need_network
    Need.Pairing -> R.string.need_pairing_why; Need.Battery -> R.string.need_battery_why; Need.Overlay -> R.string.need_overlay_why
})

/** The checklist rows; open rows carry only their action pill, completed rows show a subtle check + label (layout over labels). */
@Composable
fun NeedRows(missing: List<Need>, fix: (Need) -> Unit, items: List<Need> = checklist, highlightNext: Boolean = true) {
    val t = tint
    val link = vdLink()
    // F4 (11-29): six identical "去开启" read as noise. The next one to do gets the one filled button; the rest are plain rows.
    // UIREVIEW3 P0: one filled button per page — the optional group gets one only once the required ones are done.
    val next = if (highlightNext) items.indexOfFirst { !needOk(it, missing, link) } else -1
    items.forEachIndexed { i, n ->
        val ok = needOk(n, missing, link)
        val actionable = n in missing || !ok
        SettingRow(needTitle(n, link), sub = needWhy(n), last = i == items.lastIndex, chevron = !ok && i != next,
            trailing = {
                if (ok) Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    GlyphIcon(Glyph.Check, t.green, size = IconSize.small, weight = IconStroke.bold)
                    BasicText(stringResource(R.string.setup_item_enabled), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
                } else if (i == next) {
                    GoChip(stringResource(needFix(n, link)), Modifier.padding(start = 8.dp), IosType.subheadline)
                }
            },
            onClick = if (actionable) ({ fix(n) }) else null)
    }
}

/** Settings → 连接与权限: required checklist with progress, optional items separated, three-step check with full-width action outside card. */
@Composable
fun SetupPage(onBack: () -> Unit, openModel: () -> Unit, openPairing: (() -> Unit)? = null) {
    val missing = rememberMissing()
    val fix = rememberFixer(openModel, openPairing)
    val link = vdLink()
    val ctx = LocalContext.current
    // SET01: the green marks the owner acts on come from things that happened on this phone, this time. The
    // checklist above says what the *settings* say; this says what the app managed to do — and it is the one the
    // page's footer reports, so a listed-but-unbound service can no longer read as ready.
    val session = remember { dev.pocketagent.m0c.selfcheck.SetupSession(ctx) }
    var problems by remember { mutableStateOf(emptyList<dev.pocketagent.m0c.selfcheck.SetupProblem>()) }
    LaunchedEffect(Unit) { problems = currentProblems(ctx) }
    val check by session.state.collectAsState()
    val unavailable by session.unavailable.collectAsState()
    val required = remember { checklist.filterNot { it in optionalNeeds } }
    val optional = remember { checklist.filter { it in optionalNeeds } }
    val requiredLeft = required.count { !needOk(it, missing, link) }
    GroupedPage(stringResource(R.string.setup_title), onBack) {
        Section(
            header = if (requiredLeft == 0) stringResource(R.string.settings_all_set) else stringResource(R.string.settings_missing, requiredLeft),
            footer = stringResource(if (requiredLeft == 0) R.string.setup_all_ok else R.string.setup_footer),
        ) { NeedRows(missing, fix, required) }
        if (optional.isNotEmpty()) {
            Section(header = stringResource(R.string.setup_optional_section)) { NeedRows(missing, fix, optional, highlightNext = requiredLeft == 0) }
        }
        SetupCheckCard(check, unavailable, running = session.busy) { session.start() }
        FullCheckCard()
        ProblemRows(problems, fix, onRepair = { problems = currentProblems(ctx) })
        AutoRepairRows(ctx) { problems = currentProblems(ctx) }
    }
}

/** The three steps as they ran, with their own facts; nothing here is a tick read off a setting. */
@Composable
private fun SetupCheckCard(state: dev.pocketagent.m0c.selfcheck.SetupCheckState, unavailable: String?, running: Boolean, run: () -> Unit) {
    val t = tint
    Section(stringResource(R.string.setup_check_title), footer = stringResource(
        when {
            unavailable != null -> R.string.setup_check_unavailable
            !state.ended -> R.string.setup_check_footer
            state.allPassed -> R.string.setup_check_all_ok
            else -> R.string.setup_check_failed_short
        }, unavailable.orEmpty(),
    )) {
        dev.pocketagent.m0c.selfcheck.SetupStep.entries.forEachIndexed { i, step ->
            val r = state.of(step)
            SettingRow(
                stringResource(setupStepTitle(step)),
                sub = r.detail ?: stringResource(setupStepWhy(step)),
                last = i == dev.pocketagent.m0c.selfcheck.SetupStep.entries.lastIndex, chevron = false,
                leading = { SetupStepMark(r) },
                trailing = {
                    if (r.status == dev.pocketagent.m0c.selfcheck.SetupStatus.Failed) BasicText(
                        stringResource(R.string.setup_status_skipped), Modifier.padding(start = 8.dp),
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption),
                    )
                },
            )
        }
    }
    Spacer(Modifier.height(Space.m))
    MainButton(
        stringResource(if (state.ended) R.string.setup_check_again else R.string.setup_check_run),
        enabled = !running,
        icon = if (state.ended) Glyph.Retry else Glyph.Play,
    ) { run() }
}

/**
 * The full device check (SC, Mika's self-check items): ten real probes, each judged by what it made happen. The rows
 * only appear once it has run, so the page does not show ten grey circles before anything happened; the by-design
 * absences (browser, sandbox, app copies) are never rows at all.
 */
@Composable
private fun FullCheckCard() {
    val ctx = LocalContext.current
    val zh = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language.startsWith("zh")
    val session = remember { dev.pocketagent.agent.selfcheck.SelfCheckWiring.session(ctx, language = { if (zh) "zh" else "en" }) }
    DisposableEffect(Unit) { onDispose { session.cancel() } }
    val state by session.state.collectAsState()
    val unavailable by session.unavailable.collectAsState()
    val rows = state.results.filterNot { it.check.byDesign }
    val phase = state.phase
    val ran = phase != dev.pocketagent.selfcheck.SelfCheckState.Phase.Idle
    val failed = rows.count { it.status == dev.pocketagent.selfcheck.CheckStatus.Failed }
    Spacer(Modifier.height(Space.l))
    Section(stringResource(R.string.setup_full_title), footer = when {
        unavailable != null -> stringResource(R.string.setup_check_unavailable, unavailable.orEmpty())
        phase == dev.pocketagent.selfcheck.SelfCheckState.Phase.Done && failed == 0 -> stringResource(R.string.setup_full_all_ok, rows.size)
        phase == dev.pocketagent.selfcheck.SelfCheckState.Phase.Done -> stringResource(R.string.setup_full_some_failed, failed)
        else -> stringResource(R.string.setup_full_footer)
    }) {
        if (!ran) {
            SettingRow(stringResource(R.string.setup_full_title), sub = stringResource(R.string.setup_full_why), last = true, chevron = false)
        } else rows.forEachIndexed { i, r ->
            val fix = r.fix?.let { dev.pocketagent.selfcheck.SelfCheckReport.fixText(it, if (zh) "zh" else "en") }
            val sub = when (r.status) {
                dev.pocketagent.selfcheck.CheckStatus.Pending -> null
                dev.pocketagent.selfcheck.CheckStatus.Running -> stringResource(R.string.setup_check_running)
                dev.pocketagent.selfcheck.CheckStatus.Skipped -> r.blockedBy?.let {
                    stringResource(R.string.setup_full_skipped_by, dev.pocketagent.selfcheck.SelfCheckReport.label(it, if (zh) "zh" else "en"))
                } ?: r.detail.ifBlank { null }
                else -> listOfNotNull(r.detail.ifBlank { null }, fix).joinToString("\n").ifBlank { null }
            }
            SettingRow(
                dev.pocketagent.selfcheck.SelfCheckReport.label(r.check, if (zh) "zh" else "en"),
                sub = sub, last = i == rows.lastIndex, chevron = false,
                leading = { FullCheckMark(r.status) },
            )
        }
    }
    Spacer(Modifier.height(Space.m))
    val running = phase == dev.pocketagent.selfcheck.SelfCheckState.Phase.Running
    MainButton(
        stringResource(if (running) R.string.setup_full_stop else if (ran) R.string.setup_check_again else R.string.setup_full_run),
        icon = if (running) Glyph.Stop else if (ran) Glyph.Retry else Glyph.Play,
    ) { if (running) session.cancel() else session.start() }
}

@Composable
private fun FullCheckMark(s: dev.pocketagent.selfcheck.CheckStatus) {
    val t = tint
    when (s) {
        dev.pocketagent.selfcheck.CheckStatus.Passed -> StatusMark(true)
        dev.pocketagent.selfcheck.CheckStatus.Failed -> StatusMark(false)
        // Usable with a limit: a green ring, not the full green — the row's own sentence names the limit.
        dev.pocketagent.selfcheck.CheckStatus.Partial -> Box(
            Modifier.size(22.dp).clip(CircleShape).background(t.green.copy(alpha = 0.18f)), contentAlignment = Alignment.Center,
        ) { GlyphIcon(Glyph.Check, t.green, size = IconSize.small, weight = IconStroke.bold) }
        dev.pocketagent.selfcheck.CheckStatus.Running -> Box(
            Modifier.size(22.dp).clip(CircleShape).background(t.blueSoft), contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(8.dp).clip(CircleShape).background(t.blue)) }
        else -> Box(Modifier.size(22.dp).clip(CircleShape).background(t.tertiaryFill))
    }
}

@Composable
private fun SetupStepMark(r: dev.pocketagent.m0c.selfcheck.SetupStepResult) {
    val t = tint
    when (r.status) {
        dev.pocketagent.m0c.selfcheck.SetupStatus.Passed -> StatusMark(true)
        // A filled dot, not a spinner: this build has no Material theme, and the row's own "正在跑…" line already says
        // what is happening.
        dev.pocketagent.m0c.selfcheck.SetupStatus.Running -> Box(
            Modifier.size(22.dp).clip(CircleShape).background(t.blueSoft), contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(8.dp).clip(CircleShape).background(t.blue)) }
        dev.pocketagent.m0c.selfcheck.SetupStatus.Failed -> StatusMark(false)
        else -> Box(Modifier.size(22.dp).clip(CircleShape).background(t.tertiaryFill))
    }
}

private fun setupStepTitle(s: dev.pocketagent.m0c.selfcheck.SetupStep): Int = when (s) {
    dev.pocketagent.m0c.selfcheck.SetupStep.LINK -> R.string.setup_step_link
    dev.pocketagent.m0c.selfcheck.SetupStep.TREE -> R.string.setup_step_tree
    dev.pocketagent.m0c.selfcheck.SetupStep.ACT -> R.string.setup_step_act
}

private fun setupStepWhy(s: dev.pocketagent.m0c.selfcheck.SetupStep): Int = when (s) {
    dev.pocketagent.m0c.selfcheck.SetupStep.LINK -> R.string.setup_step_link_why
    dev.pocketagent.m0c.selfcheck.SetupStep.TREE -> R.string.setup_step_tree_why
    dev.pocketagent.m0c.selfcheck.SetupStep.ACT -> R.string.setup_step_act_why
}

/**
 * Every blocking state this phone has, each with the one sentence that says why and the one button that opens the
 * page that fixes it. The list is [dev.pocketagent.m0c.selfcheck.problems], so it is the same list the tests drive.
 */
@Composable
private fun ProblemRows(problems: List<dev.pocketagent.m0c.selfcheck.SetupProblem>, fix: (Need) -> Unit, onRepair: () -> Unit) {
    if (problems.isEmpty()) return
    val t = tint
    val ctx = LocalContext.current
    val repairer = remember { dev.pocketagent.m0c.selfcheck.SetupRepairer(ctx) }
    val scope = rememberCoroutineScope()
    var last by remember { mutableStateOf<String?>(null) }
    Section(stringResource(R.string.setup_problems)) {
        problems.forEachIndexed { i, p ->
            val facts = remember(problems) { currentFacts(ctx) }
            val repair = dev.pocketagent.m0c.selfcheck.allowedRepair(p, facts)
            SettingRow(
                stringResource(setupProblemTitle(p)), sub = stringResource(setupProblemWhy(p)), last = i == problems.lastIndex, chevron = false,
                leading = { StatusMark(false) },
                trailing = {
                    BasicText(
                        stringResource(if (repair != null) R.string.setup_fix_restart_access else problemFixLabel(p)),
                        Modifier.padding(start = 8.dp).clip(CircleShape).background(t.tertiaryFill)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold),
                    )
                },
                onClick = {
                    when (repair) {
                        dev.pocketagent.m0c.selfcheck.SetupRepair.TurnOnWirelessDebugging -> scope.launch {
                            last = describe(ctx, repairer.turnOnWirelessDebugging())
                            onRepair()
                        }
                        dev.pocketagent.m0c.selfcheck.SetupRepair.RestartAccessibility -> scope.launch {
                            last = describe(ctx, repairer.restartAccessibility())
                            onRepair()
                        }
                        null -> setupProblemFix(p)?.let { fix(it) }
                    }
                },
            )
        }
    }
    last?.let { BasicText(it, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 17.sp)) }
}

/** The two switches that let the app repair the system for itself. Both off until the owner says so. */
@Composable
private fun AutoRepairRows(ctx: android.content.Context, changed: () -> Unit) {
    val consent = remember { dev.pocketagent.m0c.care.AccessibilityConsentPrefs(ctx) }
    val wireless = remember { dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs(ctx) }
    var a11y by remember { mutableStateOf(consent.consent == dev.pocketagent.m0c.care.RepairConsent.Allowed) }
    var adb by remember { mutableStateOf(wireless.allowed) }
    Section {
        SettingRow(stringResource(R.string.setup_auto_access), sub = stringResource(R.string.setup_auto_access_why), chevron = false,
            trailing = { SwitchDot(a11y, stringResource(R.string.setup_auto_access)) { a11y = !a11y; consent.consent = if (a11y) dev.pocketagent.m0c.care.RepairConsent.Allowed else dev.pocketagent.m0c.care.RepairConsent.AskFirst; consent.asked = true; changed() } },
            onClick = { a11y = !a11y; consent.consent = if (a11y) dev.pocketagent.m0c.care.RepairConsent.Allowed else dev.pocketagent.m0c.care.RepairConsent.AskFirst; consent.asked = true; changed() })
        SettingRow(stringResource(R.string.setup_auto_wireless), sub = stringResource(R.string.setup_auto_wireless_why), chevron = false, last = true,
            trailing = { SwitchDot(adb, stringResource(R.string.setup_auto_wireless)) { adb = !adb; wireless.allowed = adb; wireless.asked = true; changed() } },
            onClick = { adb = !adb; wireless.allowed = adb; wireless.asked = true; changed() })
    }
}

/**
 * What the page says after an attempt, for every outcome.
 *
 * Internal rather than inline because these sentences are the whole feedback the owner gets: "turned back by the
 * system" and "no channel" are different problems with different next steps, and a test can hold them apart only if
 * the mapping is a function.
 */
internal fun describe(ctx: android.content.Context, r: dev.pocketagent.m0c.care.SwitchResult): String = when (r) {
    dev.pocketagent.m0c.care.SwitchResult.Done, dev.pocketagent.m0c.care.SwitchResult.AlreadyOn -> ctx.getString(R.string.setup_repair_on)
    is dev.pocketagent.m0c.care.SwitchResult.TurnedBack -> ctx.getString(R.string.setup_repair_turned_back)
    is dev.pocketagent.m0c.care.SwitchResult.Failed -> ctx.getString(R.string.setup_repair_failed, r.detail)
    dev.pocketagent.m0c.care.SwitchResult.NoChannel -> ctx.getString(R.string.setup_repair_no_channel)
}

internal fun describe(ctx: android.content.Context, r: dev.pocketagent.m0c.care.RepairResult): String = when (r) {
    dev.pocketagent.m0c.care.RepairResult.Repaired -> ctx.getString(R.string.setup_repair_access_done)
    dev.pocketagent.m0c.care.RepairResult.NoChannel -> ctx.getString(R.string.setup_repair_no_channel)
    is dev.pocketagent.m0c.care.RepairResult.Failed -> ctx.getString(R.string.setup_repair_failed, r.detail)
}

internal fun setupProblemTitle(p: dev.pocketagent.m0c.selfcheck.SetupProblem): Int = when (p) {
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoNetwork -> R.string.setup_problem_no_network
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotWifi -> R.string.setup_problem_not_wifi
    dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingOff -> R.string.setup_problem_wireless_off
    dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingUnreadable -> R.string.setup_problem_wireless_unreadable
    dev.pocketagent.m0c.selfcheck.SetupProblem.LinkDown -> R.string.setup_problem_link_down
    dev.pocketagent.m0c.selfcheck.SetupProblem.PairingRevoked -> R.string.setup_problem_revoked
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotPaired -> R.string.setup_problem_not_paired
    dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityOff -> R.string.setup_problem_access_off
    dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityPaused -> R.string.setup_problem_access_paused
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotificationsDenied -> R.string.setup_problem_notifications
    dev.pocketagent.m0c.selfcheck.SetupProblem.BatteryRestricted -> R.string.setup_problem_battery
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoModelKey -> R.string.setup_problem_model
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoLock -> R.string.setup_problem_lock
}

internal fun setupProblemWhy(p: dev.pocketagent.m0c.selfcheck.SetupProblem): Int = when (p) {
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoNetwork -> R.string.setup_problem_no_network_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotWifi -> R.string.setup_problem_not_wifi_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingOff -> R.string.setup_problem_wireless_off_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.WirelessDebuggingUnreadable -> R.string.setup_problem_wireless_unreadable_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.LinkDown -> R.string.setup_problem_link_down_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.PairingRevoked -> R.string.setup_problem_revoked_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotPaired -> R.string.setup_problem_not_paired_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityOff -> R.string.setup_problem_access_off_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.AccessibilityPaused -> R.string.setup_problem_access_paused_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.NotificationsDenied -> R.string.setup_problem_notifications_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.BatteryRestricted -> R.string.setup_problem_battery_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoModelKey -> R.string.setup_problem_model_why
    dev.pocketagent.m0c.selfcheck.SetupProblem.NoLock -> R.string.setup_problem_lock_why
}

private fun problemFixLabel(p: dev.pocketagent.m0c.selfcheck.SetupProblem): Int = when (p.fix) {
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenWifiSettings -> R.string.setup_fix_wifi
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenWirelessDebugging -> R.string.setup_fix_wireless
    dev.pocketagent.m0c.selfcheck.SetupFix.Reconnect -> R.string.setup_fix_reconnect
    dev.pocketagent.m0c.selfcheck.SetupFix.RePair -> R.string.setup_fix_repair
    dev.pocketagent.m0c.selfcheck.SetupFix.Pair -> R.string.setup_fix_pair
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenAccessibility, dev.pocketagent.m0c.selfcheck.SetupFix.RestartAccessibility -> R.string.setup_fix_access
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenNotifications -> R.string.setup_fix_notifications
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenBattery -> R.string.setup_fix_battery
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenModel -> R.string.setup_fix_model
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenSecurity -> R.string.setup_fix_lock
}

/**
 * The need a fix opens, so every problem reuses the navigation the checklist already has.
 *
 * `null` means the page itself handles it (the pairing page, a reconnect); a [Need] means [rememberFixer] knows the
 * system page.
 */
internal fun setupProblemFix(p: dev.pocketagent.m0c.selfcheck.SetupProblem): Need? = when (p.fix) {
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenWifiSettings -> Need.Network
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenWirelessDebugging -> Need.Pairing
    dev.pocketagent.m0c.selfcheck.SetupFix.Reconnect, dev.pocketagent.m0c.selfcheck.SetupFix.RePair, dev.pocketagent.m0c.selfcheck.SetupFix.Pair -> Need.Pairing
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenAccessibility, dev.pocketagent.m0c.selfcheck.SetupFix.RestartAccessibility -> Need.Accessibility
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenNotifications -> Need.Notifications
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenBattery -> Need.Battery
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenModel -> Need.Model
    dev.pocketagent.m0c.selfcheck.SetupFix.OpenSecurity -> Need.Unlock
}

/** The facts as of now; one function so the page's two sections cannot disagree. */
internal fun currentFacts(ctx: android.content.Context): dev.pocketagent.m0c.selfcheck.SetupFacts =
    dev.pocketagent.m0c.selfcheck.SetupFactsReader.read(ctx, modelKey = ModelHub.ready(ctx))

internal fun currentProblems(ctx: android.content.Context): List<dev.pocketagent.m0c.selfcheck.SetupProblem> =
    dev.pocketagent.m0c.selfcheck.problems(currentFacts(ctx))

/** The needs that stop a task, in the order the chat notice picks from. Notifications never block one. */
fun blocking(missing: List<Need>) = missing.filter { it != Need.Notifications && it !in vdOnly }

/** Needed for the agent's own screen only: the main-screen path runs without them, so they never block a task here. */
private val vdOnly = setOf(Need.Pairing, Need.Battery, Need.Overlay)

/**
 * The chat's one-line notice: only the most important blocking need, with its fix, amber over the field.
 * It slides down when something is missing; when that thing gets fixed it turns green and says so for a
 * moment before it folds away, so the owner sees their trip to system settings worked.
 */
@Composable
fun IssueNotice(missing: List<Need>, fix: (Need) -> Unit, modifier: Modifier = Modifier) {
    val t = tint
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    // U7 (tt 11-30): no screen lock blocks only the confirmation of a send, and the run says so then; as a standing
    // amber bar over every chat it took a line of the screen for tasks that never send. Home's checklist keeps it.
    val top = blocking(missing).firstOrNull { it != Need.Unlock }
    var shown by remember { mutableStateOf(top) }
    var fixed by remember { mutableStateOf(false) }
    LaunchedEffect(top) {
        val was = shown
        if (top == null && was != null) {
            fixed = true; haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
            delay(1400); fixed = false; shown = null // clock: how long "fixed" is said, not motion
        } else { fixed = false; shown = top }
    }
    // BCD-D D3: the bar used to empty itself the moment its need went away (the text became "" because `shown`
    // was already null) and only then fold, and the list above jumped up by the bar's height in one frame. It now
    // keeps saying what was fixed while it folds, and gives the height back on the same curve it was taken
    // (motion-recipes §7: a fold is the one place a layout property may move, and it is short).
    var last by remember { mutableStateOf<Need?>(null) }
    if (shown != null) last = shown
    val trans = remember { androidx.compose.animation.core.MutableTransitionState(false) }
    trans.targetState = shown != null
    // After the fold the old text goes, so the bar is measurably gone and a fresh need can re-use it.
    LaunchedEffect(trans.isIdle, trans.currentState) { if (trans.isIdle && !trans.currentState) last = null }
    val content = if (shown != null) shown else last
    androidx.compose.animation.AnimatedVisibility(trans, modifier,
        // Over the field now: it grows up from the field and folds back down into it.
        enter = androidx.compose.animation.expandVertically(Physics.fold(), expandFrom = androidx.compose.ui.Alignment.Bottom) + androidx.compose.animation.fadeIn(Physics.quick()),
        exit = androidx.compose.animation.shrinkVertically(Physics.fold(), shrinkTowards = androidx.compose.ui.Alignment.Bottom) + androidx.compose.animation.fadeOut(Physics.quick())) {
        val need = content ?: return@AnimatedVisibility
        val fill by androidx.compose.animation.animateColorAsState(if (fixed) t.green.copy(alpha = .16f) else t.amberSoft, Physics.quick(), label = "fill")
        val ink = if (fixed) t.green else t.amberInk
        Row(
            Modifier.padding(horizontal = Space.l).fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(fill)
                .clickable(enabled = !fixed, role = Role.Button) { fix(need) }.padding(start = Space.m, end = Space.m, top = Space.s, bottom = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 11-22: the mark sits on the first line's centre; centred on the block it floated beside line two of three.
            val firstLine = Modifier.align(Alignment.Top).padding(top = with(androidx.compose.ui.platform.LocalDensity.current) { ((18.sp.toPx() - (if (fixed) 14 else 8).dp.toPx()) / 2).coerceAtLeast(0f).toDp() })
            if (fixed) GlyphIcon(Glyph.Check, t.green, firstLine, size = IconSize.small, weight = IconStroke.bold) else Box(firstLine.size(Space.s).clip(CircleShape).background(t.amber))
            Spacer(Modifier.width(Space.m))
            BasicText(stringResource(if (fixed) R.string.issue_fixed else when (need) {
                Need.Network -> R.string.issue_network; Need.Accessibility -> R.string.issue_access; Need.Model -> R.string.issue_model; else -> R.string.issue_unlock }),
                Modifier.weight(1f), style = TextStyle(color = ink, fontSize = IosType.subheadline, lineHeight = 18.sp))
            if (!fixed) {
                BasicText(stringResource(R.string.need_fix), Modifier.padding(start = Space.s), style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                GlyphIcon(Glyph.Chevron, ink, Modifier.padding(start = 2.dp), size = IconSize.small, weight = IconStroke.bold)
            }
        }
    }
}

private data class WelcomePage(val face: MascotState, val title: Int, val body: Int)

/**
 * First launch: what it does → what it needs → the line it never crosses → the checklist.
 * Skip leaves for the app at once (the chat notice keeps asking for what is missing); shown once,
 * and again from Settings.
 */
@Composable
fun Welcome(onDone: () -> Unit, openModel: () -> Unit) {
    val t = tint
    val pages = listOf(
        WelcomePage(MascotState.Wave, R.string.welcome_1_title, R.string.welcome_1_body),
        WelcomePage(MascotState.PhoneUse, R.string.welcome_2_title, R.string.welcome_2_body),
        WelcomePage(MascotState.Idle, R.string.welcome_3_title, R.string.welcome_3_body),
    )
    val pager = rememberPagerState { pages.size + 1 }
    val scope = rememberCoroutineScope()
    val missing = rememberMissing()
    val fix = rememberFixer(openModel)
    val last = pager.currentPage == pages.size
    Column(Modifier.fillMaxSize().background(t.page).statusBarsPadding().navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(52.dp)) {
            if (!last) dev.pocketagent.appui.ui.kit.MiodoActionPill(
                text = stringResource(R.string.names_skip),
                onClick = onDone,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = Space.s),
                tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Neutral,
            )
        }
        HorizontalPager(pager, Modifier.weight(1f)) { i ->
            if (i < pages.size) {
                val p = pages[i]
                // Each page settles in as it arrives: the picture lifts a little, the words follow.
                val near = 1f - kotlin.math.abs(pager.currentPage - i + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
                Column(Modifier.fillMaxSize().padding(horizontal = Space.x3), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    // Full-body companion artwork with soft ambient glow (no circular crop on large hero visual).
                    Box(
                        Modifier.size(216.dp)
                            .graphicsLayer { translationY = (1f - near) * 24.dp.toPx(); alpha = .4f + .6f * near }
                            .drawBehind {
                                val r = size.minDimension / 2f
                                drawCircle(
                                    Brush.radialGradient(listOf(t.blue.copy(alpha = if (t.dark) 0.22f else 0.14f), t.blue.copy(alpha = 0f)), center, r),
                                    radius = r,
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        dev.pocketagent.appui.mascot.Mascot(p.face, Modifier.size(176.dp), description = agentName())
                    }
                    Spacer(Modifier.height(Space.xl))
                    BasicText(stringResource(p.title, agentName()), style = TextStyle(color = t.label, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center))
                    Spacer(Modifier.height(Space.m))
                    BasicText(stringResource(p.body), Modifier.graphicsLayer { alpha = near },
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body, lineHeight = 22.sp, textAlign = TextAlign.Center))
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.l), verticalArrangement = Arrangement.Center) {
                    BasicText(stringResource(R.string.welcome_4_title), Modifier.padding(horizontal = Space.l),
                        style = TextStyle(color = t.label, fontSize = 22.sp, fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.height(Space.s))
                    BasicText(stringResource(R.string.welcome_4_body), Modifier.padding(horizontal = Space.l),
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body, lineHeight = 21.sp))
                    Section { NeedRows(missing, fix) }
                }
            }
        }
        Row(Modifier.align(Alignment.CenterHorizontally).padding(vertical = Space.l), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            repeat(pages.size + 1) { i ->
                val on by animateFloatAsState(if (pager.currentPage == i) 1f else 0f, Physics.press(), label = "dot")
                Box(Modifier.height(7.dp).width((7 + 11 * on).dp).clip(CircleShape).background(if (on > .5f) t.label else t.tertiaryLabel))
            }
        }
        MainButton(stringResource(if (last) R.string.welcome_start else R.string.welcome_next), Modifier.padding(horizontal = Space.xxl).padding(bottom = Space.m), icon = if (last) Glyph.Check else Glyph.Chevron) {
            if (last) onDone() else if (!pager.isScrollInProgress) scope.launch { pager.animateScrollToPage(pager.currentPage + 1, animationSpec = Physics.page()) } // P1-8: a double tap does not skip a page
        }
    }
}
