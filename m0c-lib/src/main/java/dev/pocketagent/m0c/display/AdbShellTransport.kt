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
    /** How this connection shows its peer is adbd; required, so an unverified shell cannot be built. */
    private val proof: ShellProofGate,
) : ShellTransport {

    private val lock = ReentrantLock()

    override fun exec(command: String, timeoutMs: Int): String = lock.withLock {
        val result = AdbShell.shellResult(certPem, keyPem, host, port, command, timeoutMs, proof)
        checkStatus(result)
        result.text.substringBefore("\n--\nexit=").ifEmpty { result.text }
    }

    /**
     * The same command with the status kept.
     *
     * Still throws on a non-zero status, exactly like [exec]: that is this transport's contract (the virtual
     * display's commands treat a failure as a failure), and the care commands that need to see a non-zero status
     * as a *result* run through [PairingShellTransport].
     */
    override fun execResult(command: String, timeoutMs: Int): ShellResult = lock.withLock {
        val result = AdbShell.shellResult(certPem, keyPem, host, port, command, timeoutMs, proof)
        checkStatus(result)
        ShellResult(result.text.substringBefore("\n--\nexit=").ifEmpty { result.text }, result.exitCode)
    }

    private fun checkStatus(result: ShellResult) {
        // Refuse a remote endpoint before anything is sent: only this phone's own adbd may be used.
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        val exit = result.exitCode
        if (exit >= 0 && exit != 0) {
            throw IllegalStateException("shell command failed (exit=$exit): ${result.text}")
        }
    }

    override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
        // Chunked and size-checked: one echo of the whole dex exceeds what a command line carries.
        ChunkedPush.write(path, bytes) { command -> exec(command, timeoutMs) }
    }

    override fun readFile(path: String, timeoutMs: Int): ByteArray? = lock.withLock {
        return try {
            LocalAdbEndpoints.requireVerifiedEndpoint(host)
            val base64 = AdbShell.shell(certPem, keyPem, host, port, "base64 -w0 $path", timeoutMs, proof)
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
     * A device-side FIFO was tried first and the platform refuses `mkfifo` for a shell user
     * (SELinux), so this holds one ADB `shell:` stream open instead. Commands are still serialised
     * by the lock, and the line reader is bounded by its own deadline.
     */
    override fun open(command: String, timeoutMs: Int): ShellSession = lock.withLock {
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        AdbStreamSession(AdbShell.openShell(certPem, keyPem, host, port, command, timeoutMs, proof))
    }

    /** A line conversation over one open `shell:` stream. */
    private class AdbStreamSession(private val shell: AdbShell.LiveShell) : ShellSession {
        private val pending = ByteArrayOutputStream()
        private val readBuffer = ByteArray(8192)
        @Volatile private var ended = false
        @Volatile private var closed = false

        override fun sendLine(line: String) {
            if (closed) throw IllegalStateException("shell session is closed")
            // One command per line; a newline inside a command would be a second command.
            require(!line.contains('\n')) { "a command line must not contain a newline" }
            val bytes = (line + "\n").toByteArray()
            shell.write(bytes, bytes.size)
        }

        override fun readLine(timeoutMs: Int): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val buffered = pending.toString(Charsets.UTF_8.name())
                val newline = buffered.indexOf('\n')
                if (newline >= 0) {
                    val line = buffered.substring(0, newline).trimEnd('\r')
                    val rest = buffered.substring(newline + 1)
                    pending.reset()
                    pending.write(rest.toByteArray())
                    return line
                }
                if (System.currentTimeMillis() >= deadline || ended) {
                    return if (buffered.isEmpty()) null else buffered.also { pending.reset() }
                }
                val n = try {
                    shell.read(readBuffer, 0, readBuffer.size)
                } catch (t: Throwable) {
                    ended = true
                    return if (buffered.isEmpty()) null else buffered.also { pending.reset() }
                }
                if (n < 0) {
                    ended = true
                    return if (buffered.isEmpty()) null else buffered.also { pending.reset() }
                }
                if (n > 0) pending.write(readBuffer, 0, n)
            }
        }

        override fun isAlive(): Boolean = !closed && !ended

        override fun close() {
            if (closed) return
            closed = true
            runCatching { shell.close() }
        }
    }
}
