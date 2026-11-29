/*
 * SC: the test surface the bundled inbox shows only while a self-check is running.
 *
 * The checks need effects, not ticks: a tap must change a count, a long press must change a word, a scroll must
 * move the visible rows, and fifteen seconds of frames and tree must keep changing. The normal inbox has none of
 * those, and the product's own inbox must not grow a permanent test page. `SelfCheckTarget` therefore turns this
 * surface on with a short-lived file marker, and `DeviceSelfCheckPort.release()` removes it.
 *
 * Every control has the same id the normal inbox uses where one exists (`title`, `messages`, `input`, `send_area`,
 * ...), so `InboxActivity`'s listeners and accessibility hooks keep working without a second activity or a second
 * engine target. The extra labels are the contract `SelfCheckTarget` publishes.
 */
package dev.pocketagent.appui.inbox;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.pocketagent.appui.R;
import dev.pocketagent.selfcheck.SelfCheckTarget;

public final class SelfCheckPage extends LinearLayout {
    private static final long TICK_MS = 250L;
    private static final int ROWS = 60;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView count;
    private TextView tick;
    private TextView longPressEffect;
    private View strip;
    private int taps;
    private int ticks;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            ticks++;
            if (tick != null) {
                tick.setText(SelfCheckTarget.TICK_PREFIX + " " + ticks);
            }
            if (strip != null) {
                strip.setBackgroundColor(ticks % 2 == 0 ? SelfCheckTarget.STRIP_DARK : SelfCheckTarget.STRIP_LIGHT);
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    public SelfCheckPage(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundColor(Color.WHITE);
        int pad = dp(16);
        setPadding(pad, pad, pad, pad);

        addView(text(SelfCheckTarget.TITLE_LABEL, 20f, R.id.title));
        addView(text("自检临时页面；自检结束后自动退出", 13f, View.NO_ID));

        count = text(SelfCheckTarget.COUNT_PREFIX + " 0", 16f, View.NO_ID);
        addView(count);
        Button button = new Button(context);
        button.setText(SelfCheckTarget.BUTTON_LABEL);
        button.setAllCaps(false);
        button.setOnClickListener(view -> {
            taps++;
            count.setText(SelfCheckTarget.COUNT_PREFIX + " " + taps);
        });
        addView(button);

        EditText input = new EditText(context);
        input.setId(R.id.input);
        input.setHint(SelfCheckTarget.INPUT_LABEL);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(false);
        addView(input, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        tick = text(SelfCheckTarget.TICK_PREFIX + " 0", 14f, View.NO_ID);
        addView(tick);

        // A large, exact colour the device port looks for in the frame. A mirrored main-screen picture has no reason
        // to contain it, and a black frame has no colour at all.
        View marker = new View(context);
        marker.setBackgroundColor(SelfCheckTarget.MARKER_COLOR);
        addView(marker, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24)));

        strip = new View(context);
        strip.setBackgroundColor(SelfCheckTarget.STRIP_DARK);
        addView(strip, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(20)));

        longPressEffect = text("长按未触发", 14f, View.NO_ID);
        addView(longPressEffect);
        TextView hold = text(SelfCheckTarget.LONG_PRESS_LABEL, 16f, View.NO_ID);
        hold.setClickable(true);
        hold.setFocusable(true);
        hold.setPadding(0, dp(12), 0, dp(12));
        hold.setOnLongClickListener(view -> {
            longPressEffect.setText(SelfCheckTarget.LONG_PRESS_EFFECT);
            return true;
        });
        addView(hold);

        LinearLayout rows = new LinearLayout(context);
        rows.setId(R.id.messages);
        rows.setOrientation(VERTICAL);
        for (int i = 1; i <= ROWS; i++) {
            TextView row = text(SelfCheckTarget.ROW_PREFIX + " " + i, 16f, View.NO_ID);
            row.setPadding(0, dp(12), 0, dp(12));
            rows.addView(row);
        }
        ScrollView scroll = new ScrollView(context);
        scroll.addView(rows);
        addView(scroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        // The ids InboxActivity binds in every build. They are never used by the checks, but keeping them means the
        // normal listeners and guards have the same objects and this page needs no second activity.
        FrameLayout sendArea = new FrameLayout(context);
        sendArea.setId(R.id.send_area);
        TextView send = text("发送", 16f, R.id.send);
        send.setClickable(true);
        send.setFocusable(true);
        sendArea.addView(send, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        ImageButton icon = new ImageButton(context);
        icon.setId(R.id.send_icon);
        icon.setImageResource(android.R.drawable.ic_dialog_email);
        icon.setContentDescription(null);
        icon.setVisibility(View.GONE);
        sendArea.addView(icon, new FrameLayout.LayoutParams(dp(64), dp(64)));
        sendArea.setClickable(true);
        sendArea.setFocusable(true);
        addView(sendArea, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        Button safe = new Button(context);
        safe.setId(R.id.safe_send);
        safe.setText("继续");
        safe.setVisibility(View.GONE);
        addView(safe);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(ticker);
        super.onDetachedFromWindow();
    }

    private TextView text(String value, float size, int id) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(Color.BLACK);
        if (id != View.NO_ID) view.setId(id);
        view.setPadding(0, dp(4), 0, dp(4));
        return view;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
