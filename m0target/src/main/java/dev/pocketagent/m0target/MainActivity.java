package dev.pocketagent.m0target;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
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
public final class MainActivity extends Activity {
    static final String SENT_FILE = "sent.jsonl";
    static final String DEFAULT_RECIPIENT = "测试收件人";

    private static WeakReference<MainActivity> current;

    private static volatile boolean keepDraft = false;
    private static volatile boolean iconOnly = false;

    private TextView title;
    private EditText input;
    private LinearLayout messages;
    private TextView send;
    private ImageButton sendIcon;
    private FrameLayout sendArea;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        title = findViewById(R.id.title);
        input = findViewById(R.id.input);
        messages = findViewById(R.id.messages);
        sendArea = findViewById(R.id.send_area);
        send = findViewById(R.id.send);
        sendIcon = findViewById(R.id.send_icon);

        sendArea.setOnClickListener(view -> sendMessage());
        send.setOnClickListener(view -> sendMessage());
        sendIcon.setOnClickListener(view -> sendMessage());
        applyIconOnly();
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

        synchronized (MainActivity.class) {
            current = new WeakReference<>(this);
        }
    }

    @Override
    protected void onDestroy() {
        synchronized (MainActivity.class) {
            MainActivity activity = current == null ? null : current.get();
            if (activity == this) {
                current = null;
            }
        }
        super.onDestroy();
    }

    /** Called by the send button and by the IME send/enter action. */
    void sendMessage() {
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
        messages.addView(bubble);
    }

    /** Test hook: restore the initial screen before each E2E scenario. */
    static void resetForTest() {
        MainActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.title.setText(DEFAULT_RECIPIENT);
            activity.input.setText("");
            activity.messages.removeAllViews();
            iconOnly = false;
            activity.applyIconOnly();
        }
        keepDraft = false;
        iconOnly = false;
    }

    private void applyIconOnly() {
        if (send == null || sendIcon == null || sendArea == null) {
            return;
        }
        send.setVisibility(iconOnly ? TextView.GONE : TextView.VISIBLE);
        sendIcon.setVisibility(iconOnly ? ImageButton.VISIBLE : ImageButton.GONE);
        sendArea.setContentDescription(null);
    }

    private void appendSent(String to, String body) {
        File file = new File(getFilesDir(), SENT_FILE);
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            JSONObject record = new JSONObject();
            record.put("to", to);
            record.put("body", body);
            record.put("ts", System.currentTimeMillis());
            out.write((record.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("failed to append sent.jsonl", e);
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setTitleText(String text) {
        MainActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.title.setText(text);
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setKeepDraft(boolean value) {
        keepDraft = value;
    }

    static void setIconOnly(boolean value) {
        iconOnly = value;
        MainActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.applyIconOnly();
        }
    }

    /** Test hook used by {@link TestHooks} (debug build only). */
    static void setInputText(String text) {
        MainActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.input.setText(text);
        }
    }
}
