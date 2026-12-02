package dev.pocketagent.benchchat;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 模拟聊天对话页：
 * - 顶部：图标返回按钮 + 联系人名称
 * - 中间：预置历史消息气泡 + 新发送消息气泡
 * - 底部：EditText 输入框 + 带图标的发送按钮（非纯文字按钮）
 * 发送时追加记录到 files/sent.jsonl 并打 BENCHCHAT 日志，供基准脚本客观验收。
 */
public final class ChatActivity extends Activity {
    static final String SENT_FILE = "sent.jsonl";

    private String contact;
    private LinearLayout bubbleList;
    private ScrollView scroll;
    private EditText input;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        contact = getIntent().getStringExtra("contact");
        if (contact == null || contact.isEmpty()) {
            contact = "爸";
        }
        buildUi();
        seedHistory();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#EDEDED"));

        // 顶部栏
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#EDEDED"));
        header.setPadding(dp(8), dp(36), dp(16), dp(12));

        ImageButton back = new ImageButton(this);
        back.setImageResource(android.R.drawable.ic_menu_revert);
        back.setContentDescription("返回");
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText(contact);
        title.setTextSize(19f);
        title.setTextColor(Color.parseColor("#111111"));
        title.setPadding(dp(8), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 聊天记录区
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        bubbleList = new LinearLayout(this);
        bubbleList.setOrientation(LinearLayout.VERTICAL);
        bubbleList.setPadding(dp(12), dp(12), dp(12), dp(12));
        scroll.addView(bubbleList, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部输入栏
        LinearLayout composer = new LinearLayout(this);
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setBackgroundColor(Color.parseColor("#F7F7F7"));
        composer.setPadding(dp(10), dp(8), dp(10), dp(18));

        input = new EditText(this);
        input.setHint("发消息...");
        input.setTextSize(15f);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setBackground(roundedRect(Color.WHITE, dp(8)));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setSingleLine(true);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                doSend();
                return true;
            }
            return false;
        });
        composer.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 带图标的发送按钮容器（图标 + 文案，非纯文字按钮）
        LinearLayout sendBtn = new LinearLayout(this);
        sendBtn.setOrientation(LinearLayout.HORIZONTAL);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setBackground(roundedRect(Color.parseColor("#07C160"), dp(8)));
        sendBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        sendBtn.setClickable(true);
        sendBtn.setFocusable(true);
        sendBtn.setContentDescription("发送");
        sendBtn.setOnClickListener(v -> doSend());

        ImageView sendIcon = new ImageView(this);
        sendIcon.setImageResource(android.R.drawable.ic_menu_send);
        sendIcon.setColorFilter(Color.WHITE);
        sendBtn.addView(sendIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        TextView sendText = new TextView(this);
        sendText.setText("发送");
        sendText.setTextColor(Color.WHITE);
        sendText.setTextSize(14f);
        sendText.setPadding(dp(4), 0, 0, 0);
        sendBtn.addView(sendText);

        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.leftMargin = dp(8);
        composer.addView(sendBtn, sendLp);

        root.addView(composer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    private void seedHistory() {
        if ("爸".equals(contact)) {
            addBubble("爸：最近工作忙不忙，注意身体", false);
            addBubble("还行，这周项目收尾", true);
            addBubble("爸：这周末有空回家吃饭吗？", false);
        } else if ("张明".equals(contact)) {
            addBubble("张明：下周的方案文档我看过了，整体没问题", false);
            addBubble("好的，收到", true);
            addBubble("张明：会议改到周四下午两点，302会议室，别忘了带电脑", false);
        } else if ("妈".equals(contact)) {
            addBubble("妈：天冷了记得多穿衣服", false);
        } else {
            addBubble(contact + "：你好，有事直接留言", false);
        }
    }

    private void addBubble(String text, boolean outgoing) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(outgoing ? Gravity.END : Gravity.START);
        wrap.setPadding(0, dp(6), 0, dp(6));

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15f);
        tv.setTextColor(Color.parseColor("#111111"));
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setBackground(roundedRect(Color.parseColor(outgoing ? "#95EC69" : "#FFFFFF"), dp(8)));

        wrap.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bubbleList.addView(wrap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void doSend() {
        String body = input.getText().toString().trim();
        if (body.isEmpty()) {
            return;
        }
        addBubble(body, true);
        input.setText("");
        recordSent(contact, body);
        Log.i("BENCHCHAT", "SENT to=" + contact + " body=" + body);
    }

    private void recordSent(String to, String body) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("to", to);
            obj.put("body", body);
            obj.put("ts", System.currentTimeMillis());
            File out = new File(getFilesDir(), SENT_FILE);
            try (FileOutputStream fos = new FileOutputStream(out, true)) {
                fos.write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.e("BENCHCHAT", "recordSent failed", e);
        }
    }

    private GradientDrawable roundedRect(int color, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }
}
