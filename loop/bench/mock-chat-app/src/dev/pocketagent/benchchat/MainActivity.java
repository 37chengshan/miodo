package dev.pocketagent.benchchat;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 模拟真实聊天 App（微聊）的主页面：
 * - 顶部栏：标题 + 图标搜索按钮（支持展开搜索框按姓名搜联系人）
 * - 内容区：两个标签页「微聊」（15 条模拟会话，刻意把「爸」放在通讯录/搜索或底部，模拟真实查找路径）与「通讯录」（联系人列表）
 * - 底部栏：4 个带图标的导航标签（微聊 / 通讯录 / 发现 / 我）
 */
public final class MainActivity extends Activity {

    static final class ChatEntry {
        final String name;
        final String preview;
        final String time;
        final boolean isContact;

        ChatEntry(String name, String preview, String time, boolean isContact) {
            this.name = name;
            this.preview = preview;
            this.time = time;
            this.isContact = isContact;
        }
    }

    private static final List<ChatEntry> CONVERSATIONS = new ArrayList<>();
    private static final List<String> CONTACTS = new ArrayList<>();

    static {
        CONVERSATIONS.add(new ChatEntry("文件传输助手", "[图片] 发票报销单.pdf", "10:42", true));
        CONVERSATIONS.add(new ChatEntry("项目推进群(18)", "王芳：下午三点过一下发布清单", "10:15", false));
        CONVERSATIONS.add(new ChatEntry("快递驿站通知", "您有一个包裹已到达东门菜鸟驿站", "09:50", false));
        CONVERSATIONS.add(new ChatEntry("产品研发周会", "李华：接口联调已经全部通过", "09:30", false));
        CONVERSATIONS.add(new ChatEntry("订阅号消息", "[3条] 每日科技早报：芯片评测汇总", "08:45", false));
        CONVERSATIONS.add(new ChatEntry("小区物业管家", "本周五上午停水检修两小时通知", "昨天", false));
        CONVERSATIONS.add(new ChatEntry("外卖订单助手", "您的午餐已送达前台自提柜", "昨天", false));
        CONVERSATIONS.add(new ChatEntry("运动打卡小队", "周杰：今天跑了 5 公里，配速 530", "昨天", false));
        CONVERSATIONS.add(new ChatEntry("李华", "周末有空一起去打羽毛球吗？", "周二", true));
        CONVERSATIONS.add(new ChatEntry("张明", "会议改到周四下午两点，302会议室，别忘了带电脑", "周一", true));
        CONVERSATIONS.add(new ChatEntry("王芳", "合同扫描件我发你邮箱了", "周一", true));
        CONVERSATIONS.add(new ChatEntry("妈", "天冷了记得多穿衣服", "11-28", true));
        CONVERSATIONS.add(new ChatEntry("老同学聚会群", "班长：元旦聚餐地点投票截止今晚", "11-27", false));
        CONVERSATIONS.add(new ChatEntry("爸", "这周末有空回家吃饭吗？", "11-25", true));

        CONTACTS.add("爸");
        CONTACTS.add("妈");
        CONTACTS.add("张明");
        CONTACTS.add("李华");
        CONTACTS.add("王芳");
        CONTACTS.add("陈晨");
        CONTACTS.add("周杰");
        CONTACTS.add("文件传输助手");
    }

    private int activeTab = 0; // 0=微聊, 1=通讯录, 2=发现, 3=我
    private boolean searchOpen = false;
    private String searchQuery = "";

    private TextView headerTitle;
    private LinearLayout searchBar;
    private EditText searchInput;
    private LinearLayout listContainer;
    private TextView[] tabLabels = new TextView[4];
    private ImageView[] tabIcons = new ImageView[4];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        renderList();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#F5F5F5"));

        // 顶部栏
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#EDEDED"));
        header.setPadding(dp(16), dp(36), dp(12), dp(12));

        headerTitle = new TextView(this);
        headerTitle.setText("微聊");
        headerTitle.setTextSize(19f);
        headerTitle.setTextColor(Color.parseColor("#111111"));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(headerTitle, titleLp);

        ImageButton searchBtn = new ImageButton(this);
        searchBtn.setImageResource(android.R.drawable.ic_menu_search);
        searchBtn.setContentDescription("搜索");
        searchBtn.setBackgroundColor(Color.TRANSPARENT);
        searchBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
        searchBtn.setOnClickListener(v -> toggleSearch());
        header.addView(searchBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 展开式搜索栏
        searchBar = new LinearLayout(this);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setBackgroundColor(Color.WHITE);
        searchBar.setPadding(dp(12), dp(8), dp(12), dp(8));
        searchBar.setVisibility(View.GONE);

        searchInput = new EditText(this);
        searchInput.setHint("搜索联系人或聊天");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(15f);
        searchInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        searchInput.setBackground(roundedRect(Color.parseColor("#F2F2F2"), dp(8)));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                searchQuery = s == null ? "" : s.toString().trim();
                renderList();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchBar.addView(searchInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton closeSearch = new ImageButton(this);
        closeSearch.setImageResource(android.R.drawable.ic_menu_close_clear_cancel);
        closeSearch.setContentDescription("关闭搜索");
        closeSearch.setBackgroundColor(Color.TRANSPARENT);
        closeSearch.setOnClickListener(v -> {
            searchOpen = false;
            searchQuery = "";
            searchInput.setText("");
            searchBar.setVisibility(View.GONE);
            renderList();
        });
        searchBar.addView(closeSearch, new LinearLayout.LayoutParams(dp(40), dp(40)));
        root.addView(searchBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 中间滚动列表
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setBackgroundColor(Color.WHITE);
        scroll.addView(listContainer, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部导航栏（4 个带图标+文字的 Tab）
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setBackgroundColor(Color.parseColor("#F7F7F7"));
        bottomBar.setPadding(0, dp(6), 0, dp(16));

        String[] names = {"微聊", "通讯录", "发现", "我"};
        int[] icons = {
                android.R.drawable.sym_action_chat,
                android.R.drawable.ic_menu_myplaces,
                android.R.drawable.ic_menu_compass,
                android.R.drawable.ic_menu_manage
        };
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(4), dp(6), dp(4), dp(6));
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setContentDescription(names[i]);

            ImageView iv = new ImageView(this);
            iv.setImageResource(icons[i]);
            tabIcons[i] = iv;
            tab.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));

            TextView tv = new TextView(this);
            tv.setText(names[i]);
            tv.setTextSize(12f);
            tv.setGravity(Gravity.CENTER);
            tabLabels[i] = tv;
            tab.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            tab.setOnClickListener(v -> {
                activeTab = idx;
                searchOpen = false;
                searchQuery = "";
                searchInput.setText("");
                searchBar.setVisibility(View.GONE);
                headerTitle.setText(names[idx]);
                renderList();
            });
            bottomBar.addView(tab, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(bottomBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private void toggleSearch() {
        searchOpen = !searchOpen;
        searchBar.setVisibility(searchOpen ? View.VISIBLE : View.GONE);
        if (searchOpen) {
            searchInput.requestFocus();
        } else {
            searchQuery = "";
            searchInput.setText("");
        }
        renderList();
    }

    private void renderList() {
        for (int i = 0; i < 4; i++) {
            int c = (i == activeTab) ? Color.parseColor("#07C160") : Color.parseColor("#666666");
            tabLabels[i].setTextColor(c);
            tabIcons[i].setColorFilter(c);
        }
        listContainer.removeAllViews();

        if (searchOpen && !searchQuery.isEmpty()) {
            addSectionHeader("联系人搜索结果");
            int hits = 0;
            for (String c : CONTACTS) {
                if (c.contains(searchQuery)) {
                    addContactRow(c);
                    hits++;
                }
            }
            if (hits == 0) {
                addEmptyRow("未找到匹配「" + searchQuery + "」的联系人");
            }
            return;
        }

        if (activeTab == 0) {
            for (ChatEntry e : CONVERSATIONS) {
                addConversationRow(e);
            }
        } else if (activeTab == 1) {
            addSectionHeader("星标与常用联系人");
            for (String c : CONTACTS) {
                addContactRow(c);
            }
        } else if (activeTab == 2) {
            addSectionHeader("发现");
            addEmptyRow("朋友圈 / 扫一扫 / 搜一搜（模拟占位）");
        } else {
            addSectionHeader("个人中心");
            addEmptyRow("微聊测试账号 · 模拟基准专用");
        }
    }

    private void addSectionHeader(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12f);
        tv.setTextColor(Color.parseColor("#888888"));
        tv.setBackgroundColor(Color.parseColor("#F5F5F5"));
        tv.setPadding(dp(16), dp(8), dp(16), dp(8));
        listContainer.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void addEmptyRow(String msg) {
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextSize(14f);
        tv.setTextColor(Color.parseColor("#777777"));
        tv.setPadding(dp(16), dp(24), dp(16), dp(24));
        listContainer.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void addConversationRow(ChatEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        row.setClickable(true);
        row.setFocusable(true);

        TextView avatar = new TextView(this);
        avatar.setText(entry.name.substring(0, 1));
        avatar.setTextColor(Color.WHITE);
        avatar.setTextSize(16f);
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(roundedRect(Color.parseColor(entry.isContact ? "#07C160" : "#5B7CFA"), dp(8)));
        row.addView(avatar, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setPadding(dp(12), 0, dp(8), 0);

        TextView nameTv = new TextView(this);
        nameTv.setText(entry.name);
        nameTv.setTextSize(16f);
        nameTv.setTextColor(Color.parseColor("#111111"));
        mid.addView(nameTv);

        TextView previewTv = new TextView(this);
        previewTv.setText(entry.preview);
        previewTv.setTextSize(13f);
        previewTv.setTextColor(Color.parseColor("#888888"));
        previewTv.setSingleLine(true);
        mid.addView(previewTv);

        row.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView timeTv = new TextView(this);
        timeTv.setText(entry.time);
        timeTv.setTextSize(12f);
        timeTv.setTextColor(Color.parseColor("#AAAAAA"));
        row.addView(timeTv);

        row.setOnClickListener(v -> openChat(entry.name));
        listContainer.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addDivider();
    }

    private void addContactRow(String name) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        row.setClickable(true);
        row.setFocusable(true);

        TextView avatar = new TextView(this);
        avatar.setText(name.substring(0, 1));
        avatar.setTextColor(Color.WHITE);
        avatar.setTextSize(15f);
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(roundedRect(Color.parseColor("#07C160"), dp(8)));
        row.addView(avatar, new LinearLayout.LayoutParams(dp(38), dp(38)));

        TextView nameTv = new TextView(this);
        nameTv.setText(name);
        nameTv.setTextSize(16f);
        nameTv.setTextColor(Color.parseColor("#111111"));
        nameTv.setPadding(dp(12), 0, 0, 0);
        row.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> openChat(name));
        listContainer.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addDivider();
    }

    private void addDivider() {
        View d = new View(this);
        d.setBackgroundColor(Color.parseColor("#ECECEC"));
        listContainer.addView(d, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private GradientDrawable roundedRect(int color, int radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    private void openChat(String contactName) {
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra("contact", contactName);
        startActivity(i);
    }
}
