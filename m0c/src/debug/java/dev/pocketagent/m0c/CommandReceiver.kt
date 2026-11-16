package dev.pocketagent.m0c

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only command surface for the E2E runner. Explicit broadcasts only:
 *
 *   adb shell am broadcast -n dev.pocketagent.m0c/.CommandReceiver \
 *       -a dev.pocketagent.m0c.CMD --es cmd start --es scenario E1-happy-button \
 *       --es nonce 1234 [--es fault authorized]
 */
class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("cmd")
        Log.i(M0cService.TAG, "cmd-received command=$command")
        val service = M0cService.instance
        if (service == null) {
            Log.i(M0cService.TAG, "cmd-no-service command=$command")
            return
        }
        try {
            service.handleDebugCommand(command, intent)
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "cmd-failed command=$command", t)
            service.recorder.record(
                "command-error",
                mapOf("command" to command, "message" to t.toString()),
            )
        }
    }
}
