package dev.pocketagent.m0c

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.pocketagent.m0c.display.ShellProof

/**
 * The app's own end of the shell proof.
 *
 * Exported on purpose — a broadcast sent by the shell has no signature relationship with us — but
 * guarded by `android.permission.DUMP`, which only the shell (and adb) holds. That guard is the whole
 * mechanism: an ordinary app can start a loopback listener and answer TLS, but it cannot deliver a
 * broadcast here, so the nonce never comes back and the connection is refused.
 *
 * It carries one string in, reports a boolean through [ShellProof.accept], and does nothing else: no
 * logging of the nonce, no persistence, no reply broadcast (a reply would tell a listener which nonce
 * happened to be valid).
 */
class ShellProofReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != ShellProof.ACTION) return
        val nonce = intent.getStringExtra(ShellProof.EXTRA_NONCE).orEmpty()
        ShellProof.accept(nonce)
    }
}
