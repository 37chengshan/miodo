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
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Finds the adbd port by asking it a question instead of trusting a record.
 *
 * mDNS advertises `_adb-tls-connect._tcp`, but the record can describe a port
 * from an earlier adbd (observed here: it said 45341 while 44063 was the one
 * actually listening). App uids cannot read `/proc/net/tcp6` and
 * `service.adb.tls.port` is restricted, so the only dependable answer comes
 * from probing: adbd is the one service on loopback that answers a plain CNXN
 * with STLS.
 *
 * Closed ports on loopback refuse immediately, so walking the ephemeral range
 * is cheap -- a few hundred milliseconds with a bounded worker pool.
 */
object AdbPortScanner {

    /** Linux default ephemeral range; adbd's port comes from here. */
    private val RANGE = 32768..60999

    fun scan(workers: Int = 192, connectTimeoutMs: Int = 40, deadlineAtMs: Long = Long.MAX_VALUE): Int? {
        val next = AtomicInteger(RANGE.first)
        val found = AtomicReference<Int?>(null)
        val threads = (1..workers).map {
            thread(isDaemon = true, name = "pa-port-$it") {
                while (found.get() == null && System.currentTimeMillis() < deadlineAtMs) {
                    val port = next.getAndIncrement()
                    if (port > RANGE.last) return@thread
                    if (accepts(port, connectTimeoutMs) && MdnsAdbFinder.speaksAdb(port)) {
                        found.compareAndSet(null, port)
return@thread
                    }
                }
            }
        }
        threads.forEach { it.join() }
        return found.get()
    }

    private fun accepts(port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    } catch (t: Throwable) {
        false
    }

    /**
     * Port for the app to dial.
     *
     * Order matters: the last port that worked is tried first (restarts are
     * common and a scan is not free), then mDNS, then the scan. Every answer is
     * confirmed by the STLS probe and the winner is remembered.
     */
    fun discover(context: Context, deadlineAtMs: Long = Long.MAX_VALUE): Int? {
        val prefs = context.getSharedPreferences("agent", Context.MODE_PRIVATE)
        cached(context)?.let { return it }

        // Every stage is bounded by the caller's deadline: mDNS is a service lookup that waits for a record
        // that may never arrive, and a scan pass is 28 000 connects. Both used to run on their own clocks,
        // which is why one arming attempt measured 27–44 seconds on the device (AUTO-STALL).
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
        repeat(2) { attempt ->
            if (System.currentTimeMillis() >= deadlineAtMs) return null
            val found = scan(deadlineAtMs = deadlineAtMs)
            if (found != null) {
                prefs.edit().putInt("adbd_port", found).apply()
                return found
            }
}
        return null
    }

    /** The last port that worked, if it still answers: one loopback probe, no search. */
    fun cached(context: Context): Int? =
        context.getSharedPreferences("agent", Context.MODE_PRIVATE).getInt("adbd_port", 0)
            .takeIf { it > 0 && MdnsAdbFinder.speaksAdb(it) }

    /** The longest one mDNS lookup may take inside a budgeted discovery. */
    private const val MDNS_MS = 2_000L
}
