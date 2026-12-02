package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import dev.pocketagent.m0c.display.pairing.Pairing

/**
 * The shell a virtual display is launched through, on a device paired with its own adbd.
 *
 * This is the product path: [AdbShell] speaks the adb protocol over TLS to the loopback adbd, using the
 * key and certificate the owner's pairing produced. It is deliberately the same transport the device
 * layer already uses for the helper, so a display and its launches share one channel rather than two
 * that can disagree about which display is live.
 *
 * Everything here fails closed. A refused endpoint, a handshake that does not complete, or a command
 * that returns a failure all throw or report false, and [dev.pocketagent.m0c.M0cService] then refuses the
 * launch instead of starting anywhere else.
 */
class PairingShellTransport(
    private val certPem: ByteArray,
    private val keyPem: ByteArray,
    private val host: String,
    private val port: Int,
    private val storeDir: String? = null,
    /**
     * How this connection proves its peer is adbd before it may run anything.
     *
     * Required, not optional, and that is deliberate: a default of null would be a fail-open switch,
     * and the one place that would use it — a transport whose first command has to go out before the
     * peer is known good — does not exist. The proof runs on the same connection (its own local
     * channel id), so even the proof command travels through a gate.
     */
    private val proof: ShellProofGate,
) : ShellTransport {

    /** Rebuilt from [Pairing] so a re-pair with a new key is picked up instead of the old bytes. */
    constructor(storeDir: String?, host: String, port: Int, proof: ShellProofGate) : this(
        certPem = Pairing.credentials(storeDir).first,
        keyPem = Pairing.credentials(storeDir).second,
        host = host,
        port = port,
        storeDir = storeDir,
        proof = proof,
    )

    override fun exec(command: String, timeoutMs: Int): String = execResult(command, timeoutMs).text

    /**
     * The reply text **and** the status.
     *
     * The status used to exist only inside the text (`--\nexit=N`), which this transport then stripped; an empty
     * reply was mapped to a fake `"exit=1"` with no `__pa_exit=` marker, so the caller could not tell "the command
     * failed" from "the channel said nothing" (vivo 11-23, G4). Both are now reported for what they are: the
     * protocol's exit code when it arrived, and -1 when it did not.
     */
    override fun execResult(command: String, timeoutMs: Int): ShellResult {
        // Only this phone's own adbd: a paired endpoint that resolved elsewhere is refused before a byte is sent.
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        val result = AdbShell.shellResult(certPem, keyPem, host, port, command, timeoutMs, proof)
        return ShellResult(result.text.substringBefore("\n--\nexit="), result.exitCode)
    }

    /**
     * Writes the helper dex (shipped in our own assets) to a path the shell can read.
     *
     * The size is read back afterwards: a truncated push would otherwise start a half dex, and the
     * helper would fail in a way that looks like a platform problem.
     */
    override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        // Chunked and size-checked: one echo of the whole dex exceeds what a command line carries,
        // and a truncated dex starts a helper that fails in a way that looks like a platform bug.
        ChunkedPush.write(path, bytes) { command -> exec(command, timeoutMs) }
    }

    override fun readFile(path: String, timeoutMs: Int): ByteArray? = runCatching {
        val base64 = exec("base64 $path", timeoutMs)
        android.util.Base64.decode(base64.replace(Regex("\\s"), ""), android.util.Base64.DEFAULT)
    }.getOrNull()

    override fun open(command: String, timeoutMs: Int): ShellSession =
        AdbShellSession(AdbShell.openShell(certPem, keyPem, host, port, command, timeoutMs, proof))

    private companion object {
        /** Bytes of the *decoded* file per appended chunk: 3 KiB encodes to 4 KiB of command line. */
        const val CHUNK_BYTES = 3 * 1024
    }
}

/**
 * A line-oriented conversation over the byte stream [AdbShell.openShell] returned.
 *
 * [AdbShell.LiveShell] is deliberately a byte interface (it is shared with the helper, which is not
 * line-oriented), so the framing lives here: writing appends the newline the protocol expects, and
 * reading assembles a line the way the helper's reader does.
 */
internal class AdbShellSession(private val live: AdbShell.LiveShell) : ShellSession {

    private val pending = StringBuilder()

    /** Set when the stream ended; [isAlive] must report that or a lease would outlive its helper. */
    @Volatile
    private var ended = false

    @Volatile
    private var closed = false

    override fun sendLine(line: String) {
        val bytes = (line + "\n").toByteArray()
        live.write(bytes, bytes.size)
    }

    override fun hasBufferedInput(): Boolean = pending.isNotEmpty() || live.readyBytes() != 0

    override fun readLine(timeoutMs: Int): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val chunk = ByteArray(512)
        while (true) {
            // Whatever is already buffered first: a previous read can leave a whole line plus part of
            // the next one, and consuming it byte by byte is how a line loses its tail.
            val newline = pending.indexOf('\n')
            if (newline >= 0) {
                val line = pending.substring(0, newline).trimEnd('\r')
                pending.delete(0, newline + 1)
                return line
            }
            if (ended) return pending.takeIf { it.isNotEmpty() }?.also { pending.setLength(0) }?.toString()?.trimEnd('\r')
            if (System.currentTimeMillis() >= deadline) return null
            val n = runCatching { live.read(chunk, 0, chunk.size) }.getOrElse { ended = true; return null }
            // 0 is "nothing arrived within the read's own window", not end of stream: the helper is
            // allowed to be quiet while the caller still has time left.
            if (n == 0) continue
            if (n < 0) {
                ended = true
                // End of stream with a partial line buffered: hand it back rather than dropping it. A
                // command that printed without a trailing newline would otherwise look like it printed
                // nothing at all.
                if (pending.isNotEmpty()) {
                    val line = pending.toString().trimEnd('\r')
                    pending.setLength(0)
                    return line
                }
                return null
            }
            pending.append(String(chunk, 0, n))
        }
    }

    override fun isAlive(): Boolean = !closed && !ended

    override fun close() {
        if (closed) return
        closed = true
        live.close()
    }
}
