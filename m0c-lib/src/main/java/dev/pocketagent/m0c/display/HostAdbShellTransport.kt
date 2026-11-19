package dev.pocketagent.m0c.display

import java.io.File
import java.security.MessageDigest

/**
 * A shell driven by the host's adb, for the emulator only.
 *
 * A virtual display needs a shell uid, and on an emulator the host's `adb` already is one — but the
 * app cannot reach it: `am start --display N` from the app's own process is refused (it runs as the
 * app's uid), and the phone-to-itself pairing that the product uses cannot be exercised on an
 * emulator. This class is the narrow way across: the app writes a command to a file, the host's
 * adb runs it, and the output comes back through another file.
 *
 * It is not a way into the product. [HostAdbInjection] is false in every release build, off by
 * default even in debug, and [exec] refuses before touching the filesystem when it is not armed.
 * The paths are fixed and the command is passed as a single file's contents, so nothing here
 * becomes a shell string the model controls.
 */
class HostAdbShellTransport(
    /** The app's own files dir; the harness creates a world-writable child so the shell can read it. */
    private val dir: String = "/data/data/dev.pocketagent.appui.proto/files/bridge",
) : ShellTransport {

    override fun exec(command: String, timeoutMs: Int): String {
        // Release builds and a disarmed bridge both throw here, before anything is written.
        HostAdbInjection.requireUsable()
        val root = File(dir).apply { mkdirs() }
        val nonce = MessageDigest.getInstance("SHA-256")
            .digest("$command${System.nanoTime()}".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)
        val request = File(root, "req-$nonce.sh")
        val done = File(root, "done-$nonce")
        // A here-doc keeps the command a file's content rather than an argument to a wrapper.
        request.writeText("#! /system/bin/sh\n" + command + "\n")
        request.setReadable(true, false)
        File(root, "queue-$nonce").writeText("ready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // A non-empty file is the answer. An empty one is the poller having created it a moment before
            // writing, and treating that as success would report a launch that never ran.
            if (done.exists() && done.length() > 0L) {
                val output = done.readText()
                done.delete()
                request.delete()
                File(root, "queue-$nonce").delete()
                return output
            }
            Thread.sleep(50)
        }
        request.delete()
        File(root, "queue-$nonce").delete()
        throw IllegalStateException("host shell did not answer within ${timeoutMs}ms")
    }

    override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
        throw UnsupportedOperationException("the host bridge does not push files")
    }

    override fun readFile(path: String, timeoutMs: Int): ByteArray? = null

    override fun open(command: String, timeoutMs: Int): ShellSession =
        throw UnsupportedOperationException("the host bridge is one-shot; it cannot hold a stream open")
}
