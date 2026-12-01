package dev.pocketagent.m0c.display

import android.content.Context
import android.util.Log
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.pairing.Pairing
import kotlinx.coroutines.launch
import java.io.File

/**
 * VD-PROD-B: builds the one wireless-debugging link this app has, and arms it when there is a pairing.
 *
 * Two things have to be true for a task to run on a virtual display, and this is where both are decided:
 * the owner paired once (a key in `files/pairing`), and a shell was built from that key by
 * [M0cService.armPairingTransport]. Nothing here invents a credential: a missing key means there is nothing to
 * arm, and the app says so instead of failing later in the middle of a task.
 *
 * [install] is idempotent and is meant to be called once from the app's start-up, so `VdLink.port` and this
 * object are the same instance rather than a new one per page (two instances would mean two different answers
 * to "is it connected").
 */
object VdPairing {

    private const val TAG = "M0C-VD-LINK"

    @Volatile
    private var link: PairingWirelessDebugging? = null

    /** Where a state change is recorded, so the device legs can point at a transition instead of a log line. */
    @Volatile
    private var record: ((String, Map<String, Any?>) -> Unit)? = null

    /** Called once with the service's recorder when the app starts; null in a unit test. */
    fun observeWith(recorder: (event: String, fields: Map<String, Any?>) -> Unit) {
        record = recorder
    }

    /**
     * Registers [service] as where an arm should install its shell.
     *
     * Called when the accessibility service connects: arming needs it, so until then there is nothing to arm
     * into. Kept separate from [install] because the app can start long before accessibility is granted.
     */
    @Volatile
    private var service: M0cService? = null

    fun attachService(service: M0cService) {
        this.service = service
        // Boot/process re-assembly: the accessibility service can outlive the Activity (it is started by the
        // system after a reboot), so the link must exist before armIfPaired can do anything. install() is idempotent.
        runCatching { install(service) }
            .onFailure { Log.w(TAG, "link install at attach failed: ${it.javaClass.simpleName}", it) }
        if (link == null) Log.w(TAG, "attach could not install a pairing link")
        // A pairing made in an earlier session is armed here, once the shell has somewhere to go.
        armIfPaired()
        link?.let { PairingCodeReader.triggerScanIfReady(service, it) }
    }

    /**
     * The connection state, for a caller that needs to tell "never paired" from "paired but not connected".
     *
     * ENGINE-1124 F12: `shell() == null` used to mean both, so a task on a paired-but-disconnected phone said "not
     * paired" and sent the owner to set up pairing they had already done. `null` here means the link was never
     * installed (no pairing feature at all); otherwise it is the one state the page shows.
     */
    fun connectionState(): DebugConnectionState? = link?.state?.value

    /**
     * The same value as a flow, for a caller that has to *follow* it (ENGINE-1124 review 11).
     *
     * Before install there is no link and no state; this then emits [DebugConnectionState.Unpaired] once and
     * completes, so a UI badge does not sit on a null it can never resolve.
     */
    fun connectionStateFlow(): kotlinx.coroutines.flow.Flow<DebugConnectionState> {
        val state = link?.state
        return state ?: kotlinx.coroutines.flow.flowOf(DebugConnectionState.Unpaired)
    }

    fun install(context: Context): PairingWirelessDebugging {
        link?.let { return it }
        return synchronized(this) {
            link ?: build(context).also { subject ->
                link = subject
                PairingForegroundService.bind(subject)
                runCatching { subject.startAutoRearm() }
                // Every transition, recorded: "did it reach Connecting" is otherwise only visible in a log
                // line that the next run overwrites.
                val seen = java.util.concurrent.atomic.AtomicReference<DebugConnectionState>()
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    subject.state.collect { state ->
                        val previous = seen.getAndSet(state)
                        if (previous != state) {
                            record?.invoke(
                                "vd-state",
                                mapOf("from" to (previous?.toString() ?: "none"), "to" to state.toString()),
                            )
                        }
                    }
                }
            }
        }
    }

    fun current(): PairingWirelessDebugging? = link

    /**
     * One bounded arm attempt, on a worker thread, and only when a pairing key exists.
     *
     * The key is what makes this cheap to call: with no key there is nothing to try, and calling [arm] anyway
     * would build a transport that can only be refused.
     */
    fun armIfPaired() {
        val subject = link ?: return
        val svc = service ?: return
        if (!subject.hasPairingKey()) {
            Log.i(TAG, "arm skipped: no pairing key")
            return
        }
        if (subject.state.value is DebugConnectionState.Ready) return
        Thread({
            val ok = svc.armPairingTransport()
            Log.i(TAG, "arm at start ok=$ok")
        }, "vd-arm-start").start()
    }

    private fun build(context: Context): PairingWirelessDebugging {
        val app = context.applicationContext
        val dir = { File(app.filesDir, "pairing").apply { mkdirs() }.absolutePath }
        return PairingWirelessDebugging(
            pairingDir = dir,
            pairer = { host, port, code, storeDir ->
                val result = Pairing.pair(host = host, port = port, code = code, storeDir = storeDir ?: dir())
                // The detail never contains the code (Pairing builds it from exception text only), and without
                // it a failed attempt is indistinguishable from a wrong code.
                Log.i(TAG, "pair port=$port ok=${result.ok} detail=${result.detail.take(140)}")
                result
            },
            arm = {
                // The shell must be built and installed by the service; without it nothing can launch.
                val svc = service
                svc != null && svc.armPairingTransport()
            },
            startPairingService = { PairingForegroundService.start(app) },
            stopPairingService = { PairingForegroundService.cancel(app) },
            cancelPrompt = { PairingForegroundService.cancelPrompt(app) },
            notice = { PairingForegroundService.post(app, it) },
            // F10: a forgotten pairing must not leave the old shell usable — `armPairingTransport` would answer true
            // for a transport built on the key that was just deleted. The service drops it here, before the state
            // says Unpaired, so nothing can claim a link the owner asked to forget.
            clearProof = {
                LocalAdbEndpoints.forget()
                service?.clearShellTransport("forget")
            },
            // A Wi-Fi/debugging switch took the channel away: the shell and every launch through it are dead.
            // The service clears its transport; old displays are reaped before the next TaskDisplay creates one.
            onTransportLost = { service?.clearShellTransport("link_lost") },
            // Auto-rearm: the pairing page promises that switching wireless debugging on reconnects, so the
            // signals that make that true are watched for as long as the link exists.
            environment = { AndroidPairingEnvironment(app) },
        )
    }
}
