package dev.pocketagent.m0target;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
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

    private TextView title;
    private EditText input;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        title = findViewById(R.id.title);
        input = findViewById(R.id.input);
        Button send = findViewById(R.id.send);

        send.setOnClickListener(view -> sendMessage());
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
        input.setText("");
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
    static void setInputText(String text) {
        MainActivity activity = current == null ? null : current.get();
        if (activity != null) {
            activity.input.setText(text);
        }
    }
}
