package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class AdbPortScannerTest {

    @Test
    fun `discoverPort prefers valid service_adb_tls_port without invoking nio scan`() {
        var scanned = false
        val port = AdbPortScanner.discoverPort("43219\n") {
            scanned = true
            55555
        }
        assertEquals(43219, port)
        assertFalse(scanned)
    }

    @Test
    fun `discoverPort falls back to nio scan when property is absent or invalid`() {
        assertEquals(39871, AdbPortScanner.discoverPort(null) { 39871 })
        assertEquals(39872, AdbPortScanner.discoverPort("") { 39872 })
        assertEquals(39873, AdbPortScanner.discoverPort("0") { 39873 })
        assertEquals(39874, AdbPortScanner.discoverPort("70000") { 39874 })
        assertNull(AdbPortScanner.discoverPort("bad") { null })
    }

    @Test
    fun `nioScanHost locates listening loopback server socket with selector and socketChannel`() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val targetPort = server.localPort
            val rangeStart = (targetPort - 8).coerceAtLeast(1024)
            val rangeEnd = (targetPort + 8).coerceAtMost(65535)

            val found = AdbPortScanner.nioScanHost(
                host = "127.0.0.1",
                range = rangeStart..rangeEnd,
                batchSize = 6,
                connectTimeoutMs = 150,
                probeAdb = { port -> port == targetPort },
            )
            assertEquals(targetPort, found)

            // Rejects open ports when ADB STLS handshake probe disagrees.
            val rejected = AdbPortScanner.nioScanHost(
                host = "127.0.0.1",
                range = rangeStart..rangeEnd,
                batchSize = 6,
                connectTimeoutMs = 100,
                probeAdb = { false },
            )
            assertNull(rejected)
        }
    }
}
