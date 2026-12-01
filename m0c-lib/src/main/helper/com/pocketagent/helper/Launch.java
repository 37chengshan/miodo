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
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.IBinder;
import android.os.UserHandle;

import java.lang.reflect.Constructor;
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
            int slash = component.indexOf('/');
            if (slash <= 0 || slash >= component.length() - 1) {
                System.out.println("LAUNCH error=bad_component");
                return;
            }
            String pkg = component.substring(0, slash);
            String cls = component.substring(slash + 1);
            int requestedUserId = args.length >= 3 ? Integer.parseInt(args[2]) : -2;
            int resolvedUserId = requestedUserId >= 0 ? requestedUserId : 0;

            Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
            ComponentName cn = new ComponentName(pkg, cls);

            // Prefer ILauncherApps.startActivityAsUser with explicit UserHandle (supports twin/clone users like vivo 999
            // as well as primary user 0 without tripping shell-UID cross-user checks on newer OEM builds).
            if (tryLauncherApps(cn, options, resolvedUserId)) {
                System.out.println("LAUNCH result=0");
                return;
            }

            Object taskManager = Class.forName("android.app.ActivityTaskManager")
                    .getMethod("getService").invoke(null);
            Intent intent = new Intent();
            intent.setComponent(cn);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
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
                    0, 0, null, options, requestedUserId);
            System.out.println("LAUNCH result=" + result);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            System.out.println("LAUNCH error=" + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static boolean tryLauncherApps(ComponentName component, Bundle options, int userId) {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class)
                    .invoke(null, "launcherapps");
            if (binder == null) {
                return false;
            }
            Object launcherApps = Class.forName("android.content.pm.ILauncherApps$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            if (launcherApps == null) {
                return false;
            }
            UserHandle userHandle = resolveUserHandle(userId);
            if (userHandle == null) {
                return false;
            }
            for (Method m : launcherApps.getClass().getMethods()) {
                if (!"startActivityAsUser".equals(m.getName())) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                if (params.length == 7
                        && params[1] == String.class
                        && params[2] == String.class
                        && params[3] == ComponentName.class
                        && params[4] == Rect.class
                        && params[5] == Bundle.class
                        && params[6] == UserHandle.class) {
                    Object res = m.invoke(launcherApps, null, "com.android.shell", null, component, null, options, userHandle);
                    return isLaunchReturnOk(res);
                }
                if (params.length == 6
                        && params[1] == String.class
                        && params[2] == ComponentName.class
                        && params[3] == Rect.class
                        && params[4] == Bundle.class
                        && params[5] == UserHandle.class) {
                    Object res = m.invoke(launcherApps, null, "com.android.shell", component, null, options, userHandle);
                    return isLaunchReturnOk(res);
                }
            }
        } catch (Throwable ignored) {
            // Fall through to IActivityTaskManager.
        }
        return false;
    }

    private static boolean isLaunchReturnOk(Object res) {
        if (res == null) {
            return true;
        }
        if (res instanceof Boolean) {
            return ((Boolean) res).booleanValue();
        }
        if (res instanceof Number) {
            return ((Number) res).intValue() >= 0;
        }
        return true;
    }

    private static UserHandle resolveUserHandle(int userId) {
        try {
            Method of = UserHandle.class.getMethod("of", int.class);
            return (UserHandle) of.invoke(null, userId);
        } catch (Throwable ignored) {
        }
        try {
            Constructor<UserHandle> ctor = UserHandle.class.getDeclaredConstructor(int.class);
            ctor.setAccessible(true);
            return ctor.newInstance(userId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Launch() {
    }
}
