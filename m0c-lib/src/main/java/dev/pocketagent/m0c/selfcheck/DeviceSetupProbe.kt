/*
 * F6a: the three-step readiness check, wired to this device layer.
 *
 * The steps and their rules are `SetupCheck.kt`; this is the port, and it deliberately borrows the *same* pieces the
 * compatibility self-check uses (`DeviceSelfCheckPort`) instead of growing a second input path:
 *
 *  - "connect" reads the link the app would actually use — a service, a `Ready` pairing and a shell transport — so a
 *    stored key with no connection fails here rather than later inside a task (F10's "paired is not connected");
 *  - "read tree" opens our own inbox on the agent's display and counts what a model would see;
 *  - "act" taps the message field **through `ApprovalEngine.submit`** and insists the field took focus, which is the
 *    only observable difference a tap on that target produces.
 *
 * Nothing here is a tick read from a setting. SET01's whole requirement is that the page's green marks come from
 * things that happened on this phone, this time.
 */
package dev.pocketagent.m0c.selfcheck

import android.util.Log
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.DebugConnectionState
import dev.pocketagent.m0c.display.VdPairing
import dev.pocketagent.selfcheck.SelfCheckTarget

/**
 * [SetupProbe] over one real virtual display.
 *
 * One instance is one run; [close] is idempotent and runs on every way out. The port is created lazily inside the
 * steps rather than in the constructor, so a check that never runs costs no display.
 */
class DeviceSetupProbe(
    private val service: M0cService? = M0cService.instance,
    /** Where the shell comes from; a seam so a test can hand in a fake without a service. */
    private val shellUp: () -> Boolean = { service?.shell() != null },
    private val pairing: () -> DebugConnectionState? = { VdPairing.current()?.state?.value },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : SetupProbe {

    private var port: DeviceSelfCheckPort? = null
    private var closed = false

    private fun requirePort(): DeviceSelfCheckPort {
        check(!closed) { "the readiness check is already over" }
        val svc = service ?: throw IllegalStateException("the phone-control service is not running")
        return port ?: DeviceSelfCheckPort(svc, svc).also { port = it }
    }

    override fun connect(): String {
        val svc = service ?: throw IllegalStateException("the phone-control service is not running")
        val state = pairing()
        val detail = when (state) {
            is DebugConnectionState.Ready -> "paired and connected"
            DebugConnectionState.Connecting -> throw IllegalStateException("the link is still connecting")
            is DebugConnectionState.Disconnected -> throw IllegalStateException("paired but not connected (${state.reason.name.lowercase()})")
            DebugConnectionState.AuthorizationRevoked -> throw IllegalStateException("the system removed this pairing; pair again")
            DebugConnectionState.Unpaired, null -> throw IllegalStateException("not paired")
            DebugConnectionState.Pairing -> throw IllegalStateException("a pairing is in progress")
        }
        if (!shellUp()) throw IllegalStateException("connected, but no shell could be built")
        // Read one thing through the shell: a transport object that cannot answer is not a connection.
        val probe = runCatching { svc.shell()?.exec("id -u", timeoutMs = PROBE_MS)?.trim() }
            .getOrElse { throw IllegalStateException("the shell did not answer: ${it.javaClass.simpleName}") }
        if (probe.isNullOrEmpty()) throw IllegalStateException("the shell returned nothing")
        log("setup link: $detail, uid=$probe")
        return "$detail as uid $probe"
    }

    override fun readTree(): String {
        val p = requirePort()
        p.ensureDisplay()
        if (!p.openTarget()) throw IllegalStateException("the agent screen's target did not open")
        val tree = p.treeForSetup()
        if (tree.isEmpty()) throw IllegalStateException("the agent screen's tree was empty")
        val labelled = tree.count { it.substringAfter(": ", "").isNotBlank() }
        log("setup tree: ${tree.size} elements, $labelled labelled")
        return "${tree.size} elements, $labelled labelled"
    }

    override fun act(): String {
        val p = requirePort()
        p.tapForSetup(SelfCheckTarget.INPUT_LABEL)
        if (!p.focusedFieldNow()) throw IllegalStateException("the field did not take focus after the tap")
        log("setup act: tap on the message field took focus")
        return "tap on the message field took focus"
    }

    override fun close() {
        if (closed) return
        closed = true
        port?.let { runCatching { it.release() }.onFailure { e -> log("setup release failed: ${e.javaClass.simpleName}") } }
        port = null
    }

    private companion object {
        const val TAG = "PA-SETUP"
        const val PROBE_MS = 5_000
    }
}
