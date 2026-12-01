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

    /**
     * Runs [command] and returns its stdout **and** the status the protocol carried.
     *
     * The default keeps [exec]'s text and reports "status unknown", so a transport with no status channel (the
     * host bridge, a test fake) is unchanged. The two ADB transports override it: `shell,v2` sends the exit code in
     * its own packet, and losing it here forced the device-care commands to append `; echo __pa_exit=$?` and parse
     * it back out of the text — which is what failed on vivo (G4).
     *
     * Throws exactly when [exec] throws: a command that ran and failed is a result, not an exception.
     */
    fun execResult(command: String, timeoutMs: Int = 15_000): ShellResult {
        // No status channel here, so the status is made one: the command reports its own exit code in the text.
        // This transport's `exec` is unchanged, so a caller that only wants stdout keeps its exact bytes.
        val text = exec("$command 2>&1; echo $EXIT_MARK\$?", timeoutMs)
        val marker = text.lineSequence().map { it.trim() }
            .lastOrNull { it.startsWith(EXIT_MARK) }
            ?.removePrefix(EXIT_MARK)?.trim()?.toIntOrNull()
        val lines = text.lines().toMutableList()
        while (lines.isNotEmpty() && (lines.last().trim().startsWith(EXIT_MARK) || lines.last().isBlank())) {
            lines.removeAt(lines.size - 1)
        }
        return ShellResult(lines.joinToString("\n"), marker ?: -1)
    }

    private companion object {
        /** The trailer [dev.pocketagent.m0c.care.ShellCommands.checked] appends; kept here to read it back. */
        const val EXIT_MARK = "__pa_exit="
    }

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

    /**
     * False only when nothing is waiting to be read, so a caller draining old replies can stop without a blocking
     * read. A session that cannot tell answers true and the caller falls back to a timed [readLine].
     */
    fun hasBufferedInput(): Boolean = true

    /** True when the underlying process/socket has ended. */
    fun isAlive(): Boolean

    /** Closes stdin and the channel. Safe to call more than once. */
    fun close()
}
