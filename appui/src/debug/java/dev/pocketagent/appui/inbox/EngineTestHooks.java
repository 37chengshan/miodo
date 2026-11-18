package dev.pocketagent.appui.inbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Debug-only command surface for the E2E runner, now that the engine ships inside the
 * product APK. Mirrors the retired m0c debug receiver; release builds have neither.
 */
public final class EngineTestHooks extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String command = intent.getStringExtra("cmd");
        Log.i("M0C", "cmd-received command=" + command);
        dev.pocketagent.m0c.M0cService service = dev.pocketagent.m0c.M0cService.Companion.getInstance();
        if (service == null) {
            Log.i("M0C", "cmd-no-service command=" + command);
            return;
        }
        service.handleDebugCommand(command, intent);
    }
}
