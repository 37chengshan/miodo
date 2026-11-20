package dev.pocketagent.m0c.display

/**
 * Writes a file to the device through a shell that takes one command at a time.
 *
 * The helper dex is tens of kilobytes once base64-encoded, and a shell command line has a ceiling
 * (ARG_MAX on the device side, and adbd's own command buffer is smaller); one `echo` of the whole
 * thing is how a push silently becomes a truncated dex whose failure looks like a platform problem.
 *
 * So: truncate once, append [CHUNK_BYTES] of decoded bytes at a time, then read the size back. The
 * read-back is not a formality — it is the only evidence that what the shell wrote is the file we
 * meant to send, and it is what turns a partial push into an exception instead of a mystery.
 *
 * [run] executes one command and returns its stdout; it throws when the shell itself failed.
 */
object ChunkedPush {

    /** Decoded bytes per command; 3 KiB encodes to 4 KiB of base64, comfortably inside a line. */
    const val CHUNK_BYTES: Int = 3 * 1024

    fun write(path: String, bytes: ByteArray, run: (String) -> String) {
        run("rm -f $path && : > $path")
        var offset = 0
        var chunks = 0
        while (offset < bytes.size) {
            val end = minOf(offset + CHUNK_BYTES, bytes.size)
            // java.util.Base64, not android.util.Base64: the basic encoder emits exactly the
            // unwrapped form `base64 -d` expects, and keeping this class free of Android types is what
            // lets the chunking rules be tested without a device.
            val base64 = java.util.Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end))
            run("echo '$base64' | base64 -d >> $path")
            offset = end
            chunks++
        }
        val size = run("wc -c < $path").trim().toIntOrNull()
        if (size != bytes.size) {
            throw IllegalStateException(
                "file push incomplete: wrote ${bytes.size}B in $chunks chunks, device has $size",
            )
        }
    }
}
