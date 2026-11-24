/*
 * Launch helper: start one activity onto one display through IActivityTaskManager.
 *
 * `am start --display` is a shell convenience with two problems this app has met: it exits 0 while printing
 * "Error:", and on vivo a cold launch through it landed on the owner's display. Mika's launch route
 * (`ShellService.kt:247-283`, Apache-2.0) calls `IActivityTaskManager.startActivityAsUser` with
 * `ActivityOptions.setLaunchDisplayId` directly, which the device probe found keeps the app on the display.
 *
 * This is that call, in the form this app can run: a small dex pushed by the app and run through the same shell the
 * virtual display already uses. It prints exactly one line:
 *   LAUNCH result=<n>   (>= 0 means the platform accepted it, < 0 is its own StartActivityStatus code)
 *   LAUNCH unavailable  (no such API on this build)
 *   LAUNCH error=<text>
 *
 * Ported from Mika (Apache-2.0, Copyright Mika authors — third_party/mika/LICENSE and NOTICE). Changes: standalone
 * entry point instead of a method on a long-lived service; USER_CURRENT only (this app never launches into another
 * user); prints one line rather than returning an int.
 */
package com.pocketagent.helper;

import android.app.ActivityOptions;
import android.content.Intent;
import android.os.Bundle;

import java.lang.reflect.Method;

public final class Launch {

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("LAUNCH error=usage");
            return;
        }
        try {
            int displayId = Integer.parseInt(args[0]);
            String component = args[1];
            String pkg = component.substring(0, component.indexOf('/'));
            String cls = component.substring(component.indexOf('/') + 1);
            Object taskManager = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            Intent intent = new Intent();
            intent.setClassName(pkg, cls);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
            Method start = null;
            for (Method m : taskManager.getClass().getMethods()) {
                if (m.getName().equals("startActivityAsUser") && m.getParameterTypes().length == 12) {
                    start = m;
                    break;
                }
            }
            if (start == null) {
                System.out.println("LAUNCH unavailable");
                return;
            }
            // (caller, callingPackage, callingFeatureId, intent, resolvedType, resultTo, resultWho,
            //  requestCode, flags, profilerInfo, options, userId)
            Object result = start.invoke(taskManager, null, "com.android.shell", null, intent, null, null, null,
                    0, 0, null, options, -2 /* USER_CURRENT */);
            System.out.println("LAUNCH result=" + result);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("LAUNCH error=" + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private Launch() {
    }
}
