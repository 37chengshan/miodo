package dev.pocketagent.m0c.display

import java.io.IOException

/**
 * A command the phone's adbd hung up on, asked again (each command is its own connection, and adbd resets new ones for a
 * moment while it is settling). For commands that may run twice, and only while what they act on is still there.
 */
internal object ShellRetry {
    private val PAUSES_MS = listOf(400L, 1_200L)

    fun run(stillThere: () -> Boolean, sleep: (Long) -> Unit = Thread::sleep, command: () -> String): String {
        for (pause in PAUSES_MS) {
            try {
                return command()
            } catch (e: IOException) {
                sleep(pause)
                if (!stillThere()) throw e
            }
        }
        return command()
    }
}
