package dev.pocketagent.m0c.display

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * Finds the port the system's "pair with a code" service listens on.
 *
 * This is the same discovery the host's `adb pair` does, and the same shape Shizuku uses: browse
 * `_adb-tls-pairing._tcp`, and accept a record only when both of these hold —
 *
 *  1. the advertised host is one of **this phone's own** interface addresses (the record is multicast, and a
 *     neighbouring device's service answering on the same network is not the one showing the code), and
 *  2. something is actually **listening** on 127.0.0.1:port — the record can outlive the dialog it described,
 *     and pairing against a port that closed under the owner's eyes is a failure that looks like a wrong code.
 *
 * Both checks exist because a stale or foreign record would otherwise be handed to the owner as "found the
 * pairing service", and then the code they typed appears not to work.
 */
class PairingPortFinder(private val context: Context) {

    /**
     * Reports the port each time it changes, until the returned handle is run or [timeoutMs] is up; -1 when it closed.
     *
     * The search goes on after the first port: closing the system's dialog and opening it again starts a new pairing
     * service on a new port, and a code sent to the old one could never work (5560, 11-24).
     */
    fun find(timeoutMs: Long, onPort: (Int) -> Unit): Runnable? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        var discovery: NsdManager.DiscoveryListener? = null
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val lock = Any()
        var resolving = false
        var next: NsdServiceInfo? = null
        var current = -1

        fun report(port: Int) {
            synchronized(lock) {
                if (done.get() || port == current) return
                current = port
            }
            onPort(port)
        }

        // Resolving is single-flight: the same record arrives once per interface. The latest one waits its turn.
        fun resolve(info: NsdServiceInfo) {
            synchronized(lock) {
                if (resolving) { next = info; return }
                resolving = true
            }
            fun ended() {
                val waiting = synchronized(lock) { resolving = false; next.also { next = null } }
                if (waiting != null && !done.get()) resolve(waiting)
            }
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = ended()

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress
                        if (host != null && isLocalAddress(host) && isListening(info.port)) report(info.port)
                        ended()
                    }
                })
            }.onFailure { ended() }
        }

        fun finish() {
            if (!done.compareAndSet(false, true)) return
            runCatching { discovery?.let { nsd.stopServiceDiscovery(it) } }
        }

        discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finish()
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {
                // A record can drop out of mDNS while its dialog is still open: only a closed port is a closed dialog,
                // and an owner half way through the code must not lose the field.
                val port = synchronized(lock) { current }
                if (port > 0 && !isListening(port)) report(-1)
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.startsWith(SERVICE)) return
                resolve(info)
            }
        }

        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery) }
            .onFailure { return null }

        // A timeout still has to clean up the discovery, or it keeps a listener alive after the owner gave up.
        val timer = java.util.Timer("vd-pair-mdns", true)
        timer.schedule(object : java.util.TimerTask() {
            override fun run() {
                finish()
                timer.cancel()
            }
        }, timeoutMs)

        return Runnable {
            timer.cancel()
            finish()
        }
    }

    private fun isLocalAddress(address: String): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence().any { nic ->
            nic.inetAddresses.asSequence().any { it.hostAddress == address || it.hostAddress == address.substringBefore('%') }
        }
    }.getOrDefault(false)

    private fun isListening(port: Int): Boolean = try {
        // ADB pairing binds loopback only, so a bind that succeeds means nothing is there.
        ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", port), 1) }
        false
    } catch (e: IOException) {
        true
    }

    private companion object {
        const val SERVICE = "_adb-tls-pairing._tcp"
    }
}
