package io.github.nagramcheckin;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 配置界面：唯一用途就是「手动添加签到指令」。
 * 写进 SharedPreferences({@link Config#PREFS})，宿主进程通过 remote preferences 只读读取。
 */
public class MainActivity extends Activity {

    private SharedPreferences sp;
    private final List<Target> items = new ArrayList<>();
    private final Map<String, Long> statusAt = new HashMap<>();
    private final Map<String, Boolean> statusOk = new HashMap<>();
    private final Map<String, String> statusMsg = new HashMap<>();
    private final Map<String, String> statusSrc = new HashMap<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout content;
    private LinearLayout listBox;
    private TextView emptyHint;
    private TextView summary;
    private boolean night;
    private Switch masterSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        sp = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        setContentView(buildRoot());
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        pushConfig();
    }

    // ────────────────────────────── 界面骨架 ──────────────────────────────

    private View buildRoot() {
        ScrollView root = new ScrollView(this);
        root.setBackgroundColor(cBg());
        root.setFillViewport(true);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = dp(20);
        content.setPadding(p, p, p, p);
        root.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                int pad = dp(20);
                content.setPadding(pad, pad + bars.top, pad, pad + bars.bottom);
                return insets;
            }
        });

        TextView title = new TextView(this);
        title.setText("群签到");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(cText());
        content.addView(title);

        TextView sub = new TextView(this);
        sub.setText("手动添加指令 · 到点自动在 Nagram 里发送");
        sub.setTextSize(13);
        sub.setTextColor(cSub());
        sub.setPadding(0, dp(4), 0, dp(16));
        content.addView(sub);

        // ── 顶部操作区：一键签到 / 添加签到指令 ──

        // 一键签到（最上面，主操作）
        TextView fire = bigBtn("⚡ 一键签到", true, v -> {
            if (items.isEmpty()) {
                Toast.makeText(this, "先添加一条签到指令", Toast.LENGTH_SHORT).show();
                return;
            }
            requestManual();
        });
        content.addView(fire);

        TextView fireHint = new TextView(this);
        fireHint.setText("只补今天还没成功的条目，已经成功的不动；Nagram 需要在后台开着。");
        fireHint.setTextSize(12);
        fireHint.setTextColor(cSub());
        fireHint.setPadding(dp(4), dp(8), dp(4), 0);
        content.addView(fireHint);

        // 添加签到指令（紧跟其后）
        TextView add = bigBtn("＋ 添加签到指令", false, v -> addOrEdit(null, -1));
        content.addView(add, gapTop(12));

        // 今日战况
        summary = new TextView(this);
        summary.setTextSize(13);
        summary.setTextColor(cSub());
        summary.setTypeface(Typeface.DEFAULT_BOLD);
        summary.setPadding(dp(4), dp(14), dp(4), 0);
        content.addView(summary);

        // 总开关
        LinearLayout card = card();
        masterSwitch = new Switch(this);
        masterSwitch.setText("启用自动签到");
        masterSwitch.setTextSize(16);
        masterSwitch.setTextColor(cText());
        masterSwitch.setPadding(0, dp(4), 0, dp(4));
        masterSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            sp.edit().putBoolean(Config.K_ENABLED, isChecked).apply();
            updateEmptyHint();
            pushConfig();
        });
        card.addView(masterSwitch);

        TextView swHint = new TextView(this);
        swHint.setText("关掉后不会按时间自动发送，配置保留；顶部「一键签到」仍然可用。");
        swHint.setTextSize(12);
        swHint.setTextColor(cSub());
        swHint.setPadding(0, dp(2), 0, 0);
        card.addView(swHint);
        content.addView(card, gapTop(12));

        // 列表标题
        TextView label = new TextView(this);
        label.setText("签到指令");
        label.setTextSize(13);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextColor(cSub());
        label.setPadding(dp(4), dp(16), 0, dp(8));
        content.addView(label);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        content.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        emptyHint = new TextView(this);
        emptyHint.setText("还没有配置。点上面的「＋ 添加签到指令」加一条，例如：目标 @yourgroup，指令 /checkin，时间 08:00。");
        emptyHint.setTextSize(13);
        emptyHint.setTextColor(cSub());
        emptyHint.setLineSpacing(dp(2), 1f);
        emptyHint.setPadding(dp(4), dp(6), dp(4), dp(6));
        content.addView(emptyHint);

        content.addView(infoCard(), gapTop(20));
        return root;
    }

    private View infoCard() {
        LinearLayout card = card();
        TextView h = new TextView(this);
        h.setText("使用说明");
        h.setTextSize(15);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setTextColor(cText());
        card.addView(h);

        TextView t = new TextView(this);
        t.setText("1. 在 LSPosed 里启用本模块，作用域勾选 Nagram（第三方客户端也要单独勾）。\n"
                + "2. 完全停止 Nagram 再打开，模块才会注入。\n"
                + "3. 目标填 @群用户名 或 t.me 链接最省事；私有群可填数字 id（形如 -1001234567890），"
                + "但需要你先在 Nagram 里打开过那个会话。\n"
                + "4. 到点会从「你选的账号」发一条消息，不改动其它任何东西；成功后当天不再重复发。\n"
                + "4.1 多账号客户端里每个号的会话是独立的：用 1 号去发 2 号才加过的群，"
                + "要么直接 403，要么消息落到另一个号的聊天记录里、你在当前号里当然看不到。"
                + "所以每条都能选账号；选「自动」时会先试、发不进去再换号。\n"
                + "4.2 每次发完会顺手拉一次这个会话最近几条记录，核对这条到底在不在群里："
                + "结果是「·群内已确认」说明真有，是「·群内没查到这条」就要留意，"
                + "多半发进了别的账号或触发了群限制。\n"
                + "5. 每条右上角是状态标志：✅ 已成功 / ❌ 失败 / 待发送，下面小字写明时间、"
                + "是自动还是手动、失败原因。\n"
                + "6. 顶部「⚡ 一键签到」立刻补发今天还没成功的所有条目，已经成功的不动。\n"
                + "7. Nagram 被系统杀掉时发不出去，下次打开会在当天补签；手动请求只保留 5 分钟。\n"
                + "8. 失败原因会写在条目下方。CHAT_WRITE_FORBIDDEN 表示那个群/频道不允许你发言，"
                + "不是模块的问题；USER_BANNED_IN_CHANNEL、CHAT_ADMIN_REQUIRED 同理。\n"
                + "9. 详细日志：LSPosed → 日志，标签 NagramCheckIn。");
        t.setTextSize(13);
        t.setTextColor(cSub());
        t.setLineSpacing(dp(4), 1f);
        t.setPadding(0, dp(8), 0, 0);
        card.addView(t);
        return card;
    }

    // ────────────────────────────── 数据 ──────────────────────────────

    private void reload() {
        items.clear();
        items.addAll(Config.readTargets(sp));
        if (migrateToAuto()) {
            items.clear();
            items.addAll(Config.readTargets(sp));
        }
        if (masterSwitch != null) masterSwitch.setChecked(Config.readEnabled(sp));
        loadStatus();
        renderList();
    }

    /**
     * 老版本把每个条目都写死了「账号 1」（account=0），而很多人的群其实全在第二个号上，
     * 结果签到消息发进了一个自己根本没在看的账号——聊天记录里自然找不到。这里一次性把它们
     * 迁到「自动」（= 优先用你当前在用的号），除非你后来手动改过。
     */
    private boolean migrateToAuto() {
        if (sp.getBoolean("migrated_auto", false)) return false;
        boolean changed = false;
        for (Target t : items) {
            if (t.account == 0) {
                t.account = -1;
                changed = true;
            }
        }
        sp.edit().putBoolean("migrated_auto", true).apply();
        if (changed) {
            sp.edit().putString(Config.K_TARGETS, Config.toJson(items)).apply();
            pushConfig();
            Toast.makeText(this, "已把 " + items.size() + " 条改为「账号 自动」：优先用你当前在用的号",
                    Toast.LENGTH_LONG).show();
        }
        return changed;
    }

    /**
     * 宿主每次发完会通过 ConfProvider 把结果写回这里。
     * 存 at/ok/msg/src 四项，「标志」由界面按日期自己算，比存死文案更耐放。
     */
    private void loadStatus() {
        statusAt.clear();
        statusOk.clear();
        statusMsg.clear();
        statusSrc.clear();
        try {
            SharedPreferences rp = getSharedPreferences(Config.STATUS_PREFS, MODE_PRIVATE);
            JSONObject all = new JSONObject(rp.getString(Config.STATUS_KEY, "{}"));
            java.util.Iterator<String> it = all.keys();
            while (it.hasNext()) {
                String id = it.next();
                JSONObject e = all.optJSONObject(id);
                if (e == null) continue;
                statusAt.put(id, Long.valueOf(e.optLong("at", 0L)));
                statusOk.put(id, Boolean.valueOf(e.optInt("ok", 0) != 0));
                statusMsg.put(id, e.optString("msg", ""));
                statusSrc.put(id, e.optString("src", "auto"));
            }
        } catch (Throwable ignored) {
        }
    }

    private String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private String keyOf(long at) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(at));
    }

    private String clockOf(long at) {
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(at));
    }

    private boolean okToday(String id) {
        Long at = statusAt.get(id);
        return at != null && at.longValue() > 0
                && keyOf(at.longValue()).equals(todayKey())
                && Boolean.TRUE.equals(statusOk.get(id));
    }

    private boolean failToday(String id) {
        Long at = statusAt.get(id);
        return at != null && at.longValue() > 0
                && keyOf(at.longValue()).equals(todayKey())
                && !Boolean.TRUE.equals(statusOk.get(id));
    }

    /** 顶部战况：今日成功 / 失败 / 还没发的条数。 */
    private void renderSummary() {
        if (summary == null) return;
        int ok = 0;
        int bad = 0;
        int pending = 0;
        for (Target t : items) {
            boolean o = okToday(t.id);
            boolean f = failToday(t.id);
            if (o) ok++;
            else if (f) bad++;
            else if (t.enabled) pending++;
        }
        summary.setText("今日：成功 " + ok + " · 失败 " + bad + " · 待发 " + pending);
        summary.setTextColor(bad > 0 ? cDanger() : (ok > 0 ? cAccent() : cSub()));
    }

    // ────────────────────────────── 手动签到 ──────────────────────────────

    /**
     * 广播给宿主：它收到就立刻发，不用等 20 秒心跳。
     * 只补「今天还没成功」的条目，已经成功的不动，避免重复刷屏。
     */
    private void requestManual() {
        try {
            Push.manual(this, sp, null, false);
            Toast.makeText(this, "已通知 Nagram，正在发送…", Toast.LENGTH_SHORT).show();
            ui.removeCallbacksAndMessages(null);
            ui.postDelayed(this::reload, 4000L);
            ui.postDelayed(this::reload, 12000L);
            ui.postDelayed(this::reload, 25000L);
        } catch (Throwable t) {
            Toast.makeText(this, "提交失败：" + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void renderList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            final int index = i;
            final Target t = items.get(i);
            listBox.addView(row(t, index));
        }
        updateEmptyHint();
        renderSummary();
    }

    private void updateEmptyHint() {
        if (emptyHint == null) return;
        emptyHint.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void persist() {
        sp.edit().putString(Config.K_TARGETS, Config.toJson(items)).apply();
        pushConfig();
    }

    /** 每次配置变动都推一份给宿主，宿主存进自己的 prefs，改完无需重启。 */
    private void pushConfig() {
        try {
            Push.config(this, sp);
        } catch (Throwable ignored) {
        }
    }

    private View row(Target t, int index) {
        LinearLayout card = card();
        card.setAlpha(t.enabled ? 1f : 0.55f);

        // 第一行：备注 + 时间 …… 右侧状态角标
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(this);
        name.setText(t.label() + "   " + t.time);
        name.setTextSize(16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(cText());
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        head.addView(name, nlp);
        head.addView(badge(t));
        card.addView(head);

        TextView cmd = new TextView(this);
        cmd.setText(t.target + "  →  " + t.command);
        cmd.setTextSize(13);
        cmd.setTextColor(cSub());
        cmd.setPadding(0, dp(4), 0, 0);
        card.addView(cmd);

        TextView meta = new TextView(this);
        meta.setText((t.account < 0 ? "账号 自动" : "账号 " + (t.account + 1))
                + " · 随机延迟 " + t.jitter + " 分 · 重试 " + t.retries
                + (t.enabled ? "" : " · 已停用"));
        meta.setTextSize(12);
        meta.setTextColor(cSub());
        meta.setPadding(0, dp(2), 0, 0);
        card.addView(meta);

        String detail = statusDetail(t);
        if (detail != null) {
            TextView d = new TextView(this);
            d.setText(detail);
            d.setTextSize(12);
            d.setTextColor(okToday(t.id) ? cAccent() : cDanger());
            d.setPadding(0, dp(6), 0, 0);
            d.setLineSpacing(dp(2), 1f);
            card.addView(d);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(10), 0, 0);

        actions.addView(action("编辑", cAccent(), v -> addOrEdit(t, index)));
        actions.addView(action(t.enabled ? "停用" : "启用", cSub(), v -> {
            t.enabled = !t.enabled;
            persist();
            renderList();
        }));
        actions.addView(action("删除", cDanger(), v -> confirmDelete(t, index)));
        card.addView(actions);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    /** 成功/失败/待发 的状态角标。 */
    private TextView badge(Target t) {
        String text;
        int color;
        if (okToday(t.id)) {
            text = "✅ 已成功";
            color = cAccent();
        } else if (failToday(t.id)) {
            text = "❌ 失败";
            color = cDanger();
        } else if (!t.enabled) {
            text = "已停用";
            color = cSub();
        } else {
            text = "待发送";
            color = cSub();
        }
        return pill(text, color);
    }

    /** 角标下面那行细节：几点发的、失败了为什么。 */
    private String statusDetail(Target t) {
        Long at = statusAt.get(t.id);
        if (at == null || at.longValue() <= 0) return null;
        long ts = at.longValue();
        String src = "manual".equals(statusSrc.get(t.id)) ? "手动" : "自动";
        if (keyOf(ts).equals(todayKey())) {
            if (Boolean.TRUE.equals(statusOk.get(t.id))) {
                return "今天 " + clockOf(ts) + " 已发送成功 · " + src;
            }
            String msg = statusMsg.get(t.id);
            return "今天 " + clockOf(ts) + " 发送失败 · " + src
                    + (msg != null && msg.length() > 0 ? "：" + msg : "");
        }
        String msg = statusMsg.get(t.id);
        if (Boolean.TRUE.equals(statusOk.get(t.id))) {
            return "上次 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ts)) + " 成功 · " + src;
        }
        if (msg != null && msg.length() > 0) {
            return "上次 " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ts))
                    + " 失败：" + msg;
        }
        return null;
    }

    private TextView pill(String text, int color) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(12);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextColor(color);
        v.setPadding(dp(9), dp(3), dp(9), dp(3));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(withAlpha(color, 0.12f));
        bg.setCornerRadius(dp(10));
        v.setBackground(bg);
        return v;
    }

    private void confirmDelete(final Target t, final int index) {
        new AlertDialog.Builder(this)
                .setTitle("删除这条签到？")
                .setMessage(t.label() + "\n" + t.target + " → " + t.command)
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    if (index >= 0 && index < items.size()) items.remove(index);
                    persist();
                    renderList();
                    Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    // ────────────────────────────── 编辑弹窗 ──────────────────────────────

    private void addOrEdit(final Target origin, final int index) {
        final Target t = origin == null ? new Target() : origin.copy();
        if (origin == null) t.id = "t" + UUID.randomUUID().toString().substring(0, 8);
        if (t.time == null || t.time.length() == 0) t.time = "08:00";

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(8));

        final EditText fName = field(box, "备注（可留空）", t.name, InputType.TYPE_CLASS_TEXT);
        final EditText fTarget = field(box, "目标：@用户名 / t.me/xxx / -1001234567890", t.target,
                InputType.TYPE_CLASS_TEXT);
        final EditText fCmd = field(box, "签到指令，例如 /checkin", t.command, InputType.TYPE_CLASS_TEXT);
        final EditText fTime = field(box, "每天发送时间 HH:mm", t.time,
                InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        final EditText fJitter = field(box, "随机延迟分钟（0-60）", String.valueOf(t.jitter),
                InputType.TYPE_CLASS_NUMBER);
        final EditText fRetry = field(box, "失败重试次数（0-3）", String.valueOf(t.retries),
                InputType.TYPE_CLASS_NUMBER);
        final int[] accChoice = accountPicker(box, t.account);

        final CheckBox enable = new CheckBox(this);
        enable.setText("启用这一条");
        enable.setTextColor(cText());
        enable.setChecked(t.enabled);
        enable.setPadding(0, dp(6), 0, 0);
        box.addView(enable);

        TextView tip = new TextView(this);
        tip.setText("提示：保存后若今天的时间点已过，会在 Nagram 运行后约 20 秒内补发一次。"
                + "\n「自动」会先试你选的号，发不进去再换另一个已登录的号，并在结果里标出用的是哪个号。");
        tip.setTextSize(12);
        tip.setTextColor(cSub());
        tip.setPadding(0, dp(8), 0, 0);
        box.addView(tip);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle(origin == null ? "添加签到指令" : "编辑签到指令")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String target = fTarget.getText().toString().trim();
                    String cmd = fCmd.getText().toString().trim();
                    String time = fTime.getText().toString().trim();

                    if (target.length() == 0) {
                        Toast.makeText(this, "目标不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (cmd.length() == 0) {
                        Toast.makeText(this, "签到指令不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!Config.validTime(time)) {
                        Toast.makeText(this, "时间格式应为 HH:mm，例如 08:00", Toast.LENGTH_SHORT).show();
                        return;
                    }

                    t.name = fName.getText().toString().trim();
                    t.target = target;
                    t.command = cmd;
                    t.time = Config.normalizeTime(time);
                    t.jitter = clamp(parse(fJitter.getText().toString(), 0), 0, 60);
                    t.retries = clamp(parse(fRetry.getText().toString(), 1), 0, 3);
                    t.account = accChoice[0];
                    t.enabled = enable.isChecked();

                    if (origin == null) {
                        items.add(t);
                    } else if (index >= 0 && index < items.size()) {
                        items.set(index, t);
                    }
                    persist();
                    renderList();
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private EditText field(LinearLayout parent, String hint, String value, int inputType) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextSize(12);
        label.setTextColor(cSub());
        label.setPadding(dp(2), dp(10), 0, dp(4));
        parent.addView(label);

        EditText e = new EditText(this);
        e.setText(value == null ? "" : value);
        e.setTextSize(15);
        e.setTextColor(cText());
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setPadding(dp(2), dp(4), dp(2), dp(6));
        parent.addView(e);
        return e;
    }

    // ────────────────────────────── 小组件 ──────────────────────────────

    private LinearLayout card() {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        ll.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard());
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), cStroke());
        ll.setBackground(bg);
        return ll;
    }

    private TextView action(String text, int color, View.OnClickListener l) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(14);
        v.setTextColor(color);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(dp(12), dp(6), dp(12), dp(6));
        v.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(withAlpha(color, 0.10f));
        bg.setCornerRadius(dp(10));
        v.setBackground(bg);
        v.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        v.setLayoutParams(lp);
        return v;
    }

    /** 顶部大按钮：primary 实心强调，否则描边弱化。 */
    private TextView bigBtn(String text, boolean primary, View.OnClickListener l) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(17);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextColor(primary ? Color.WHITE : cAccent());
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(15), 0, dp(15));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        if (primary) {
            bg.setColor(cAccent());
        } else {
            bg.setColor(withAlpha(cAccent(), 0.10f));
            bg.setStroke(dp(1), withAlpha(cAccent(), 0.55f));
        }
        v.setBackground(bg);
        v.setOnClickListener(l);
        return v;
    }

    private LinearLayout.LayoutParams gap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        return lp;
    }

    private LinearLayout.LayoutParams gapTop(int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(margin);
        return lp;
    }

    /**
     * 账号选择器。多账号客户端里每个号的会话和 access_hash 都是独立的：用 1 号去发 2 号才
     * 加过的群，要么 RPC 403，要么消息进了另一个号的聊天记录——所以这里必须显式选。
     *
     * @return 单元素数组，值即账号槽（-1 表示自动换号）
     */
    private int[] accountPicker(LinearLayout parent, int current) {
        TextView label = new TextView(this);
        label.setText("发送账号（多账号时选错的话，消息会进另一个号的会话）");
        label.setTextSize(12);
        label.setTextColor(cSub());
        label.setPadding(dp(2), dp(10), 0, dp(4));
        parent.addView(label);

        final int[] values = {-1, 0, 1, 2};
        final String[] names = {"自动", "账号 1", "账号 2", "账号 3"};
        final int[] choice = {current >= -1 && current <= 2 ? current : -1};
        final TextView[] chips = new TextView[values.length];

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < values.length; i++) {
            final int idx = i;
            TextView chip = new TextView(this);
            chip.setText(names[i]);
            chip.setTextSize(13);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(6), dp(8), dp(6), dp(8));
            chip.setOnClickListener(v -> {
                choice[0] = values[idx];
                paintChips(chips, values, choice[0]);
            });
            chips[i] = chip;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(6);
            row.addView(chip, lp);
        }
        parent.addView(row);
        paintChips(chips, values, choice[0]);
        return choice;
    }

    private void paintChips(TextView[] chips, int[] values, int selected) {
        for (int i = 0; i < chips.length; i++) {
            boolean on = values[i] == selected;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(on ? cAccent() : cCard());
            bg.setStroke(dp(1), on ? cAccent() : cStroke());
            chips[i].setBackground(bg);
            chips[i].setTextColor(on ? Color.WHITE : cText());
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int withAlpha(int color, float a) {
        return Color.argb((int) (255 * a), Color.red(color), Color.green(color), Color.blue(color));
    }

    private int parse(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ────────────────────────────── 颜色 ──────────────────────────────

    private int cBg() {
        return night ? 0xFF111417 : 0xFFF4F5F7;
    }

    private int cCard() {
        return night ? 0xFF1B1F24 : 0xFFFFFFFF;
    }

    private int cStroke() {
        return night ? 0xFF2A2F36 : 0xFFE4E7EB;
    }

    private int cText() {
        return night ? 0xFFE8EAED : 0xFF16181C;
    }

    private int cSub() {
        return night ? 0xFF9AA0A6 : 0xFF6B7280;
    }

    private int cAccent() {
        return night ? 0xFF4CAF50 : 0xFF2E7D32;
    }

    private int cDanger() {
        return night ? 0xFFEF9A9A : 0xFFC62828;
    }
}
