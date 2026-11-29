/*
 * F6a: "ready" as something the app proves by doing it, not by reading a setting.
 *
 * Mika's setup guide (docs/setup-guide.md:241) ends in a compatibility self-check that really reads a tree, taps and
 * types on the agent's own screen; its Android side is `selfcheck/AndroidSelfCheck.kt:104`. This file is the small
 * version of that idea for the setup page: three steps — connect, read a tree, perform one action — each of which
 * either happened or did not. There is no "ticked because the setting says so" here, and that is the point of SET01:
 * a stored pairing is not a connection, and a listed service is not a bound one.
 *
 * Two things live here, both plain JVM (no Android imports) so `:m0c-lib:testDebugUnitTest` can drive them:
 *
 *  1. [SetupCheckRunner] — the ordered, per-step-bounded run, with the same skip rule the self-check uses: a step
 *     whose dependency did not pass is *skipped with the reason*, never failed.
 *  2. [SetupFacts] → [problems] — every way this phone can be blocked, each with the one place the owner goes to fix
 *     it. The page owns the words; the decision about *which* problem is showing belongs here, where it can be
 *     asserted without a phone.
 */
package dev.pocketagent.m0c.selfcheck

import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The three things the setup page proves by doing them, in order.
 *
 * Deliberately only three: the full compatibility self-check (`SelfCheck.kt`) is the deep one, and asking a person
 * who just wants to send a message to wait for thirteen items (ten of which run) is how a setup page stops being read.
 */
enum class SetupStep(val key: String, val timeoutMs: Long) {
    /** Build the shell to the phone's own adbd (or confirm it is already up) and read one thing through it. */
    LINK("link", 20_000),

    /** Open our own screen on the agent's display and read its control tree. */
    TREE("tree", 25_000),

    /** Perform one action on that screen through the same gate a task uses, and verify its effect. */
    ACT("act", 20_000),
    ;

    val number: Int get() = ordinal + 1

    /** What must have passed for this step to mean anything. */
    val needs: List<SetupStep>
        get() = when (this) {
            LINK -> emptyList()
            TREE -> listOf(LINK)
            ACT -> listOf(TREE)
        }
}

/** How one step ended. */
enum class SetupStatus { Pending, Running, Passed, Failed, Skipped }

/** One step's result. [detail] is a fact the owner can read ("14 elements, 3 labelled"), never a stack trace. */
data class SetupStepResult(
    val step: SetupStep,
    val status: SetupStatus = SetupStatus.Pending,
    val detail: String? = null,
    val durationMs: Long = 0,
    /** Which step blocked this one, when it was skipped for a dependency. */
    val blockedBy: SetupStep? = null,
) {
    val passed: Boolean get() = status == SetupStatus.Passed
    val final: Boolean get() = status == SetupStatus.Passed || status == SetupStatus.Failed || status == SetupStatus.Skipped
}

/** The whole run, as the page draws it. */
data class SetupCheckState(
    val phase: Phase = Phase.Idle,
    val steps: List<SetupStepResult> = SetupStep.entries.map { SetupStepResult(it) },
    val elapsedMs: Long = 0,
) {
    enum class Phase { Idle, Running, Done, Cancelled }

    fun of(step: SetupStep): SetupStepResult = steps[step.ordinal]

    val ended: Boolean get() = phase == Phase.Done || phase == Phase.Cancelled
    val passed: Int get() = steps.count { it.status == SetupStatus.Passed }
    val failed: Int get() = steps.count { it.status == SetupStatus.Failed }

    /** True when every step ran and passed: the page's one green sentence. A skipped step is not a pass. */
    val allPassed: Boolean get() = ended && steps.all { it.status == SetupStatus.Passed }
}

/**
 * What the device layer does for the three steps.
 *
 * Each method blocks and either answers with a one-line fact or throws; a thrown error becomes that step's failure,
 * and the steps that depended on it are skipped rather than failed. [close] runs on every way out.
 */
interface SetupProbe {
    /** Connect (or confirm the connection) and say what it is. */
    fun connect(): String

    /** Read the agent screen's tree and say what it held. */
    fun readTree(): String

    /** Perform one action and verify its effect. */
    fun act(): String

    /** Releases anything the steps opened (a display, an engine). Called once, on every way out. */
    fun close()
}

/**
 * Runs the three steps in order, each bounded, and publishes progress.
 *
 * Blocking on purpose, exactly like the self-check's runner: the caller runs it on its own thread. Each step runs on
 * a worker of its own because a shell call blocked in a socket read does not answer `interrupt()`, and a setup page
 * that hangs is indistinguishable from an app that broke.
 */
class SetupCheckRunner(
    private val probe: SetupProbe,
    private val now: () -> Long = System::currentTimeMillis,
    private val onProgress: (SetupCheckState) -> Unit = {},
) {
    @Volatile
    var state: SetupCheckState = SetupCheckState()
        private set

    private val started = AtomicBoolean(false)

    /** One instance runs once; a second call returns the finished state instead of running again. */
    fun run(): SetupCheckState {
        if (!started.compareAndSet(false, true)) return state
        val start = now()
        state = SetupCheckState(phase = SetupCheckState.Phase.Running)
        publish()
        try {
            for (step in SetupStep.entries) runOne(step, start)
            state = state.copy(phase = SetupCheckState.Phase.Done, elapsedMs = now() - start)
        } finally {
            runCatching { probe.close() }
            publish()
        }
        return state
    }

    private fun runOne(step: SetupStep, start: Long) {
        step.needs.firstOrNull { !state.steps[it.ordinal].passed }?.let { blocker ->
            set(SetupStepResult(step, SetupStatus.Skipped, "needs ${blocker.key}", blockedBy = blocker))
            return
        }
        val t0 = now()
        set(bounded(step) { perform(step) }.copy(step = step, durationMs = now() - t0))
    }

    /** Runs [body] on its own thread with the step's timeout; a timeout is a failed step, never a hang. */
    private fun bounded(step: SetupStep, body: () -> String): SetupStepResult {
        set(SetupStepResult(step, SetupStatus.Running))
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "setup-${step.key}").apply { isDaemon = true } }
        return try {
            val future: Future<String> = pool.submit<String> { body() }
            SetupStepResult(step, SetupStatus.Passed, future.get(step.timeoutMs, TimeUnit.MILLISECONDS))
        } catch (e: java.util.concurrent.TimeoutException) {
            SetupStepResult(step, SetupStatus.Failed, "timed out after ${step.timeoutMs} ms")
        } catch (e: Exception) {
            val cause = if (e is java.util.concurrent.ExecutionException) e.cause ?: e else e
            SetupStepResult(step, SetupStatus.Failed, describe(cause))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun perform(step: SetupStep): String = when (step) {
        SetupStep.LINK -> probe.connect()
        SetupStep.TREE -> probe.readTree()
        SetupStep.ACT -> probe.act()
    }

    private fun set(result: SetupStepResult) {
        state = state.copy(steps = state.steps.toMutableList().also { it[result.step.ordinal] = result })
        publish()
    }

    private fun publish() = runCatching { onProgress(state) }

    /** The exception's class and message, never its stack: a report read on a phone is not the place for frames. */
    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}"
}

// ---------------------------------------------------------------------------------------------------------------
// Facts → problems
// ---------------------------------------------------------------------------------------------------------------

/** What the phone says right now, as one value, so "what is wrong" is a function of it and not of a UI's memory. */
data class SetupFacts(
    /** Any network at all. */
    val network: Boolean = true,
    /** On Wi-Fi specifically: wireless debugging is a Wi-Fi feature, and a cellular link cannot reach the phone's adbd. */
    val wifi: Boolean = true,
    /** `Settings.Global.adb_wifi_enabled` as read: null when this ROM has no such setting or refuses the read. */
    val wirelessDebuggingOn: Boolean? = null,
    /** Whether a paired shell exists, so the switch above could be written by us. */
    val wirelessDebuggingWritable: Boolean = false,
    val pairing: Pairing = Pairing.NotPaired,
    /** A2: listed and bound are different failures; both mean "the app cannot see the screen". */
    val accessibilityListed: Boolean = false,
    val accessibilityBound: Boolean = false,
    val notificationsAllowed: Boolean = true,
    /** Whether the notification dialog can still do anything — false once it was denied for good. */
    val notificationsAskable: Boolean = true,
    val batteryUnrestricted: Boolean = true,
    val modelKey: Boolean = false,
    val deviceSecure: Boolean = false,
    /** The owner allowed us to turn these back on (both default to off — see `care/Accessibility.kt`). */
    val consentAccessibility: Boolean = false,
    val consentWirelessDebugging: Boolean = false,
) {
    /** The pairing as the link reports it: a key on disk is [Paired]; only a live shell is [Connected]. */
    enum class Pairing { NotPaired, Paired, Connected, Revoked }
}

/** The one place the owner goes to clear a problem. Each maps to a system page or one of our own pages. */
enum class SetupFix {
    /** The system's Wi-Fi list. */
    OpenWifiSettings,

    /**
     * The system's wireless-debugging switch, scrolled to it.
     *
     * One page for three causes on purpose: a reboot, a network the phone has not been allowed on yet, and a switch
     * the owner turned off by hand are indistinguishable from what an app may read, and all three are cleared from
     * the same screen (Mika's setup guide, "遇到问题").
     */
    OpenWirelessDebugging,

    /** A bounded re-connect for the existing pairing, from the page itself. */
    Reconnect,

    /** Forget the pairing and start again. */
    RePair,

    /** Start a first pairing. */
    Pair,

    /** The system's accessibility list. */
    OpenAccessibility,

    /** Ask us to remove-and-add the service, which is the only thing that rebinds it. */
    RestartAccessibility,

    /** Our own notification prompt, or the app's notification settings once asking is pointless. */
    OpenNotifications,

    /** The app's battery page, "Unrestricted". */
    OpenBattery,

    /** Our own model page. */
    OpenModel,

    /** The system's security page, for a lock screen. */
    OpenSecurity,
}

/**
 * One blocking state.
 *
 * The order of the entries is the order the page shows them: network first (nothing else can work without it), then
 * the link, then the screen, then our own settings. [fix] is not decoration — a state with no entry point is a state
 * the owner cannot act on, which is the bug this list exists to prevent.
 */
enum class SetupProblem(val fix: SetupFix) {
    /** No network at all. */
    NoNetwork(SetupFix.OpenWifiSettings),

    /** On cellular: wireless debugging cannot be reached, and the page that fixes it is the Wi-Fi list. */
    NotWifi(SetupFix.OpenWifiSettings),

    /** The switch exists and is off: after a reboot, on a network not allowed yet, or turned off by hand. */
    WirelessDebuggingOff(SetupFix.OpenWirelessDebugging),

    /** This ROM has no readable `adb_wifi_enabled`: the switch page is still the only place to look. */
    WirelessDebuggingUnreadable(SetupFix.OpenWirelessDebugging),

    /** Paired and the switch is on, but the shell is not up. */
    LinkDown(SetupFix.Reconnect),

    /** The system's pairing was removed (a restore, a "forget" in the system list). */
    PairingRevoked(SetupFix.RePair),

    /** Never paired. */
    NotPaired(SetupFix.Pair),

    /** Not in the system list: force-stopped, or a cleaner removed it. */
    AccessibilityOff(SetupFix.OpenAccessibility),

    /** Listed but not bound: the ROM paused it, and only a remove-and-add rebinds it. */
    AccessibilityPaused(SetupFix.RestartAccessibility),

    /** Denied and not askable any more: a silent system dialog would be a lie. */
    NotificationsDenied(SetupFix.OpenNotifications),

    /** The system may stop a run in the middle. */
    BatteryRestricted(SetupFix.OpenBattery),

    /** Nothing can be planned without a key. */
    NoModelKey(SetupFix.OpenModel),

    /** Nothing can be approved without a lock. */
    NoLock(SetupFix.OpenSecurity),
    ;

    /**
     * Whether this problem stops a *task* — chat and questions never need the link or the screen.
     *
     * The link problems are deliberately all false: a request the model can answer with words, a plan it can make,
     * and a question it can ask all work with the shell down. "Connection error still allows plain chat" is SET01's
     * own sentence, and this is the value that makes it true.
     */
    val blocksTasks: Boolean
        get() = when (this) {
            NotWifi, WirelessDebuggingOff, WirelessDebuggingUnreadable, LinkDown, PairingRevoked, NotPaired, NoNetwork -> false
            AccessibilityOff, AccessibilityPaused -> true
            NotificationsDenied, BatteryRestricted -> false
            NoModelKey, NoLock -> true
        }
}

/**
 * Every problem this phone has right now, most blocking first.
 *
 * A network that is missing short-circuits: without it, the link state is untrustworthy (the system drops wireless
 * debugging when Wi-Fi goes) and telling the owner about five derived symptoms is noise around the one cause. Not
 * Wi-Fi short-circuits the link for the same reason.
 */
fun problems(facts: SetupFacts): List<SetupProblem> {
    val out = ArrayList<SetupProblem>(4)
    if (!facts.network) {
        out += SetupProblem.NoNetwork
        return out
    }
    if (!facts.wifi) {
        out += SetupProblem.NotWifi
        return out
    }
    when (facts.pairing) {
        SetupFacts.Pairing.NotPaired -> out += SetupProblem.NotPaired
        SetupFacts.Pairing.Revoked -> out += SetupProblem.PairingRevoked
        SetupFacts.Pairing.Paired, SetupFacts.Pairing.Connected -> when (facts.wirelessDebuggingOn) {
            null -> out += SetupProblem.WirelessDebuggingUnreadable
            false -> out += SetupProblem.WirelessDebuggingOff
            true -> if (facts.pairing == SetupFacts.Pairing.Paired) out += SetupProblem.LinkDown
        }
    }
    when {
        !facts.accessibilityListed -> out += SetupProblem.AccessibilityOff
        !facts.accessibilityBound -> out += SetupProblem.AccessibilityPaused
    }
    if (!facts.modelKey) out += SetupProblem.NoModelKey
    if (!facts.deviceSecure) out += SetupProblem.NoLock
    if (!facts.notificationsAllowed) out += SetupProblem.NotificationsDenied
    if (!facts.batteryUnrestricted) out += SetupProblem.BatteryRestricted
    return out
}

/**
 * Whether this phone can start a task right now.
 *
 * The chat is deliberately *not* gated on the link: a question, a plan and an answer need a model, not a shell.
 * Deciding it in one place is what makes "a connection error still allows plain chat" a property with a test rather
 * than an accident of which list a need happened to be put in.
 */
fun canStartTask(found: List<SetupProblem>): Boolean = found.none { it.blocksTasks }

/** What we may do about [problem] ourselves, without asking again. */
enum class SetupRepair {
    /** Remove-and-add our component in `enabled_accessibility_services`. */
    RestartAccessibility,

    /** `settings put global adb_wifi_enabled 1`, then read it back. */
    TurnOnWirelessDebugging,
}

/**
 * The repair we may perform for [problem] without asking, or null.
 *
 * Both are Mika's post-pairing automatic steps (docs/setup-guide.md:83, :188–:194), and both need two things this
 * repository always requires: the owner's stored consent, and a channel that can write (`WRITE_SECURE_SETTINGS` via
 * a paired shell). Without them the page offers only the settings route — never a silent attempt.
 */
fun allowedRepair(problem: SetupProblem, facts: SetupFacts): SetupRepair? = when (problem) {
    // No pairing means no shell at all (a stored key is not a connection, F10), so there is nothing to write
    // through even if `wirelessDebuggingWritable` was read optimistically.
    SetupProblem.AccessibilityPaused, SetupProblem.AccessibilityOff ->
        SetupRepair.RestartAccessibility.takeIf {
            facts.consentAccessibility && facts.wirelessDebuggingWritable && facts.pairingConnected()
        }
    SetupProblem.WirelessDebuggingOff ->
        SetupRepair.TurnOnWirelessDebugging.takeIf {
            facts.consentWirelessDebugging && facts.wirelessDebuggingWritable && facts.pairingConnected()
        }
    else -> null
}

/** Whether the link is at least paired (a paired-but-down link still has the transport to arm). */
private fun SetupFacts.pairingConnected(): Boolean =
    pairing == SetupFacts.Pairing.Paired || pairing == SetupFacts.Pairing.Connected

/**
 * The repairs this phone would make on its own right now, in the order they matter.
 *
 * This is the whole "断线修复" policy in one value, so the wiring has no judgement left in it: the switch the system
 * dropped is turned back on, and a service the ROM paused is re-bound — **only** for a phone whose owner turned the
 * matching switch on. Nothing else in the list is ever automatic: a missing key, a lock screen, notifications and
 * pairing are the owner's own actions, and a page that tapped them for them would be a page that lies.
 */
fun autoRepairs(facts: SetupFacts): List<SetupRepair> {
    val out = ArrayList<SetupRepair>(2)
    allowedRepair(SetupProblem.WirelessDebuggingOff, facts)?.let { out += it }
    // Both accessibility states are the same repair: the list is read before anything is written, so "removed" and
    // "paused" take the two halves of the same sequence.
    allowedRepair(SetupProblem.AccessibilityPaused, facts)?.let { if (it !in out) out += it }
    allowedRepair(SetupProblem.AccessibilityOff, facts)?.let { if (it !in out) out += it }
    return out
}

/**
 * How many automatic attempts a *loss* is worth before we stop and hand it to the owner.
 *
 * Mika's `AccessibilityRepair` gives up after two (`MAX_ATTEMPTS`), for the same reason: a third attempt means
 * something else is wrong, and a phone that keeps writing its own settings is exactly the pattern OEM cleaners flag.
 * The budget resets when the thing it repairs is healthy again, so a phone that loses the service twice in a week
 * still gets its two attempts the second time.
 */
class RepairBudget(private val max: Int = 2) {
    private var attempts = 0

    /** Whether one more attempt is allowed. */
    @Synchronized
    fun mayTry(): Boolean = attempts < max

    @Synchronized
    fun spent(): Int = attempts

    @Synchronized
    fun record() { attempts++ }

    @Synchronized
    fun reset() { attempts = 0 }
}
