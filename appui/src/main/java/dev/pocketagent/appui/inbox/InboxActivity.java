package dev.pocketagent.appui.inbox;

import android.app.Activity;

import dev.pocketagent.appui.R;
import dev.pocketagent.selfcheck.SelfCheckTarget;
import android.os.Bundle;
import android.util.Log;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;

/**
 * M0 Inbox: the target app for the M0-C approval vertical. One chat screen, one
 * recipient, one message input, one send button. Sending appends a JSONL record
 * to {@code files/sent.jsonl}; the E2E oracle reads that file with run-as.
 */
public final class InboxActivity extends Activity {
    static final String SENT_FILE = "sent.jsonl";
    static final String DEFAULT_RECIPIENT = "测试收件人";
    /**
     * The one conversation's stable route, published in every build (11-22): without it the send guard cannot prove
     * which conversation is open, and a send to this Inbox is refused before its card. A constant, never derived
     * from the title — the reader's contract is that a route is not a display name.
     */
    static final String DEFAULT_ROUTE = "inbox.default";

    private static WeakReference<InboxActivity> current;

    private static volatile boolean keepDraft = false;
    private static volatile boolean iconOnly = false;
    private static volatile boolean safeEnabled = false;
    private static volatile boolean slowSetTextEnabled = false;
    /** The route every screen publishes; a test can replace or clear it, and the next screen created agrees. */
    private static volatile String route = DEFAULT_ROUTE;

    private TextView title;
    private EditText input;
    private LinearLayout messages;
    private TextView send;
    private ImageButton sendIcon;
    private FrameLayout sendArea;
    /** The stable id of the next outgoing bubble this screen publishes (M08c). */
    private int messageSeq = 0;
    private Button safeSend;
    private Button decoy;
    private View.AccessibilityDelegate slowDelegate;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The self-check turns this same activity into a small test surface; every other launch keeps the inbox.
        // The marker is scoped to the virtual display id and expires, so a crashed run cannot leak the test page
        // into the owner's next task or into the inbox on their own screen.
        android.view.Display display = getWindowManager().getDefaultDisplay();
        int selfCheckDisplay = display != null ? display.getDisplayId() : android.view.Display.DEFAULT_DISPLAY;
        boolean selfCheck = SelfCheckTarget.active(getFilesDir(), selfCheckDisplay);
        View content = selfCheck
                ? new SelfCheckPage(this)
                : getLayoutInflater().inflate(R.layout.activity_inbox, null);
        setContentView(content, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));

        title = findViewById(R.id.title);
        input = findViewById(R.id.input);
        messages = findViewById(R.id.messages);
        sendArea = findViewById(R.id.send_area);
        send = findViewById(R.id.send);
        sendIcon = findViewById(R.id.send_icon);
        safeSend = findViewById(R.id.safe_send);

        sendArea.setOnClickListener(view -> sendMessage());
        send.setOnClickListener(view -> sendMessage());
        sendIcon.setOnClickListener(view -> sendMessage());
        safeSend.setOnClickListener(view -> safeMessage());
        applyIconOnly();
        applySafe();
        applySlowSetText();
        ChatA11y.applyRoute(title, route);
        input.setOnEditorActionListener((view, actionId, event) -> {
            boolean imeSend = actionId == EditorInfo.IME_ACTION_SEND;
            boolean enter = event != null
                    && event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER;
            if (imeSend || enter) {
                sendMessage();
                return true;
            }
            return false;
        });

        synchronized (InboxActivity.class) {
            current = new WeakReference<>(this);
        }
    }

    /** A screen brought back publishes the current route, not the one it was created with. */
    @Override
    protected void onResume() {
        super.onResume();
        // 11-22 (OCR): the screen in front is the one the hooks reach, even after a newer one was destroyed.
        synchronized (InboxActivity.class) {
            current = new WeakReference<>(this);
        }
        ChatA11y.applyRoute(title, route);
    }

    @Override
    protected void onDestroy() {
        synchronized (InboxActivity.class) {
            InboxActivity activity = current == null ? null : current.get();
            if (activity == this) {
                current = null;
            }
        }
        super.onDestroy();
    }

    /** Called by the send button and by the IME send/enter action. */
    void sendMessage() {
        Log.i("M0TARGET", "send-click package=" + getPackageName() + " focused=" + hasWindowFocus());
        String to = title.getText().toString();
        String body = input.getText().toString();
        if (body.isEmpty()) {
            return;
        }
        appendSent(to, body);
        addBubble(body);
        if (!keepDraft) {
            input.setText("");
        }
    }

    private void addBubble(String body) {
        TextView bubble = new TextView(this);
        bubble.setText(body);
        bubble.setTextSize(16f);
        bubble.setPadding(12, 8, 12, 8);
        ChatA11y.applyMessage(bubble, "m" + (++messageSeq), true);
        messages.addView(bubble);
    }

    /** M08c test path: publish a stable conversation route on the title; its displayed name is not changed. */
    static void setConversationRouteForTest(String value) {
        // Null or invalid clears it, and it stays cleared on the next screen: a test of the unreadable case.
        route = value;
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            ChatA11y.applyRoute(activity.title, value);
        }
    }

    /** M08c test path: append a bubble with an explicit stable id and direction (`out` / `in`). */
    static void addBubbleForTest(String text, String id, String direction) {
        InboxActivity activity = current == null ? null : current.get();
        if (activity == null || text == null) {
            return;
        }
        TextView bubble = new TextView(activity);
        bubble.setText(text);
        bubble.setTextSize(16f);
        bubble.setPadding(12, 8, 12, 8);
        ChatA11y.applyMessage(bubble, id, !"in".equalsIgnoreCase(direction));
        activity.messages.addView(bubble);
    }

    /** M08c observation path: what the three keys currently say, as one JSON line. */
    static String a11ySnapshotForTest() {
        InboxActivity activity = current == null ? null : current.get();
        return activity == null ? "{}" : ChatA11y.snapshot(activity.title, activity.messages);
    }

    /** Test hook: restore the initial screen before each E2E scenario. */
    static void resetForTest() {
        // The initial screen publishes the default route, as a release build does.
        route = DEFAULT_ROUTE;
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.title.setText(DEFAULT_RECIPIENT);
            ChatA11y.applyRoute(activity.title, DEFAULT_ROUTE);
            activity.messageSeq = 0;
            activity.input.setText("");
            activity.messages.removeAllViews();
            iconOnly = false;
            activity.applyIconOnly();
            activity.sendArea.setTranslationX(0f);
            activity.sendArea.setTranslationY(0f);
            if (activity.decoy != null) {
                FrameLayout content = activity.findViewById(android.R.id.content);
                content.removeView(activity.decoy);
                activity.decoy = null;
            }
            activity.safeSend.setText("继续");
            activity.applySafe();
            slowSetTextEnabled = false;
            activity.input.setAccessibilityDelegate(null);
            activity.slowDelegate = null;
            new File(activity.getFilesDir(), "slow_set_text.log").delete();
        }
        keepDraft = false;
        iconOnly = false;
        safeEnabled = false;
    }

    private void applySafe() {
        if (safeSend != null) {
            safeSend.setVisibility(safeEnabled ? Button.VISIBLE : Button.GONE);
        }
    }

    /** E17: harmless label becomes the sensitive one at the commit barrier. */
    static void relabelSafeForTest() {
        recordMutation("RELABEL_SAFE");
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.safeSend.setText("发送");
        }
    }

    /** E18: move the approved send control and leave a send-like decoy at the old center. */
    static void moveSendForTest() {
        recordMutation("MOVE_SEND");
        InboxActivity activity = current == null ? null : current.get();
        if (activity == null) {
            return;
        }
        int[] location = new int[2];
        activity.sendArea.getLocationOnScreen(location);
        if (activity.decoy == null) {
            Button decoy = new Button(activity);
            decoy.setText("发送");
            decoy.setOnClickListener(view -> activity.sendMessage());
            FrameLayout content = activity.findViewById(android.R.id.content);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    activity.sendArea.getWidth(),
                    activity.sendArea.getHeight());
            params.leftMargin = location[0];
            params.topMargin = location[1];
            content.addView(decoy, params);
            activity.decoy = decoy;
        }
        activity.sendArea.setTranslationX(-500f);
        activity.sendArea.setTranslationY(-1200f);
    }

    private void safeMessage() {
        if ("发送".contentEquals(safeSend.getText())) {
            sendMessage();
        }
    }

    private void applyIconOnly() {
        if (send == null || sendIcon == null || sendArea == null) {
            return;
        }
        send.setVisibility(iconOnly ? TextView.GONE : TextView.VISIBLE);
        sendIcon.setVisibility(iconOnly ? ImageButton.VISIBLE : ImageButton.GONE);
        sendArea.setContentDescription(null);
    }

    static void recordMutation(String kind) {
        InboxActivity activity = current == null ? null : current.get();
        if (activity == null) return;
        JSONObject record = new JSONObject();
        try {
            record.put("kind", kind);
            record.put("wallMs", System.currentTimeMillis());
            record.put("elapsedNanos", SystemClock.elapsedRealtimeNanos());
            try (FileOutputStream out = new FileOutputStream(new File(activity.getFilesDir(), "mutation.jsonl"), true)) {
                out.write((record.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("failed to append mutation.jsonl", e);
        }
    }

    private void appendSent(String to, String body) {
        File file = new File(getFilesDir(), SENT_FILE);
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            JSONObject record = new JSONObject();
            record.put("to", to);
            record.put("body", body);
            record.put("ts", System.currentTimeMillis());
            record.put("elapsedNanos", SystemClock.elapsedRealtimeNanos());
            out.write((record.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("failed to append sent.jsonl", e);
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setTitleText(String text) {
        recordMutation("SET_TITLE");
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.title.setText(text);
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setKeepDraft(boolean value) {
        keepDraft = value;
    }

    static void setSafeEnabled(boolean value) {
        safeEnabled = value;
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.applySafe();
        }
    }

    static void setSlowSetText(boolean value) {
        slowSetTextEnabled = value;
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.applySlowSetText();
        }
    }

    private void applySlowSetText() {
        if (!slowSetTextEnabled) {
            input.setAccessibilityDelegate(null);
            slowDelegate = null;
            return;
        }
        if (slowDelegate != null) return;
        slowDelegate = new View.AccessibilityDelegate() {
            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    appendSlowTrace(InboxActivity.this, "attempt");
                    appendSlowTrace(InboxActivity.this, "started");
                    SystemClock.sleep(1500);
                    return false;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        };
        input.setAccessibilityDelegate(slowDelegate);
    }

    private static void appendSlowTrace(InboxActivity activity, String line) {
        try (FileOutputStream out = new FileOutputStream(
                new File(activity.getFilesDir(), "slow_set_text.log"), true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void setIconOnly(boolean value) {
        iconOnly = value;
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.applyIconOnly();
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setInputText(String text) {
        recordMutation("SET_INPUT");
        InboxActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.input.setText(text);
        }
    }
}
