/*
 * VD-1124-DISPLAY §1 probe (throwaway; not product code).
 *
 * One class with sub-commands so the shell can keep one small dex:
 *   Main <flags>       create a virtual display with exactly those flags, print its id, keep it alive
 *   Launch <id> <act>  start an activity onto <id> through IActivityTaskManager.startActivityAsUser +
 *                      ActivityOptions.setLaunchDisplayId (Mika's route), printing what happened
 *   Observe <id>       read the display's windows and the accessibility root count from the shell's side
 *   Release <id>       release the display
 *
 * It deliberately uses only public-ish reflection on the system services the helper already touches, so the
 * comparison is about flags and launch routes, not about a second implementation of anything.
 */
package com.pocketagent.probe;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Looper;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

public final class Main {

    private static VirtualDisplay display;
    private static ImageReader reader;

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        String cmd = args.length > 0 ? args[0] : "";
        try {
            if ("Main".equals(cmd)) {
                int flags = args.length > 1 ? (int) Long.parseLong(args[1]) : 1;
                create(flags);
            } else if ("create".equals(cmd)) {
                int flags = args.length > 1 ? (int) Long.parseLong(args[1]) : 1;
                create(flags);
            } else if ("Launch".equals(cmd)) {
                launch(Integer.parseInt(args[1]), args[2]);
            } else if ("Observe".equals(cmd)) {
                observe(Integer.parseInt(args[1]));
            } else if ("Release".equals(cmd)) {
                release(Integer.parseInt(args[1]));
            } else {
                System.out.println("usage: Main|create <flags> | Launch <id> <action> | Observe <id> | Release <id>");
            }
        } catch (Throwable t) {
            System.out.println("ERROR " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static Context shellContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Method systemMain = activityThread.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        Context base = (Context) getSystemContext.invoke(thread);
        return new ContextWrapper(base) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static void create(int flags) throws Exception {
        Context context = shellContext();
        int w = 1080, h = 1920, dpi = 420;
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        Surface surface = reader.getSurface();
        Class<?> builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        Constructor<?> ctor = builderClass.getDeclaredConstructor(String.class, int.class, int.class, int.class);
        ctor.setAccessible(true);
        Object builder = ctor.newInstance("pa-probe", w, h, dpi);
        builderClass.getDeclaredMethod("setSurface", Surface.class).invoke(builder, surface);
        builderClass.getDeclaredMethod("setFlags", int.class).invoke(builder, flags);
        try {
            builderClass.getDeclaredMethod("setHomeSupported", boolean.class).invoke(builder, true);
        } catch (NoSuchMethodException ignored) { }
        Class<?> globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Method getInstance = globalClass.getDeclaredMethod("getInstance");
        getInstance.setAccessible(true);
        Object global = getInstance.invoke(null);
        Method create = null;
        for (Method m : globalClass.getDeclaredMethods()) {
            if (!m.getName().equals("createVirtualDisplay")) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length >= 5 && (p[2] == builder.getClass() || p[2].getName().equals(builder.getClass().getName())
                    || p[2].getName().equals("android.hardware.display.VirtualDisplayConfig"))) {
                create = m;
                break;
            }
        }
        if (create == null) { System.out.println("ERROR no createVirtualDisplay(flags config)"); return; }
        create.setAccessible(true);
        Object[] call = new Object[create.getParameterCount()];
        Class<?>[] types = create.getParameterTypes();
        for (int i = 0; i < types.length; i++) if (types[i] == Context.class) call[i] = context;
        call[0] = context;
        call[2] = builderClass.getDeclaredMethod("build").invoke(builder);
        display = (VirtualDisplay) create.invoke(global, call);
        if (display == null) { System.out.println("ERROR createVirtualDisplay returned null"); return; }
        int id = display.getDisplay().getDisplayId();
        System.out.println("OK display=" + id + " flags=" + flags);
        // Keep the process (and the display) alive for the sleep the driver does before launching.
        Thread.sleep(9_000);
        release(id);
        System.exit(0);
    }

    private static void launch(int displayId, String action) throws Exception {
        Context context = shellContext();
        Object taskManager = Class.forName("android.app.ActivityTaskManager")
                .getMethod("getService").invoke(null);
        Intent intent = new Intent(action);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        android.os.Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
        Method start = null;
        for (Method m : taskManager.getClass().getMethods()) {
            if (m.getName().equals("startActivityAsUser") && m.getParameterTypes().length == 12) {
                start = m;
                break;
            }
        }
        if (start == null) { System.out.println("LAUNCH unavailable no startActivityAsUser"); return; }
        // (caller, callingPackage, callingFeatureId, intent, resolvedType, resultTo, resultWho,
        //  requestCode, flags, profilerInfo, options, userId)
        Object result = start.invoke(taskManager, null, "com.android.shell", null, intent, null, null, null,
                0, 0, null, options, -2 /* USER_CURRENT */);
        System.out.println("LAUNCH result=" + result);
    }

    private static void observe(int displayId) {
        try {
            String xml = shellDump();
            String section = cut(xml, "Display #" + displayId, "Display #");
            int windows = count(section, "Window #");
            System.out.println("observe display=" + displayId + " windows=" + windows
                    + " focus=" + firstLine(section, "mCurrentFocus")
                    + " hasRoot=" + (windows > 0 && section.contains("mAttrs")));
        } catch (Throwable t) {
            System.out.println("observe ERROR " + t);
        }
    }

    private static void release(int displayId) {
        try {
            if (display != null) {
                display.release();
                display = null;
            }
            if (reader != null) {
                reader.close();
                reader = null;
            }
            System.out.println("RELEASED " + displayId);
        } catch (Throwable t) {
            System.out.println("release ERROR " + t);
        }
    }

    private static String shellDump() throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "dumpsys window").redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) out.append(line).append('\n');
        }
        p.waitFor();
        return out.toString();
    }

    private static String cut(String text, String start, String nextPrefix) {
        int at = text.indexOf(start);
        if (at < 0) return "";
        int end = text.indexOf("\n" + nextPrefix, at + start.length());
        return end < 0 ? text.substring(at) : text.substring(at, end);
    }

    private static int count(String text, String needle) {
        int n = 0, i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) { n++; i += needle.length(); }
        return n;
    }

    private static String firstLine(String text, String needle) {
        for (String line : text.split("\n")) if (line.contains(needle)) return line.trim();
        return "none";
    }
}
