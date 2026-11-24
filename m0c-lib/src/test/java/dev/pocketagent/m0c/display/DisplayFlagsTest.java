package dev.pocketagent.m0c.display;

import com.pocketagent.helper.DisplayFlags;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * VD-1124-DISPLAY §2: which flags the helper asks for, and when it may fall back.
 *
 * The rules are Mika's (`ShellService.kt:1846-1898`, Apache-2.0): trust-gated flags need
 * `ADD_TRUSTED_DISPLAY`, and `OWN_FOCUS`/`STEAL_TOP_FOCUS_DISABLED` additionally need Android 14. The bit values
 * are read from the platform by name, so a build that renumbers them cannot change the set.
 */
public class DisplayFlagsTest {

    private static final int PUBLIC = 1;
    private static final int OWN_CONTENT_ONLY = 1 << 1;
    private static final int SUPPORTS_TOUCH = 1 << 6;
    private static final int ROTATES_WITH_CONTENT = 1 << 7;
    private static final int DESTROY_CONTENT = 1 << 8;
    private static final int TRUSTED = 1 << 10;
    private static final int OWN_GROUP = 1 << 11;
    private static final int ALWAYS_UNLOCKED = 1 << 12;
    private static final int TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int OWN_FOCUS = 1 << 14;
    private static final int STEAL_TOP_FOCUS = 1 << 16;

    private static final Map<String, Integer> PLATFORM = new HashMap<>();
    static {
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_PUBLIC", PUBLIC);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", OWN_CONTENT_ONLY);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", SUPPORTS_TOUCH);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT", ROTATES_WITH_CONTENT);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", DESTROY_CONTENT);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_TRUSTED", TRUSTED);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", OWN_GROUP);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", ALWAYS_UNLOCKED);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED", TOUCH_FEEDBACK_DISABLED);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", OWN_FOCUS);
        PLATFORM.put("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED", STEAL_TOP_FOCUS);
    }

    private static DisplayFlags.Choice choose(int sdk, boolean trusted) {
        return DisplayFlags.build(sdk, trusted, PLATFORM::get);
    }

    @Test
    public void aTrustedDisplayOnAndroid14AsksForEveryFlagMikaAsksFor() {
        int flags = choose(34, true).flags;
        int expected = PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | ROTATES_WITH_CONTENT | DESTROY_CONTENT
                | TOUCH_FEEDBACK_DISABLED | TRUSTED | OWN_GROUP | ALWAYS_UNLOCKED | OWN_FOCUS | STEAL_TOP_FOCUS;
        assertEquals("the trusted set is Mika's, bit for bit", expected, flags);
    }

    /**
     * The vivo result that changed this rule: an untrusted display is not a degraded product path.
     *
     * VIVO-FINDINGS-1123PM, the "Mika untrusted" row: an empty display had no frame, a cold launch stayed on the
     * main display and the display was black. So the flag set still exists (Mika builds it, and a future platform
     * may keep `ADD_TRUSTED_DISPLAY` for a untrusted shell), but the helper does NOT quietly use it: it reports
     * `trusted-display-refused` and exits, and the session degrades with CREATE_FAILED.
     */
    @Test
    public void theUntrustedRetryDropsExactlyTheTrustGatedBits() {
        int trusted = choose(34, true).flags;
        int untrusted = choose(34, false).flags;
        assertEquals(
            "an untrusted display keeps everything that does not need ADD_TRUSTED_DISPLAY",
            PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | ROTATES_WITH_CONTENT | DESTROY_CONTENT | TOUCH_FEEDBACK_DISABLED,
            untrusted
        );
        assertEquals("nothing else differs", trusted & ~untrusted,
                TRUSTED | OWN_GROUP | ALWAYS_UNLOCKED | OWN_FOCUS | STEAL_TOP_FOCUS);
    }

    @Test
    public void ownFocusIsAndroid14Only() {
        // Mika: OWN_FOCUS/STEAL_TOP_FOCUS_DISABLED are 14+; asking on 13 is refused or ignored.
        assertFalse("no own focus on 13", (choose(33, true).flags & OWN_FOCUS) != 0);
        assertFalse("no steal guard on 13", (choose(33, true).flags & STEAL_TOP_FOCUS) != 0);
        assertTrue("own focus on 14", (choose(34, true).flags & OWN_FOCUS) != 0);
    }

    @Test
    public void touchFeedbackIsThirteenOnly() {
        assertFalse("no touch-feedback flag before 13", (choose(32, true).flags & TOUCH_FEEDBACK_DISABLED) != 0);
        assertTrue("13 has it", (choose(33, false).flags & TOUCH_FEEDBACK_DISABLED) != 0);
    }

    @Test
    public void aFlagThisBuildDoesNotHaveIsReportedAndFallsBackToTheDocumentedBit() {
        // A platform that lacks the hidden name: the documented shift keeps the display usable, and the set reports
        // it, so "this phone ignored OWN_FOCUS" is answerable from the log rather than by guessing.
        DisplayFlags.Choice choice = DisplayFlags.build(34, true, name -> {
            if (name.equals("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS")) return -1;
            return PLATFORM.get(name);
        });
        assertTrue("still asks for the documented bit", (choice.flags & OWN_FOCUS) != 0);
        assertTrue("and says so: " + choice.missing, choice.missing.contains("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS"));
    }

    @Test
    public void onlyASecurityRefusalIsATrustRefusal() {
        // Mika's retryWithoutTrust: a shell without ADD_TRUSTED_DISPLAY throws SecurityException. A null display or
        // an argument error is a different failure and must not be described as "the phone refused trust".
        assertTrue(DisplayFlags.isTrustRefusal(new SecurityException("no ADD_TRUSTED_DISPLAY")));
        assertFalse(DisplayFlags.isTrustRefusal(new IllegalStateException("null display")));
        assertFalse(DisplayFlags.isTrustRefusal(new IllegalArgumentException("bad config")));
    }

    @Test
    public void theChoiceSaysWhetherItIsTrusted() {
        assertTrue(choose(34, true).isTrusted());
        assertFalse(choose(34, false).isTrusted());
    }
}
