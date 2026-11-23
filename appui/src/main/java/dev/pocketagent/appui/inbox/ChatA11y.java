package dev.pocketagent.appui.inbox;

import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * The Inbox's accessibility metadata contract (M08c), for the coordinator's observation projection.
 *
 * Exactly one key per node, and only on the two node kinds that carry identity:
 *
 *  - the conversation title gets {@link #KEY_ROUTE} = a stable conversation id (`chat.alpha`);
 *  - one message bubble gets exactly one of {@link #KEY_OUTGOING} (the owner's own message) or
 *    {@link #KEY_INCOMING} (the other side's), whose value is a stable message id (`m.1`).
 *
 * The title's view id is **not** changed: the name shown on it is still the recipient's display name, and the
 * route is metadata beside it. Values are restricted to {@link #VALUE}; an invalid value publishes no key rather
 * than an ambiguous one. Every build publishes the default route ({@link InboxActivity#DEFAULT_ROUTE}) and the
 * outgoing ids; only the receiver that replaces them for a scenario is debug-only.
 */
public final class ChatA11y {

    public static final String KEY_ROUTE = "dev.pocketagent.chat.route";
    public static final String KEY_OUTGOING = "dev.pocketagent.chat.outgoing";
    public static final String KEY_INCOMING = "dev.pocketagent.chat.incoming";

    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9._:-]{1,96}");

    /** One bubble's published identity, kept on the view so a dump can show what the accessibility node says. */
    static final class Meta {
        final String id;
        final boolean outgoing;

        Meta(String id, boolean outgoing) {
            this.id = id;
            this.outgoing = outgoing;
        }
    }

    private ChatA11y() {
    }

    public static boolean isValid(String value) {
        return value != null && VALUE.matcher(value).matches();
    }

    /** Publishes the title's stable route; an invalid/blank route removes the key instead of guessing one. */
    public static void applyRoute(TextView title, String route) {
        // 11-22 (OCR): a service may hold the title's node from before; tell it the node changed, even though the
        // visible text did not, or the send guard keeps reading the old route.
        title.post(() -> title.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED));
        if (!isValid(route)) {
            title.setAccessibilityDelegate(null);
            title.setTag(null);
            return;
        }
        title.setTag(route);
        title.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.getExtras().putString(KEY_ROUTE, route);
            }
        });
    }

    /** Publishes exactly one direction key on this bubble; an invalid/blank id publishes none. */
    public static void applyMessage(TextView bubble, String id, boolean outgoing) {
        if (!isValid(id)) {
            bubble.setAccessibilityDelegate(null);
            bubble.setTag(null);
            return;
        }
        bubble.setTag(new Meta(id, outgoing));
        bubble.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.getExtras().putString(outgoing ? KEY_OUTGOING : KEY_INCOMING, id);
            }
        });
    }

    static void clear(TextView title) {
        title.setAccessibilityDelegate(null);
        title.setTag(null);
    }

    /**
     * What the current screen publishes, as one JSON line for `files/a11y.jsonl`.
     *
     * This is the observation path that does not need the accessibility backend: a harness can broadcast
     * DUMP_A11Y and `run-as` this file to see the exact three keys and their values.
     */
    static String snapshot(TextView title, ViewGroup messages) {
        try {
            JSONObject root = new JSONObject();
            root.put("title", title.getText().toString());
            Object tag = title.getTag();
            root.put("route", tag instanceof String ? tag : JSONObject.NULL);
            JSONArray bubbles = new JSONArray();
            for (int i = 0; i < messages.getChildCount(); i++) {
                View child = messages.getChildAt(i);
                if (!(child instanceof TextView) || !(child.getTag() instanceof Meta)) {
                    continue;
                }
                Meta meta = (Meta) child.getTag();
                JSONObject row = new JSONObject();
                row.put("text", ((TextView) child).getText().toString());
                row.put("id", meta.id);
                row.put("direction", meta.outgoing ? "out" : "in");
                bubbles.put(row);
            }
            root.put("bubbles", bubbles);
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException("failed to build a11y snapshot", e);
        }
    }
}
