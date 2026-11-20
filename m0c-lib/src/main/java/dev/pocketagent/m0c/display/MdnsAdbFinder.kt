/*
 * Ported from PhoneGo (MIT), commit c46fc0b.
 *   Project:  HKUDS/PhoneGo — https://github.com/HKUDS/PhoneGo
 *   Copyright (c) 2024 xuyifan-0731
 *   Copyright (c) 2025 yangqin-jiang
 * See third_party/phonego/LICENSE and NOTICE.
 *
 * Changes from upstream: package moved; pairing-code, certificate and key
 * logging removed; Intent debug entry points removed; Chaquopy persistence
 * replaced with a plain file write inside the app's private storage.
 */
package dev.pocketagent.m0c.display

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Finds the port adbd listens on for wireless debugging.
 *
 * The app cannot read `/proc/net/tcp6` (the file is not accessible to app
 * uids) and `service.adb.tls.port` is only visible to adbd itself, so mDNS is
 * the one channel that works: the system advertises
 * `_adb-tls-connect._tcp` and the resolved record carries the port.
 */
object MdnsAdbFinder {

    private const val SERVICE = "_adb-tls-connect._tcp"

    /** Returns the adbd port, or null if nothing answered within [timeoutMs]. */
    fun findPort(context: Context, timeoutMs: Long = 6000): Int? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        var port = 0
        var discovery: NsdManager.DiscoveryListener? = null
        // resolveService rejects a listener that is already resolving (the
        // record is advertised on several interfaces)
        val resolving = java.util.concurrent.atomic.AtomicBoolean(false)

        val resolve = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
latch.countDown()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
port = info.port
                latch.countDown()
            }
        }

        discovery = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
latch.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {
}

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.startsWith(SERVICE)) return
                if (!resolving.compareAndSet(false, true)) return
                runCatching { nsd.resolveService(info, resolve) }
            }
        }

        return try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            port.takeIf { it > 0 }
        } catch (t: Throwable) {
null
        } finally {
            runCatching { discovery?.let { nsd.stopServiceDiscovery(it) } }
        }
    }

    /**
     * Port plus the two sanity checks Shizuku's `AdbMdns` makes, which matter here because an mDNS
     * record is not evidence that *this* phone has a shell.
     *
     *  - **The advertised address must be one of this phone's own interfaces.** A record can be
     *    resolved on a Wi-Fi network to another machine's adbd; connecting to it would hand our
     *    pairing certificate to a stranger.
     *  - **Something must be listening on 127.0.0.1 at that port.** The connect port is bound to
     *    loopback, so a port that answers nothing locally is a stale record (they outlive a toggle).
     */
    fun findLivePort(context: Context, timeoutMs: Long = 6000): Int? {
        val resolved = findResolved(context, timeoutMs) ?: return null
        if (!isOwnAddress(resolved.first)) return null
        val port = resolved.second
        if (!listeningOnLoopback(port)) return null
        return if (speaksAdb(port)) port else null
    }

    /** Address and port from the first resolved record, without the sanity checks. */
    fun findResolved(context: Context, timeoutMs: Long = 6000): Pair<String, Int>? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        val found = java.util.concurrent.atomic.AtomicReference<Pair<String, Int>?>(null)
        val resolving = java.util.concurrent.atomic.AtomicBoolean(false)

        val resolve = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { latch.countDown() }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val address = info.host?.hostAddress
                if (address != null && info.port in 1..65535) found.set(address to info.port)
                latch.countDown()
            }
        }

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.startsWith(SERVICE)) return
                if (!resolving.compareAndSet(false, true)) return
                runCatching { nsd.resolveService(info, resolve) }
            }
        }

        return try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            found.get()
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { nsd.stopServiceDiscovery(discovery) }
        }
    }

    /**
     * True when [address] is an address of one of this phone's interfaces.
     *
     * Loopback counts: adbd's wireless-debugging record is published on the phone's own interfaces,
     * and a phone talking to itself resolves the same name to 127.0.0.1.
     */
    fun isOwnAddress(address: String): Boolean = runCatching {
        if (LocalAdbEndpoints.isLoopback(address)) return true
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { nic ->
            nic.inetAddresses.toList().any { it.hostAddress == address }
        }
    }.getOrDefault(false)

    /** True when 127.0.0.1:[port] accepts a connection, i.e. adbd is really bound there. */
    fun listeningOnLoopback(port: Int): Boolean = runCatching {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 400)
            true
        }
    }.getOrDefault(false)

    /** True if the TCP endpoint answers our plain CNXN with STLS. */
    fun speaksAdb(port: Int): Boolean {
        return try {
            java.net.Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val frame = java.nio.ByteBuffer.allocate(24)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x4E584E43).putInt(0x01000001).putInt(1 shl 20)
                    .putInt(0).putInt(0).putInt(0x4E584E43.inv())
                    .array()
                socket.getOutputStream().write(frame)
                socket.getOutputStream().flush()
                val header = ByteArray(24)
                var read = 0
                while (read < 24) {
                    val n = socket.getInputStream().read(header, read, 24 - read)
                    if (n <= 0) return false
                    read += n
                }
                val command = java.nio.ByteBuffer.wrap(header)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                command == 0x534C5453 // STLS
            }
        } catch (t: Throwable) {
            false
        }
    }
}
