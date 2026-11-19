package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * [ShellTransport] over the ADB connection the pairing established.
 *
 * Two shapes are used:
 *  - one-shot commands use `shell,v2,raw:` through [AdbShell.shell], which gives the exit code;
 *  - the helper uses a plain `shell:` stream ([open]) because it has to stay open, and because a
 *    line protocol only needs an undivided byte stream. A verbatim stream also means we never
 *    mis-parse a framed reply from an older adbd.
 *
 * Everything is serialised on one lock. The helper conversation is single-threaded by contract
 * (one command, one reply), so serialising makes an interleaved write impossible rather than
 * relying on the caller.
 */
class AdbShellTransport(
    private val certPem: ByteArray,
    private val keyPem: ByteArray,
    private val host: String = "127.0.0.1",
    private val port: Int,
) : ShellTransport {

    private val lock = ReentrantLock()

    override fun exec(command: String, timeoutMs: Int): String = lock.withLock {
        // Refuse a remote endpoint before anything is sent: only this phone's own adbd may be used.
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        val output = AdbShell.shell(certPem, keyPem, host, port, command, timeoutMs)
        val exit = Regex("""exit=(-?\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
        if (exit != null && exit != 0) {
            throw IllegalStateException("shell command failed (exit=$exit): $output")
        }
        output.substringBefore("\n--\nexit=").ifEmpty { output }
    }

    override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
        // The helper jar is small (one dex) and must never be truncated: write it through a here-doc
        // that is checked by size afterwards, which also proves the push landed.
        val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        exec("rm -f $path && echo '$base64' | base64 -d > $path", timeoutMs)
        val size = exec("wc -c < $path", timeoutMs).trim().toIntOrNull()
        if (size != bytes.size) {
            throw IllegalStateException("helper push incomplete: wrote ${bytes.size}B, device has $size")
        }
    }

    override fun readFile(path: String, timeoutMs: Int): ByteArray? = lock.withLock {
        return try {
            LocalAdbEndpoints.requireVerifiedEndpoint(host)
            val base64 = AdbShell.shell(certPem, keyPem, host, port, "base64 -w0 $path", timeoutMs)
                .substringBefore("\n--\nexit=")
                .filter { !it.isWhitespace() }
            if (base64.isEmpty()) null else android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Starts the helper and keeps a conversation with it.
     *
     * ADB's shell is a framed multiplex protocol and this transport speaks it one command at a time,
     * so the helper's stdin/stdout are carried by a FIFO pair on the device instead of holding one
     * shell open: `mkfifo` two paths, start the helper with them redirected (that command returns
     * immediately), and afterwards write/read each path with ordinary one-shot commands. A FIFO is
     * also what the spike used (`tail -f` into stdin), and it keeps this class free of a second
     * copy of adbd's framing rules.
     */
    override fun open(command: String, timeoutMs: Int): ShellSession = lock.withLock {
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        val session = FifoShellSession(prefix = "/data/local/tmp/pa-${System.nanoTime()}")
        session.start(command, timeoutMs)
        session
    }

    /** Line conversation with a helper whose stdio are two device-side FIFOs. */
    private inner class FifoShellSession(private val prefix: String) : ShellSession {
        private val inPath = "$prefix-in"
        private val outPath = "$prefix-out"
        private val logPath = "$prefix-log"
        private var closed = false
        private var outOffset = 0L

        fun start(command: String, timeoutMs: Int) {
            exec("rm -f $inPath $outPath $logPath && mkfifo $inPath $outPath", timeoutMs)
            // The helper blocks on its stdin FIFO, so this returns as soon as app_process is up.
            exec(
                "nohup sh -c '$command < $inPath > $outPath 2> $logPath' >/dev/null 2>&1 &",
                timeoutMs,
            )
        }

        override fun sendLine(line: String) {
            require(!line.contains('\n')) { "a command line must not contain a newline" }
            if (closed) throw IllegalStateException("shell session is closed")
            // `printf` is the only writer, so the helper never sees a partial line.
            // `timeout` keeps a dead helper from blocking the writer forever on a FIFO with no reader.
            runCatching {
                exec("timeout 5 sh -c \"printf '%s\\n' " + shellQuote(line) + " > $inPath\"", 8_000)
            }.getOrElse { throw IllegalStateException("helper stdin is gone", it) }
        }

        override fun readLine(timeoutMs: Int): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val text = runCatching { exec("tail -c +${outOffset + 1} $outPath", 3_000) }.getOrNull() ?: ""
                if (text.isNotEmpty()) {
                    outOffset += text.length
                    val newline = text.indexOf('\n')
                    if (newline >= 0) {
                        // Put back what followed the newline for the next call.
                        val line = text.substring(0, newline).trimEnd('\r')
                        val rest = text.substring(newline + 1)
                        outOffset -= rest.length
                        return line
                    }
                    if (text.endsWith("\n")) return text.trimEnd('\n', '\r')
                    // A partial line: give the helper a moment instead of returning it.
                    Thread.sleep(50)
                } else {
                    Thread.sleep(50)
                }
            }
            return null
        }

        override fun isAlive(): Boolean = !closed &&
            runCatching { exec("test -p $inPath && echo up", 2_000).contains("up") }.getOrDefault(false)

        override fun close() {
            if (closed) return
            closed = true
            runCatching { exec("rm -f $inPath $outPath $logPath", 3_000) }
        }

        private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}
