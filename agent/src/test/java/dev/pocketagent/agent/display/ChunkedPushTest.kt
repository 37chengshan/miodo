package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.ChunkedPush
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * VD-PROD-A item 3: a file push that survives a command line's size limit.
 *
 * The bug this pins: the helper dex was written with one `echo <base64>` of the whole file, which is
 * larger than a shell command line carries, so the push produced a truncated dex and the helper then
 * failed in a way that looked like a platform problem. The rules here are "chunks are bounded", "the
 * file is truncated exactly once", and "the size is read back and a mismatch is an error".
 */
class ChunkedPushTest {

    /** A shell that only records commands and answers `wc -c` with a size the test controls. */
    private class FakeShell(var reportedSize: Int? = null) {
        val commands = mutableListOf<String>()
        var bytesWritten = 0

        fun run(command: String): String {
            commands += command
            when {
                command.startsWith("rm -f") -> bytesWritten = 0
                command.contains("base64 -d >>") -> {
                    val base64 = command.substringAfter("echo '").substringBefore("' |")
                    bytesWritten += java.util.Base64.getDecoder().decode(base64).size
                }
            }
            return if (command.startsWith("wc -c")) (reportedSize ?: bytesWritten).toString() else ""
        }
    }

    @Test
    fun aLargeFileIsWrittenInBoundedChunks() {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val shell = FakeShell()
        ChunkedPush.write("/data/local/tmp/x.jar", payload, shell::run)

        val appends = shell.commands.filter { it.contains("base64 -d >>") }
        assertEquals("10 000 bytes at 3 KiB a chunk is four commands", 4, appends.size)
        appends.forEach { command ->
            // 3 KiB encodes to 4096 characters; anything near a command-line ceiling is a bug.
            assertTrue("a chunk must stay small: ${command.length}", command.length < 4_500)
        }
        assertEquals("exactly one truncation", 1, shell.commands.count { it.startsWith("rm -f") })
        assertTrue("every append comes after the truncation", shell.commands.indexOfFirst { it.startsWith("rm -f") } < shell.commands.indexOfFirst { it.contains(">>") })
        assertEquals(payload.size, shell.bytesWritten)
    }

    @Test
    fun theTruncationHappensOnceBeforeAnyAppend() {
        val shell = FakeShell()
        ChunkedPush.write("/x", ByteArray(100), shell::run)
        assertEquals(listOf("rm -f /x && : > /x"), shell.commands.filter { it.startsWith("rm -f") })
        assertEquals("the truncation must be the first command", 0, shell.commands.indexOfFirst { it.startsWith("rm -f") })
    }

    @Test
    fun aShortWriteIsAnErrorNotASilentTruncation() {
        val shell = FakeShell(reportedSize = 4_096)
        try {
            ChunkedPush.write("/x", ByteArray(9_000), shell::run)
            fail("a push whose size does not match must fail loudly")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("incomplete"))
            assertTrue("the message names both sizes", expected.message!!.contains("9000") && expected.message!!.contains("4096"))
        }
    }

    @Test
    fun anEmptyFileStillProducesARealEmptyFile() {
        val shell = FakeShell(reportedSize = 0)
        ChunkedPush.write("/x", ByteArray(0), shell::run)
        assertEquals("no append is needed for nothing", 0, shell.commands.count { it.contains(">>") })
        assertTrue("but the size is still verified", shell.commands.any { it.startsWith("wc -c") })
    }

    @Test
    fun theLastChunkIsTheRemainderNotAFullChunk() {
        val payload = ByteArray(ChunkedPush.CHUNK_BYTES + 100)
        val shell = FakeShell()
        ChunkedPush.write("/x", payload, shell::run)
        val appends = shell.commands.filter { it.contains(">>") }
        assertEquals(2, appends.size)
        val last = java.util.Base64.getDecoder().decode(
            appends[1].substringAfter("echo '").substringBefore("' |"),
        )
        assertEquals("the tail carries only what is left", 100, last.size)
    }
}
