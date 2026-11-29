package com.pocketagent.helper;

import java.lang.reflect.Field;

/**
 * Which virtual-display flags this helper asks for, and what to do when the platform refuses them.
 *
 * Ported from Mika, `app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt:1846-1898`
 * (Apache-2.0, Copyright Mika authors — see third_party/mika/LICENSE and NOTICE). Their rules, kept as they wrote
 * them because each is a device finding:
 *
 *  - `OWN_CONTENT_ONLY` + `SUPPORTS_TOUCH` + `ROTATES_WITH_CONTENT` are independent of trust and always wanted;
 *  - `TRUSTED`, `OWN_DISPLAY_GROUP` and `ALWAYS_UNLOCKED` need `ADD_TRUSTED_DISPLAY`; a shell without it is refused
 *    with a SecurityException, so the caller retries without exactly those bits;
 *  - `OWN_FOCUS`/`STEAL_TOP_FOCUS_DISABLED` need a trusted display *and* Android 14, and are the pair that stops the
 *    agent's screen taking the phone's focused window;
 *  - `TOUCH_FEEDBACK_DISABLED` (13+) is independent of trust.
 *
 * The vivo probe (VIVO-FINDINGS-1123PM) settled what Mika's fallback only describes: an *untrusted* display mirrored
 * the phone's screen, returned black frames and let a cold launch escape to the main display. So the trusted set is
 * the only one the helper uses; [build] can still produce the untrusted one (a platform that keeps
 * `ADD_TRUSTED_DISPLAY` for shells needs it, and the difference is worth a test), but the helper reports a refusal
 * instead of creating an untrusted display.
 *
 * What is ours: the constants are read by name from `android.hardware.display.DisplayManager` rather than copied as
 * shifts, so a platform that renumbers them cannot silently give us a different display. A name the platform does
 * not have is simply absent, and the flag set reports which ones were missing.
 *
 * No Android runtime here: the constants and the SDK level are passed in, so the choice and the fallback are a JVM
 * test (`DisplayFlagsTest`) instead of an emulator run.
 */
public final class DisplayFlags {

    /** The value of one named platform constant, or -1 when this build does not have it. */
    public interface Constant {
        int value(String name);
    }

    /** What was built, and what the platform did not offer. */
    public static final class Choice {
        public final int flags;
        public final boolean trusted;
        public final String missing;

        Choice(int flags, boolean trusted, String missing) {
            this.flags = flags;
            this.trusted = trusted;
            this.missing = missing;
        }

        public boolean isTrusted() {
            return trusted;
        }

        @Override
        public String toString() {
            return "flags=" + flags + " trusted=" + trusted + (missing.isEmpty() ? "" : " missing=" + missing);
        }
    }

    /**
     * The flag set for this SDK level.
     *
     * [trusted] false is the retry after the platform refused the trusted set; it drops exactly the bits that
     * require trust (the caller keeps the rest, so the display is still usable).
     */
    public static Choice build(int sdk, boolean trusted, Constant constant) {
        StringBuilder missing = new StringBuilder();
        int flags = named(constant, "VIRTUAL_DISPLAY_FLAG_PUBLIC", 1, missing)
                | named(constant, "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 1 << 1, missing)
                | named(constant, "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 1 << 6, missing)
                | named(constant, "VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT", 1 << 7, missing)
                | named(constant, "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", 1 << 8, missing);
        if (sdk >= 33) {
            flags |= named(constant, "VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED", 1 << 13, missing);
            if (trusted) {
                flags |= named(constant, "VIRTUAL_DISPLAY_FLAG_TRUSTED", 1 << 10, missing)
                        | named(constant, "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", 1 << 11, missing)
                        | named(constant, "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 1 << 12, missing);
            }
        }
        if (sdk >= 34 && trusted) {
            flags |= named(constant, "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", 1 << 14, missing)
                    | named(constant, "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED", 1 << 16, missing);
        }
        return new Choice(flags, trusted, missing.toString());
    }

    /**
     * Whether a failed create is a refusal of the *permission* rather than of the display.
     *
     * Only a shell without `ADD_TRUSTED_DISPLAY` throws SecurityException (Mika `retryWithoutTrust`). The helper
     * uses this to say *which* failure it hit — `trusted-display-refused` is actionable by the owner, a generic
     * failure is not — and deliberately does not retry with it: vivo showed the untrusted display mirrors the phone
     * (VIVO-FINDINGS-1123PM).
     */
    public static boolean isTrustRefusal(Throwable failure) {
        return failure instanceof SecurityException;
    }

    /** The real platform's constants, by reflection so this class has no Android dependency. */
    public static Constant platform() {
        return name -> {
            try {
                Class<?> clazz = Class.forName("android.hardware.display.DisplayManager");
                Field field = clazz.getField(name);
                return field.getInt(null);
            } catch (Throwable missing) {
                return -1;
            }
        };
    }

    /**
     * Resolves `VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP` from the platform, falling back to the documented bit
     * (`1 << 11`) when the build hides or omits the field name.
     */
    public static int ownDisplayGroupFlag(Constant constant) {
        int value = constant.value("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP");
        return value < 0 ? (1 << 11) : value;
    }

    private static int named(Constant constant, String name, int fallback, StringBuilder missing) {
        int value = constant.value(name);
        if (value < 0) {
            missing.append(name).append(' ');
            return fallback;
        }
        return value;
    }

    private DisplayFlags() {
    }
}
