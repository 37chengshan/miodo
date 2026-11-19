package dev.pocketagent.m0c.display

/**
 * The one capability the device layer needs from a connection: run a command and, for the helper,
 * keep a stdin open.
 *
 * Kept as an interface so the whole `VirtualDisplayLease` flow can be tested against a fake shell
 * — the real one is an ADB shell over TLS, which no unit test can run. Everything the device layer
 * must get right (push, start, protocol, cleanup) is expressible through this and therefore testable
 * without a phone.
 */
interface ShellTransport {

    /** Runs [command] and returns stdout. Throws when the shell itself failed. */
    fun exec(command: String, timeoutMs: Int = 15_000): String

    /** Writes [bytes] to [path] on the device (the helper jar). Throws when it did not land. */
    fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int = 20_000)

    /** Reads [path] back from the device (a PNG still). Null when it is missing or unreadable. */
    fun readFile(path: String, timeoutMs: Int = 8_000): ByteArray?

    /**
     * Starts a long-running command and returns a handle to its stdin/stdout.
     *
     * The helper is started this way: it reads commands from stdin and answers on stdout, so it must
     * not be a one-shot exec.
     */
    fun open(command: String, timeoutMs: Int = 20_000): ShellSession
}

/** A running shell command with a line-oriented conversation. */
interface ShellSession {
    /** Writes one command line (a newline is appended) and flushes. */
    fun sendLine(line: String)

    /**
     * Reads one reply line, or null when [timeoutMs] elapses. A timeout is not an error by itself:
     * callers decide whether a slow helper is still acceptable.
     */
    fun readLine(timeoutMs: Int): String?

    /** True when the underlying process/socket has ended. */
    fun isAlive(): Boolean

    /** Closes stdin and the channel. Safe to call more than once. */
    fun close()
}
