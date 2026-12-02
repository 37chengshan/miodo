package dev.pocketagent.appui.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.agent.RunMode
import dev.pocketagent.appui.LiveOverlay
import dev.pocketagent.appui.R
import dev.pocketagent.m0c.display.DebugConnectionState
import dev.pocketagent.m0c.display.DebugDisconnectReason
import dev.pocketagent.m0c.display.WirelessDebugging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/*
 * VD mode's own pages (VD-UI-ALIGN v1 A + G): the ready card in the chat, the pairing guide, how a task runs,
 * and the diagnostics. The device side (S1) plugs into [VdLink]; until it does, the pages say so plainly.
 */

/** What the pages read from the device layer. S1 sets [port] when wireless debugging is wired in. */
object VdLink {
    private val ports = MutableStateFlow<WirelessDebugging?>(null)
    var port: WirelessDebugging?
        get() = ports.value
        set(v) { ports.value = v }

    /** The one answer every surface shows (the chip, the ready card, Setup): a stored pairing is not a connection. */
    enum class Link { NotPaired, Connecting, Down, Up }
    fun linkOf(s: DebugConnectionState?): Link = when (s) {
        is DebugConnectionState.Ready -> Link.Up
        DebugConnectionState.Connecting -> Link.Connecting
        is DebugConnectionState.Disconnected -> Link.Down
        null, DebugConnectionState.Unpaired, DebugConnectionState.Pairing, DebugConnectionState.AuthorizationRevoked -> Link.NotPaired
    }
    val link: Link get() = linkOf(port?.state?.value)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val links: kotlinx.coroutines.flow.Flow<Link> = ports.flatMapLatest { it?.state ?: kotlinx.coroutines.flow.flowOf(null) }.map(::linkOf)

    /** Paired at some point: a dropped connection still counts, an unpaired or revoked one does not. */
    fun paired(): Boolean = when (port?.state?.value) {
        // Pairing is the attempt itself, not a pairing: the steps and the button must stay while it waits.
        null, DebugConnectionState.Unpaired, DebugConnectionState.AuthorizationRevoked, DebugConnectionState.Pairing -> false
        else -> true
    }
}

/** The owner's stored choice of how a task runs (the agent reads it when a task starts; S4 freezes it per run). */
object RunModePref {
    private const val KEY = "run_mode"
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)
    fun get(ctx: Context): RunMode = runCatching { RunMode.valueOf(prefs(ctx).getString(KEY, null)!!) }.getOrDefault(RunMode.Auto)
    fun set(ctx: Context, m: RunMode) { prefs(ctx).edit().putString(KEY, m.name).apply() }
}

/** How to handle an app that OEM jump prompts/singleTask land on the main screen when virtual display was requested. */
object MainDisplayFallbackPref {
    const val KEY = "main_display_fallback_policy"
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)
    fun get(ctx: Context): dev.pocketagent.agent.MainDisplayFallbackPolicy =
        runCatching { dev.pocketagent.agent.MainDisplayFallbackPolicy.valueOf(prefs(ctx).getString(KEY, null)!!) }
            .getOrDefault(dev.pocketagent.agent.MainDisplayFallbackPolicy.PullBackToVirtual)
    fun set(ctx: Context, p: dev.pocketagent.agent.MainDisplayFallbackPolicy) {
        prefs(ctx).edit().putString(KEY, p.name).apply()
    }
}

/**
 * What the home ready card lists: every blocking item of the setup checklist (F9, 11-27: it used to list the three VD
 * items only, so home said "3 left" while Settings said "5 left" and a missing model key never showed on home).
 * The overlay stays optional and lives in Setup only.
 */
val vdNeeds = checklist.filterNot { it in optionalNeeds }

/**
 * The chat's "get ready" card on the home page (replaces the one-line accessibility notice there): the three
 * open items in order, each with a button straight to the place that fixes it; a fixed one leaves the card, and the
 * card folds away when none is left.
 *
 * F6a/SET01: the ticks above are the *settings'* answer. The line under them (and the Check button) is the app's own:
 * it runs the three-step check that really connects, reads a tree and taps. A listed-but-unbound service reads as
 * "done" to the settings and as a failed check here, and the second one is the one the owner can trust.
 */
@Composable
fun ReadyCard(missing: List<Need>, fix: (Need) -> Unit, modifier: Modifier = Modifier) {
    val t = tint
    val link = vdLink()
    // Only what is still open: a ticked row is noise on the first screen (Setup keeps the full list with ticks).
    val open = vdNeeds.filterNot { needOk(it, missing, link) }
    val left = open.size
    val ctx = LocalContext.current
    val session = remember { dev.pocketagent.m0c.selfcheck.SetupSession(ctx) }
    val check by session.state.collectAsState()
    AnimatedVisibility(left > 0, modifier, enter = androidx.compose.animation.fadeIn(Physics.quick()),
        exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Top) + fadeOut(Physics.quick())) {
        val shape = RoundedCornerShape(Radius.card)
        Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().solidCard(shape).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(stringResource(R.string.ready_title), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                BasicText(stringResource(R.string.ready_left, left), style = TextStyle(color = t.amberInk, fontSize = IosType.caption, fontWeight = FontWeight.Medium))
            }
            open.forEachIndexed { i, n ->
                Row(Modifier.clip(RoundedCornerShape(Radius.icon)).clickable(role = Role.Button) { fix(n) }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatusMark(false)
                    BasicText(needTitle(n, link), Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                    // F4 (11-29): one filled button for the next thing to do; the rest are rows that open the same fix.
                    if (i == 0) BasicText(stringResource(needFix(n, link)), Modifier.heightIn(min = 32.dp).clip(CircleShape).background(t.solid)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                        style = TextStyle(color = t.onSolid, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
                    else GlyphIcon(Glyph.Chevron, t.tertiaryLabel, size = IconSize.small, weight = IconStroke.regular)
                }
            }
            // The actual check (F6a): on home it speaks only when it ran and failed; "not checked yet" and the
            // Check button live on the Setup page, so the first screen carries one message, not two.
            if (check.ended && !check.allPassed) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BasicText(
                    stringResource(
                        when {
                            !check.ended -> R.string.ready_not_checked
                            check.allPassed -> R.string.setup_check_all_ok
                            else -> R.string.ready_checked
                        },
                        check.passed,
                    ),
                    Modifier.weight(1f),
                    style = TextStyle(color = if (check.ended && check.allPassed) t.secondaryLabel else t.amberInk, fontSize = IosType.footnote, lineHeight = 16.sp),
                )
                BasicText(stringResource(if (check.ended) R.string.setup_check_again else R.string.ready_check_now),
                    Modifier.heightIn(min = 32.dp).clip(CircleShape).background(t.tertiaryFill)
                        .clickable(role = Role.Button, enabled = !session.busy) { session.start() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

/** Settings → 运行方式: automatic, its own screen only, or my screen. */
@Composable
fun RunModePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(RunModePref.get(ctx)) }
    var mainFallback by remember { mutableStateOf(MainDisplayFallbackPref.get(ctx)) }
    GroupedPage(stringResource(R.string.run_mode), onBack) {
        Section(footer = stringResource(R.string.run_footer)) {
            RunMode.entries.forEachIndexed { i, m ->
                SettingRow(stringResource(runModeName(m)), sub = stringResource(when (m) { RunMode.Auto -> R.string.run_auto_sub; RunMode.VirtualOnly -> R.string.run_virtual_sub; RunMode.Foreground -> R.string.run_foreground_sub }),
                    last = i == RunMode.entries.lastIndex, chevron = false,
                    trailing = { if (mode == m) GlyphIcon(Glyph.Check, tint.blue, size = IconSize.medium, weight = IconStroke.bold) },
                    onClick = { mode = m; RunModePref.set(ctx, m) })
            }
        }
        Section(header = stringResource(R.string.main_fallback_section), footer = stringResource(R.string.main_fallback_footer)) {
            dev.pocketagent.agent.MainDisplayFallbackPolicy.entries.forEachIndexed { i, policy ->
                SettingRow(
                    stringResource(
                        when (policy) {
                            dev.pocketagent.agent.MainDisplayFallbackPolicy.PullBackToVirtual -> R.string.main_fallback_pull_back
                            dev.pocketagent.agent.MainDisplayFallbackPolicy.ContinueInForeground -> R.string.main_fallback_foreground
                        },
                    ),
                    sub = stringResource(
                        when (policy) {
                            dev.pocketagent.agent.MainDisplayFallbackPolicy.PullBackToVirtual -> R.string.main_fallback_pull_back_sub
                            dev.pocketagent.agent.MainDisplayFallbackPolicy.ContinueInForeground -> R.string.main_fallback_foreground_sub
                        },
                    ),
                    last = i == dev.pocketagent.agent.MainDisplayFallbackPolicy.entries.lastIndex,
                    chevron = false,
                    trailing = { if (mainFallback == policy) GlyphIcon(Glyph.Check, tint.blue, size = IconSize.medium, weight = IconStroke.bold) },
                    onClick = { mainFallback = policy; MainDisplayFallbackPref.set(ctx, policy) },
                )
            }
        }
    }
}

fun runModeName(m: RunMode) = when (m) { RunMode.Auto -> R.string.run_auto; RunMode.VirtualOnly -> R.string.run_virtual; RunMode.Foreground -> R.string.run_foreground }

@Composable
fun pairingStateText(s: DebugConnectionState?): String = stringResource(when (s) {
    null -> R.string.pair_state_none
    DebugConnectionState.Unpaired -> R.string.pair_state_unpaired
    DebugConnectionState.Pairing -> R.string.pair_state_pairing
    DebugConnectionState.Connecting -> R.string.pair_state_connecting
    is DebugConnectionState.Ready -> R.string.pair_state_ready
    DebugConnectionState.AuthorizationRevoked -> R.string.pair_state_revoked
    is DebugConnectionState.Disconnected -> R.string.pair_state_down
})

/**
 * Settings → 无线调试, the Shizuku way: the code is never typed on this page. Leaving the system's pairing
 * dialog closes its pairing service, so the code goes into our notification instead (the shade opens over the
 * dialog without dismissing it). This page only says where things stand, the three steps, and one button that
 * starts listening and opens Developer options in the same tap.
 */
@Composable
fun PairingPage(onBack: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val port = VdLink.port
    val state = port?.state?.collectAsState()?.value
    // Walkthrough 11-21: a wait that ran out (or failed) went back to "not paired" with the reason only in a notification.
    val ending = port?.lastEnding?.collectAsState()?.value
    // G8: the device layer's own reading (heartbeat parse, lease re-creations), no longer a placeholder nobody wrote.
    val diag by dev.pocketagent.m0c.display.VdDiagnostics.state.collectAsState()
    // The code arrives through a notification, so without them pairing cannot finish; Readiness re-reads on resume.
    val notifyOff = Need.Notifications in Readiness.missing.collectAsState().value
    val fix = rememberFixer(openModel = {})
    // Walkthrough 11-20: on a phone whose developer options were never turned on, the old button landed on the
    // platform's "not available" stub and nothing happened. Read again on resume: the owner comes back from turning it on.
    fun readDevOn() = android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    var devOn by remember { mutableStateOf(readDevOn()) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { devOn = readDevOn(); onPauseOrDispose {} }
    GroupedPage(stringResource(R.string.pair_title), onBack) {
        Section {
            val ok = state is DebugConnectionState.Ready
            // Only the accessibility service can build the connection: with it off, "reconnect" did nothing (11-24).
            val noService = Need.Accessibility in Readiness.missing.collectAsState().value
            val why = when (state) {
                is DebugConnectionState.Disconnected -> stringResource(if (noService) R.string.pair_why_service else when (state.reason) {
                    DebugDisconnectReason.NETWORK_LOST -> R.string.pair_why_network
                    DebugDisconnectReason.DEBUGGING_DISABLED -> R.string.pair_why_disabled
                    DebugDisconnectReason.CONNECTION_TIMEOUT -> R.string.pair_why_timeout
                    // Paired and not connected: the code did not expire, so saying it did would be a lie the
                    // owner cannot act on.
                    DebugDisconnectReason.LINK_FAILED -> R.string.pair_why_link
                })
                DebugConnectionState.AuthorizationRevoked -> stringResource(R.string.pair_why_revoked)
                DebugConnectionState.Pairing -> stringResource(R.string.pair_why_waiting)
                DebugConnectionState.Unpaired -> when (ending) {
                    dev.pocketagent.m0c.display.PairingNotice.WaitExpired -> stringResource(R.string.pair_why_expired)
                    is dev.pocketagent.m0c.display.PairingNotice.Failed -> stringResource(when (ending.reason) {
                        dev.pocketagent.m0c.display.PairingFailure.WRONG_CODE -> R.string.pair_why_code
                        dev.pocketagent.m0c.display.PairingFailure.NO_PORT -> R.string.pair_why_no_port
                        dev.pocketagent.m0c.display.PairingFailure.DEBUGGING_OFF -> R.string.pair_why_disabled
                        dev.pocketagent.m0c.display.PairingFailure.OTHER -> R.string.pair_why_failed
                    })
                    else -> null
                }
                null -> stringResource(R.string.pair_not_wired)
                else -> null
            }
            StatusRow(stringResource(R.string.pair_title), pairingStateText(state), if (ok) t.green else t.amberInk, why, ok,
                last = state !is DebugConnectionState.Disconnected && !VdLink.paired())
            if (state is DebugConnectionState.Disconnected) {
                // Walkthrough 11-20: with wireless debugging off (every reboot turns it off) the old row armed for
                // minutes with no sign of life. Off → the row takes the owner to the switch; on → it shows it is
                // connecting until the attempt ends. adb_wifi_enabled is a global setting any app may read.
                var reconnecting by remember { mutableStateOf(false) }
                var wirelessOn by remember(state) {
                    mutableStateOf(android.provider.Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1)
                }
                // F6a (Mika's setup-guide:188–:194): with the owner's switch on, the app turns the system switch back
                // on itself instead of sending them to Developer options. Never without it, and never quietly: the
                // result — including "the system put it back" — is said on this page.
                val repairer = remember { dev.pocketagent.m0c.selfcheck.SetupRepairer(ctx) }
                var said by remember { mutableStateOf<String?>(null) }
                SettingRow(
                    stringResource(when { noService -> R.string.pair_turn_on_service; reconnecting -> R.string.pair_state_connecting; wirelessOn -> R.string.pair_reconnect; else -> R.string.pair_turn_on_wireless }),
                    titleColor = if (reconnecting) t.secondaryLabel else t.blue, chevron = false, last = !VdLink.paired(),
                    onClick = {
                        if (noService) { fix(Need.Accessibility); return@SettingRow }
                        if (reconnecting) return@SettingRow
                        if (!wirelessOn) {
                            openWirelessDebugging(ctx)
                            // Only when allowed: the page offers the switch page first and the write second, so a
                            // refusal leaves the owner with a route rather than a dead tap.
                            if (dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs(ctx).allowed) {
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) { repairer.turnOnWirelessDebugging() }
                                    said = when (result) {
                                        dev.pocketagent.m0c.care.SwitchResult.Done, dev.pocketagent.m0c.care.SwitchResult.AlreadyOn -> {
                                            wirelessOn = true
                                            ctx.getString(R.string.setup_repair_on)
                                        }
                                        is dev.pocketagent.m0c.care.SwitchResult.TurnedBack -> ctx.getString(R.string.setup_repair_turned_back)
                                        is dev.pocketagent.m0c.care.SwitchResult.Failed -> ctx.getString(R.string.setup_repair_failed, result.detail)
                                        else -> ctx.getString(R.string.setup_repair_no_channel)
                                    }
                                }
                            }
                        }
                        scope.launch { reconnecting = true; try { runCatching { port.reconnect() } } finally { reconnecting = false } }
                    },
                )
                said?.let { BasicText(it, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 16.sp)) }
            }
            // Forgetting deletes the key, so it asks first; the safe answer is the big button.
            var askForget by remember { mutableStateOf(false) }
            if (VdLink.paired()) SettingRow(stringResource(R.string.pair_forget), titleColor = t.red, chevron = false, last = true,
                onClick = { askForget = true })
            if (askForget) ConfirmCard(stringResource(R.string.pair_forget_title), stringResource(R.string.pair_forget_body),
                confirm = stringResource(R.string.pair_forget_confirm), cancel = stringResource(R.string.pair_forget_keep),
                onConfirm = { askForget = false; scope.launch { runCatching { port?.forget() } } }, onCancel = { askForget = false })
        }
        if (!VdLink.paired()) {
            Section(stringResource(if (devOn) R.string.pair_steps else R.string.pair_steps_four), footer = stringResource(R.string.pair_footer)) {
                val first = if (devOn) 1 else 2
                if (!devOn) StepRow(1, stringResource(R.string.pair_step0), stringResource(R.string.pair_step0_sub))
                StepRow(first, stringResource(R.string.pair_step1), stringResource(R.string.pair_step1_sub))
                StepRow(first + 1, stringResource(R.string.pair_step2), stringResource(R.string.pair_step2_sub))
                StepRow(first + 2, stringResource(R.string.pair_step3), stringResource(R.string.pair_step3_sub), last = true)
            }
            Spacer(Modifier.height(16.dp))
            val waiting = state == DebugConnectionState.Pairing
            MainButton(stringResource(when {
                notifyOff -> R.string.pair_allow_notify
                !devOn -> R.string.pair_enable_dev
                waiting -> R.string.pair_open_dev
                else -> R.string.pair_start
            }), enabled = port != null) {
                if (notifyOff) { fix(Need.Notifications); return@MainButton }
                if (!devOn) {
                    runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    return@MainButton
                }
                if (!waiting) port?.beginPairing()
                openWirelessDebugging(ctx)
            }
            if (waiting) BasicText(stringResource(R.string.pair_cancel),
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button) { port?.cancelPairing() }
                    .wrapContentHeight(Alignment.CenterVertically),
                style = TextStyle(color = t.blue, fontSize = IosType.body, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
        }
        // F9: the diagnostics only once there is something in them; three rows of "—" told the owner nothing (11-23 D3).
        if (diag.displayId != null || diag.lastBeatAtMs != null || diag.reconnects > 0) Section(stringResource(R.string.pair_diag)) {
            val none = stringResource(R.string.diag_none)
            SettingRow(stringResource(R.string.diag_display), value = diag.displayId?.toString() ?: none, chevron = false)
            DiagHeartbeatRow(diag.lastBeatAtMs, none)
            SettingRow(stringResource(R.string.diag_reconnects), value = diag.reconnects.toString(), chevron = false, last = true)
        }
    }
}

@Composable
private fun DiagHeartbeatRow(lastBeatAtMs: Long?, none: String) {
    val t = tint
    SettingRow(
        title = stringResource(R.string.diag_beat),
        chevron = false,
        trailing = {
            if (lastBeatAtMs == null) {
                BasicText(none, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body))
            } else {
                ElapsedClock(
                    sinceMs = lastBeatAtMs,
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.body),
                ) { sec -> stringResource(R.string.diag_ago, sec) }
            }
        },
    )
}

/** Developer options, scrolled to Wireless debugging where the skin honours the highlight key (AOSP does). */
private fun openWirelessDebugging(ctx: Context) {
    runCatching {
        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * The pairing status: mark, title and state on one line, the reason under them at full width. As a SettingRow the
 * reason was squeezed between the title and the state value, and at 2x font it wrapped to five or six lines.
 */
@Composable
private fun StatusRow(title: String, value: String, valueColor: androidx.compose.ui.graphics.Color, why: String?, ok: Boolean, last: Boolean) {
    val t = tint
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)) {
            // The mark sits on the title's line, not centred on the whole block.
            Box(Modifier.heightIn(min = with(LocalDensity.current) { 22.sp.toDp() }), contentAlignment = Alignment.Center) { StatusMark(ok) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(title, Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.body))
                    BasicText(value, Modifier.padding(start = 12.dp), maxLines = 1, style = TextStyle(color = valueColor, fontSize = IosType.body))
                }
                if (why != null) BasicText(why, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 16.sp))
            }
        }
        if (!last) Box(Modifier.padding(start = 60.dp).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

/** High-contrast badge colors (background to ink) for numbered pairing steps; both modes exceed WCAG AA 4.5:1. */
internal fun stepBadgeColors(t: Tint): Pair<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> =
    if (t.dark) androidx.compose.ui.graphics.Color(0xFF1A3A63) to androidx.compose.ui.graphics.Color(0xFFA8D1FF)
    else t.blueSoft to androidx.compose.ui.graphics.Color(0xFF0052CC)

@Composable
private fun StepRow(n: Int, title: String, sub: String, last: Boolean = false) {
    val (bg, ink) = stepBadgeColors(tint)
    SettingRow(title, sub = sub, chevron = false, last = last, leading = {
        // Sized in sp so the circle grows with the number it holds: at 2x font a 24dp circle vanished behind its digit.
        val d = with(LocalDensity.current) { 24.sp.toDp() }
        Box(Modifier.size(d).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            BasicText(n.toString(), style = TextStyle(color = ink, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
        }
    })
}

/** How smooth the live picture is (tt 2026-11-18: 60 by default; 30 / 60 / 90 / 120). The phone's own refresh rate caps it. */
object LiveFpsPref {
    /** The same closed set the settings parser accepts; the phone's own refresh rate caps each choice. */
    val choices = dev.pocketagent.agent.settings.SettingId.FPS.map { it.toInt() }

    /** Shared with the settings port: a rate set by saying so is the rate the stream reads. */
    const val KEY = "live_fps"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(
        dev.pocketagent.appui.settings.SettingsKeys.APP, Context.MODE_PRIVATE,
    )

    /** Read by the stream when it starts and whenever the owner changes it. */
    val current = MutableStateFlow(60)

    /**
     * M04: the rate can also be changed by saying so. The listener keeps [current] in step with the store, so an
     * open live window follows a "把帧率改成 60" without reopening the page.
     *
     * Held on the object: SharedPreferences keeps listeners weakly, and this one must outlive the call that
     * registered it.
     */
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
        if (key != KEY) return@OnSharedPreferenceChangeListener
        current.value = changed.getInt(KEY, 60).takeIf { it in choices } ?: 60
    }

    /** The store instance the listener was registered on; a different one (a test's fresh context) re-registers. */
    private var listeningTo: android.content.SharedPreferences? = null

    fun load(ctx: Context) {
        val prefs = prefs(ctx)
        if (listeningTo !== prefs) {
            listeningTo?.unregisterOnSharedPreferenceChangeListener(listener)
            prefs.registerOnSharedPreferenceChangeListener(listener)
            listeningTo = prefs
        }
        current.value = prefs.getInt(KEY, 60).takeIf { it in choices } ?: 60
    }

    fun set(ctx: Context, fps: Int) { prefs(ctx).edit().putInt(KEY, fps).apply(); current.value = fps }
}

/** Settings → 实时画面: the unified accessibility floating capsule, vision fallback, and the frame rate. */
@Composable
fun LiveViewPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var overlayOn by remember { mutableStateOf(LiveOverlay.enabled(ctx)) }
    var visionOn by remember { mutableStateOf(dev.pocketagent.agent.vision.VisionPref.enabled(ctx)) }
    val a11yMissing = Need.Accessibility in Readiness.missing.collectAsState().value
    LaunchedEffect(Unit) { LiveFpsPref.load(ctx) }
    val fps by LiveFpsPref.current.collectAsState()
    GroupedPage(stringResource(R.string.live_view), onBack) {
        Section(footer = if (a11yMissing) stringResource(R.string.capsule_a11y_hint) else null) {
            SettingRow(
                stringResource(R.string.overlay_toggle),
                sub = stringResource(R.string.capsule_overlay_sub),
                chevron = false,
                last = true,
                trailing = {
                    SwitchDot(overlayOn, stringResource(R.string.overlay_toggle)) {
                        overlayOn = !overlayOn
                        LiveOverlay.setEnabled(ctx, overlayOn)
                    }
                },
                onClick = {
                    if (a11yMissing && !overlayOn) {
                        overlayOn = true
                        LiveOverlay.setEnabled(ctx, true)
                        runCatching { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    } else {
                        overlayOn = !overlayOn
                        LiveOverlay.setEnabled(ctx, overlayOn)
                    }
                },
            )
        }
        Section {
            SettingRow(stringResource(R.string.vision_fallback_toggle), sub = stringResource(R.string.vision_fallback_sub),
                chevron = false, last = true, trailing = { SwitchDot(visionOn) },
                onClick = {
                    visionOn = !visionOn
                    dev.pocketagent.agent.vision.VisionPref.setEnabled(ctx, visionOn)
                })
        }
        Section(stringResource(R.string.live_fps), footer = stringResource(R.string.live_fps_footer)) {
            LiveFpsPref.choices.forEachIndexed { i, f ->
                SettingRow(stringResource(R.string.live_fps_value, f), last = i == LiveFpsPref.choices.lastIndex, chevron = false,
                    trailing = { if (fps == f) GlyphIcon(Glyph.Check, tint.blue, size = IconSize.medium, weight = IconStroke.bold) },
                    onClick = { LiveFpsPref.set(ctx, f) })
            }
        }
    }
}
