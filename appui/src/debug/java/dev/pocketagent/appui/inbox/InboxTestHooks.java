package dev.pocketagent.appui.inbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Debug-only test hooks. Declared only in src/debug/AndroidManifest.xml, so the
 * release build has no externally reachable receiver.
 *
 * <pre>
 * adb shell am broadcast -n dev.pocketagent.m0target/.TestHooks \
 *     -a dev.pocketagent.m0target.SET_INPUT --es text "tampered"
 * </pre>
 */
public final class InboxTestHooks extends BroadcastReceiver {
    public static final String ACTION_CLEAR = "dev.pocketagent.m0target.CLEAR";
    public static final String ACTION_SET_TITLE = "dev.pocketagent.m0target.SET_TITLE";
    public static final String ACTION_SET_INPUT = "dev.pocketagent.m0target.SET_INPUT";
    public static final String ACTION_SET_KEEP_DRAFT = "dev.pocketagent.m0target.SET_KEEP_DRAFT";
    public static final String ACTION_SET_ICON_ONLY = "dev.pocketagent.m0target.SET_ICON_ONLY";
    public static final String ACTION_SET_SAFE_ENABLED = "dev.pocketagent.m0target.SET_SAFE_ENABLED";
    public static final String ACTION_RELABEL_SAFE = "dev.pocketagent.m0target.RELABEL_SAFE";
    public static final String ACTION_MOVE_SEND = "dev.pocketagent.m0target.MOVE_SEND";
    public static final String ACTION_SET_SLOW_SET_TEXT = "dev.pocketagent.m0target.SET_SLOW_SET_TEXT";
    public static final String ACTION_SET_ROUTE = "dev.pocketagent.m0target.SET_ROUTE";
    public static final String ACTION_ADD_BUBBLE = "dev.pocketagent.m0target.ADD_BUBBLE";
    public static final String ACTION_DUMP_A11Y = "dev.pocketagent.m0target.DUMP_A11Y";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_DIRECTION = "direction";
    /** The file the DUMP_A11Y hook writes: one JSON line with the route and every bubble's id/direction. */
    public static final String A11Y_FILE = "a11y.jsonl";
    public static final String EXTRA_TEXT = "text";
    public static final String CLEAR_RECEIPT = "clear_receipt";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        android.util.Log.i("InboxHooks", "onReceive action=" + action);
        if (action == null) {
            return;
        }
        switch (action) {
            case ACTION_CLEAR:
                clearSent(context);
                InboxActivity.resetForTest();
                writeClearReceipt(context, intent.getStringExtra(EXTRA_TEXT));
                break;
            case ACTION_SET_TITLE:
                InboxActivity.setTitleText(intent.getStringExtra(EXTRA_TEXT));
                break;
            case ACTION_SET_INPUT:
                InboxActivity.setInputText(intent.getStringExtra(EXTRA_TEXT));
                break;
            case ACTION_SET_KEEP_DRAFT:
                InboxActivity.setKeepDraft(Boolean.parseBoolean(intent.getStringExtra(EXTRA_TEXT)));
                break;
            case ACTION_SET_ICON_ONLY:
                InboxActivity.setIconOnly(Boolean.parseBoolean(intent.getStringExtra(EXTRA_TEXT)));
                break;
            case ACTION_SET_SAFE_ENABLED:
                InboxActivity.setSafeEnabled(Boolean.parseBoolean(intent.getStringExtra(EXTRA_TEXT)));
                break;
            case ACTION_RELABEL_SAFE:
                InboxActivity.relabelSafeForTest();
                break;
            case ACTION_MOVE_SEND:
                InboxActivity.moveSendForTest();
                break;
            case ACTION_SET_SLOW_SET_TEXT:
                InboxActivity.setSlowSetText(Boolean.parseBoolean(intent.getStringExtra(EXTRA_TEXT)));
                break;
            case ACTION_SET_ROUTE:
                InboxActivity.setConversationRouteForTest(intent.getStringExtra(EXTRA_TEXT));
                break;
            case ACTION_ADD_BUBBLE:
                InboxActivity.addBubbleForTest(
                        intent.getStringExtra(EXTRA_TEXT),
                        intent.getStringExtra(EXTRA_ID),
                        intent.getStringExtra(EXTRA_DIRECTION));
                break;
            case ACTION_DUMP_A11Y:
                writeA11ySnapshot(context);
                break;
            default:
                break;
        }
    }

    /** M08c observation path: writes the three-key view to files/a11y.jsonl (rewritten per dump). */
    private static void writeA11ySnapshot(Context context) {
        File file = new File(context.getFilesDir(), A11Y_FILE);
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write((
                InboxActivity.a11ySnapshotForTest() + "\n"
            ).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("failed to write a11y snapshot", e);
        }
    }

    private static void writeClearReceipt(Context context, String token) {
        File file = new File(context.getFilesDir(), CLEAR_RECEIPT);
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write((token == null ? "cleared" : token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("failed to write clear receipt", e);
        }
    }

    private static void clearSent(Context context) {
        File file = new File(context.getFilesDir(), InboxActivity.SENT_FILE);
        try (FileOutputStream ignored = new FileOutputStream(file, false)) {
            // Opening with append=false truncates the file.
        } catch (IOException e) {
            throw new IllegalStateException("failed to clear sent.jsonl", e);
        }
        File mutations = new File(context.getFilesDir(), "mutation.jsonl");
        try (FileOutputStream ignored = new FileOutputStream(mutations, false)) {
            // C3 samples start from a clean mutation trace.
        } catch (IOException e) {
            throw new IllegalStateException("failed to clear mutation.jsonl", e);
        }
    }
}
