package dev.pocketagent.m0c.display

/**
 * One shell command's reply: the text, and the exit status the `shell,v2` protocol carried.
 *
 * [text] keeps the historical shape (`stdout`, then a `--\nexit=N` trailer and the device banner) so the two
 * transports that strip that trailer keep working unchanged. [exitCode] is the same number without any parsing;
 * it is what a caller that needs "did this command succeed" must use, because a reply cut short by the channel
 * has no trailer at all and used to be indistinguishable from a successful one (vivo 11-23, G4).
 *
 * [exitCode] is -1 when no exit packet arrived — what the protocol uses for "the child never reported one".
 */
data class ShellResult(val text: String, val exitCode: Int = -1) {
    /** True only when the protocol said success. */
    val succeeded: Boolean get() = exitCode == 0
}
