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
) : ShellTransport {

    /** Rebuilt from [Pairing] so a re-pair with a new key is picked up instead of the old bytes. */
    constructor(storeDir: String?, host: String, port: Int) : this(
        certPem = Pairing.credentials(storeDir).first,
        keyPem = Pairing.credentials(storeDir).second,
        host = host,
        port = port,
        storeDir = storeDir,
    )

    override fun exec(command: String, timeoutMs: Int): String {
        // Only this phone's own adbd: a paired endpoint that resolved elsewhere is refused before a byte is sent.
        LocalAdbEndpoints.requireVerifiedEndpoint(host)
        return AdbShell.shell(certPem, keyPem, host, port, command, timeoutMs)
            .substringBefore("\n--\nexit=")
            .ifEmpty { "exit=1" }
    }

    override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
        throw UnsupportedOperationException("the pairing transport does not push files; the helper ships in assets")
    }

    override fun readFile(path: String, timeoutMs: Int): ByteArray? = runCatching {
        val base64 = exec("base64 $path", timeoutMs)
        android.util.Base64.decode(base64.replace(Regex("\\s"), ""), android.util.Base64.DEFAULT)
    }.getOrNull()

    override fun open(command: String, timeoutMs: Int): ShellSession =
        AdbShellSession(AdbShell.openShell(certPem, keyPem, host, port, command, timeoutMs))
}

/**
 * A line-oriented conversation over the byte stream [AdbShell.openShell] returned.
 *
 * [AdbShell.LiveShell] is deliberately a byte interface (it is shared with the helper, which is not
 * line-oriented), so the framing lives here: writing appends the newline the protocol expects, and
 * reading assembles a line the way the helper's reader does.
 */
private class AdbShellSession(private val live: AdbShell.LiveShell) : ShellSession {

    private val pending = StringBuilder()

    override fun sendLine(line: String) {
        val bytes = (line + "\n").toByteArray()
        live.write(bytes, bytes.size)
    }

    override fun readLine(timeoutMs: Int): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val one = ByteArray(1)
        while (System.currentTimeMillis() < deadline) {
            val n = runCatching { live.read(one, 0, 1) }.getOrElse { return null }
            if (n <= 0) return null
            val ch = one[0].toInt().toChar()
            if (ch == '\n') {
                val line = pending.toString().trimEnd('\r')
                pending.setLength(0)
                return line
            }
            pending.append(ch)
        }
        return null
    }

    override fun isAlive(): Boolean = true

    override fun close() = live.close()
}
