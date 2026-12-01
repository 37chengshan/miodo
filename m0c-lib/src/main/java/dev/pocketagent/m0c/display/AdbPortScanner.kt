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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel

/**
 * Finds the adbd port by asking it a question instead of trusting a record.
 *
 * Uses a single-thread non-blocking NIO [Selector] + [SocketChannel] batch scan instead of spawning ~192 OS
 * threads, eliminating thread-storm churn while preserving fast ephemeral-range discovery. Also checks
 * `service.adb.tls.port` before scanning when readable on the device.
 */
object AdbPortScanner {

    /** Linux default ephemeral range; adbd's port comes from here. */
    private val RANGE = 32768..60999

    private const val DEFAULT_BATCH_SIZE = 256
    private const val LOOPBACK_HOST = "127.0.0.1"

    /**
     * Pure JVM port resolution helper (E2E Stage A & F08 contract): uses a valid `service.adb.tls.port` property
     * value (`1..65535`) first and delegates to [nioScan] only when the property is absent or invalid.
     */
    fun discoverPort(
        tlsPortProperty: String?,
        nioScan: () -> Int?,
    ): Int? {
        val fromProp = tlsPortProperty?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
        if (fromProp != null) return fromProp
        return nioScan()
    }

    /**
     * Non-blocking NIO [Selector] + [SocketChannel] scan across [range] on [host].
     *
     * Kept pure JVM (no Android Context required) so unit tests can verify open-port discovery directly against
     * a local `ServerSocket`.
     */
    fun nioScanHost(
        host: String = LOOPBACK_HOST,
        range: IntRange = RANGE,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        connectTimeoutMs: Int = 60,
        deadlineAtMs: Long = Long.MAX_VALUE,
        probeAdb: (Int) -> Boolean = { port -> MdnsAdbFinder.speaksAdb(port) },
    ): Int? {
        if (range.isEmpty()) return null
        val step = batchSize.coerceAtLeast(1)
        val timeoutPerBatchMs = connectTimeoutMs.coerceIn(10, 500).toLong()
        Selector.open().use { selector ->
            var cursor = range.first
            while (cursor <= range.last && System.currentTimeMillis() < deadlineAtMs) {
                val batchEnd = minOf(cursor + step - 1, range.last)
                val pending = mutableListOf<Pair<SocketChannel, Int>>()
                try {
                    for (port in cursor..batchEnd) {
                        if (System.currentTimeMillis() >= deadlineAtMs) break
                        val channel = SocketChannel.open()
                        try {
                            channel.configureBlocking(false)
                            val connectedImmediately = channel.connect(InetSocketAddress(host, port))
                            if (connectedImmediately) {
                                channel.close()
                                if (probeAdb(port)) return port
                            } else {
                                channel.register(selector, SelectionKey.OP_CONNECT, port)
                                pending += channel to port
                            }
                        } catch (_: Throwable) {
                            runCatching { channel.close() }
                        }
                    }

                    val batchDeadline = minOf(System.currentTimeMillis() + timeoutPerBatchMs, deadlineAtMs)
                    while (pending.isNotEmpty() && System.currentTimeMillis() < batchDeadline) {
                        val remaining = (batchDeadline - System.currentTimeMillis()).coerceAtLeast(1L)
                        selector.select(remaining)
                        val iter = selector.selectedKeys().iterator()
                        while (iter.hasNext()) {
                            val key = iter.next()
                            iter.remove()
                            if (!key.isValid || !key.isConnectable) continue
                            val ch = key.channel() as SocketChannel
                            val port = key.attachment() as Int
                            val connected = runCatching { ch.finishConnect() }.getOrDefault(false)
                            runCatching { key.cancel() }
                            runCatching { ch.close() }
                            if (connected && probeAdb(port)) {
                                return port
                            }
                        }
                        pending.removeAll { (ch, _) -> !ch.isOpen }
                    }
                } finally {
                    for ((ch, _) in pending) {
                        runCatching { ch.keyFor(selector)?.cancel() }
                        runCatching { ch.close() }
                    }
                    runCatching { selector.selectNow() }
                }
                cursor = batchEnd + 1
            }
        }
        return null
    }

    fun scan(workers: Int = 192, connectTimeoutMs: Int = 60, deadlineAtMs: Long = Long.MAX_VALUE): Int? =
        nioScanHost(
            host = LOOPBACK_HOST,
            range = RANGE,
            batchSize = workers.coerceIn(32, 512),
            connectTimeoutMs = connectTimeoutMs,
            deadlineAtMs = deadlineAtMs,
        )

    suspend fun scanSuspend(
        connectTimeoutMs: Int = 60,
        deadlineAtMs: Long = Long.MAX_VALUE,
    ): Int? = withContext(Dispatchers.IO) {
        scan(connectTimeoutMs = connectTimeoutMs, deadlineAtMs = deadlineAtMs)
    }

    /**
     * Port for the app to dial.
     *
     * Order matters: the last port that worked is tried first, then `service.adb.tls.port` (verified with STLS),
     * then mDNS, then the NIO scan. Every answer is confirmed by the STLS probe and the winner is remembered.
     */
    fun discover(context: Context, deadlineAtMs: Long = Long.MAX_VALUE): Int? {
        val prefs = context.getSharedPreferences("agent", Context.MODE_PRIVATE)
        cached(context)?.let { return it }

        val tlsPropPort = discoverPort(readTlsPortProperty()) { null }
        if (tlsPropPort != null && MdnsAdbFinder.speaksAdb(tlsPropPort)) {
            prefs.edit().putInt("adbd_port", tlsPropPort).apply()
            return tlsPropPort
        }

        val remaining = deadlineAtMs - System.currentTimeMillis()
        if (remaining <= 0) return null
        val advertised = MdnsAdbFinder.findPort(context, timeoutMs = minOf(remaining, MDNS_MS))
        if (advertised != null) {
            if (MdnsAdbFinder.speaksAdb(advertised)) {
                prefs.edit().putInt("adbd_port", advertised).apply()
                return advertised
            }
        }

        // a scan can lose a race with adbd tearing down the previous session,
        // so give it a second chance before giving up
        repeat(2) {
            if (System.currentTimeMillis() >= deadlineAtMs) return null
            val found = scan(deadlineAtMs = deadlineAtMs)
            if (found != null) {
                prefs.edit().putInt("adbd_port", found).apply()
                return found
            }
        }
        return null
    }

    private fun readTlsPortProperty(): String? = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        sp.getMethod("get", String::class.java, String::class.java)
            .invoke(null, "service.adb.tls.port", "") as? String
    }.getOrNull()

    /** The last port that worked, if it still answers: one loopback probe, no search. */
    fun cached(context: Context): Int? =
        context.getSharedPreferences("agent", Context.MODE_PRIVATE).getInt("adbd_port", 0)
            .takeIf { it > 0 && MdnsAdbFinder.speaksAdb(it) }

    /** The longest one mDNS lookup may take inside a budgeted discovery. */
    private const val MDNS_MS = 2_000L
}
