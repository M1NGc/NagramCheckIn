package io.github.nagramcheckin;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import io.github.libxposed.api.XposedInterface;

/**
 * 宿主进程内的签到调度器。
 *
 * <p>配置和手动触发都从<b>广播</b>来：宿主（Nagram）没有 QUERY_ALL_PACKAGES，按包可见性
 * 根本查不到模块 App 的 provider；libxposed 的 remote preferences 读的又是框架自己的存储，
 * 不是模块 App 的 shared_prefs。两条老路都是死路，广播是唯一稳定的通道。</p>
 *
 * <ul>
 *   <li>模块 App 保存配置 → 推 {@link Config#ACTION_CONFIG}，这里存进宿主自己的 prefs，
 *       进程重启也不丢；</li>
 *   <li>点了「立即签到」→ 推 {@link Config#ACTION_MANUAL}，立刻执行，不等 20 秒心跳；</li>
 *   <li>宿主启动时手上没配置 → 发显式广播向模块 App 索要。</li>
 * </ul>
 */
final class Scheduler {

    private static final String TAG = "NagramCheckIn";
    private static final String STATE_PREFS = "nci_state";
    private static final long TICK_MS = 20000L;

    private final Context ctx;
    private final ClassLoader cl;
    private final XposedInterface xi;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences state;
    private final SharedPreferences cache;
    private final ExecutorService worker;

    private final Set<String> inflight = Collections.synchronizedSet(new HashSet<String>());
    private final Map<String, Long> retryAt = new ConcurrentHashMap<>();
    private final Map<String, String> lastToast = new HashMap<>();
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);

    private volatile List<Target> targets = new ArrayList<>();
    private volatile boolean globalEnabled = true;
    private volatile boolean busy = false;
    private volatile String trustedToken = "";
    private volatile Config.Manual pendingManual;
    private long lastManualAt = 0L;
    private boolean loaded = false;
    private boolean registered = false;

    Scheduler(Context ctx, ClassLoader cl, XposedInterface xi) {
        this.ctx = ctx;
        this.cl = cl;
        this.xi = xi;
        this.state = ctx.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
        this.cache = ctx.getSharedPreferences(Config.CACHE_PREFS, Context.MODE_PRIVATE);
        this.worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "nci-signer");
                t.setDaemon(true);
                return t;
            }
        });
    }

    void start() {
        trustedToken = cache.getString(Config.CACHE_TOKEN, "");
        String raw = cache.getString(Config.CACHE_TARGETS, "");
        if (raw != null && raw.length() > 0) {
            targets = Config.parse(raw);
            globalEnabled = cache.getBoolean(Config.CACHE_ENABLED, true);
            loaded = true;
            log("读回缓存配置：" + targets.size() + " 条，启用=" + globalEnabled);
        }
        listen();
        main.postDelayed(this::cycle, 15000L);
        if (targets.isEmpty()) requestConfig();
        log("调度器已启动，等待宿主初始化…");
    }

    // ────────────────────────────── 广播通道 ──────────────────────────────

    private void listen() {
        if (registered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Config.ACTION_CONFIG);
            f.addAction(Config.ACTION_MANUAL);
            ctx.registerReceiver(rx, f, Context.RECEIVER_EXPORTED);
            registered = true;
            log("广播接收器已就绪");
        } catch (Throwable t) {
            logErr("注册广播接收器失败，收不到配置和手动请求", t);
        }
    }

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            try {
                handle(intent);
            } catch (Throwable t) {
                logErr("处理广播失败", t);
            }
        }
    };

    private void handle(Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        if (!tokenOk(intent.getStringExtra(Config.EX_TOKEN))) {
            log("忽略未授权的广播：" + act);
            return;
        }
        if (Config.ACTION_CONFIG.equals(act)) {
            applyConfig(intent);
        } else if (Config.ACTION_MANUAL.equals(act)) {
            Config.Manual m = Config.manualFrom(intent);
            if (m == null) {
                log("手动签到请求无效或已过期");
                return;
            }
            pendingManual = m;
            log("收到手动签到请求，立即执行");
            runCycle();
        }
    }

    /** 第一次收到的令牌作为基准，之后对不上的一律拒绝。 */
    private boolean tokenOk(String tok) {
        if (tok == null || tok.length() < 8) return false;
        String known = trustedToken;
        if (known == null || known.length() == 0) {
            trustedToken = tok;
            cache.edit().putString(Config.CACHE_TOKEN, tok).apply();
            return true;
        }
        return known.equals(tok);
    }

    private void applyConfig(Intent intent) {
        String raw = intent.getStringExtra(Config.EX_TARGETS);
        if (raw == null) return;
        targets = Config.parse(raw);
        globalEnabled = intent.getBooleanExtra(Config.EX_ENABLED, true);
        cache.edit()
                .putString(Config.CACHE_TARGETS, raw)
                .putBoolean(Config.CACHE_ENABLED, globalEnabled)
                .apply();
        loaded = true;
        log("收到配置：" + targets.size() + " 条，启用=" + globalEnabled);
    }

    /** 手上没配置时向模块 App 索要一份（显式组件，不受包可见性限制）。 */
    private void requestConfig() {
        try {
            Intent i = new Intent(Config.ACTION_REQUEST);
            i.setComponent(new ComponentName("io.github.nagramcheckin", Config.RECEIVER_CLASS));
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(i);
            log("已向模块 App 索要配置");
        } catch (Throwable t) {
            logErr("索要配置失败", t);
        }
    }

    /** 结果回传给模块 App 显示（也走广播，provider 同样不可达）。 */
    private void sendStatus(String id, boolean ok, String msg, String src) {
        if (id == null) return;
        try {
            Intent i = new Intent(Config.ACTION_STATUS);
            i.setComponent(new ComponentName("io.github.nagramcheckin", Config.RECEIVER_CLASS));
            i.putExtra(Config.EX_ID, id);
            i.putExtra(Config.EX_OK, ok ? 1 : 0);
            i.putExtra(Config.EX_MSG, msg == null ? "" : msg);
            i.putExtra(Config.EX_AT, System.currentTimeMillis());
            i.putExtra(Config.EX_SRC, src == null ? "auto" : src);
            i.putExtra(Config.EX_TOKEN, trustedToken);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    // ────────────────────────────── 主循环 ──────────────────────────────

    private void cycle() {
        main.postDelayed(this::cycle, TICK_MS);
        runCycle();
    }

    private void runCycle() {
        if (busy) return;
        busy = true;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        try {
                            evaluate();
                        } catch (Throwable t) {
                            logErr("调度异常", t);
                        }
                    }
                });
            }
        });
    }

    private void evaluate() {
        // 手动请求优先：它是用户明确点的，不受定时窗口、今日已完成、总开关限制
        Config.Manual m = pendingManual;
        pendingManual = null;
        if (m != null) {
            handleManual(m);
            return;
        }
        if (!globalEnabled) return;

        String today = today();
        long now = System.currentTimeMillis();
        for (Target t : new ArrayList<>(targets)) {
            if (t == null || !t.enabled) continue;
            if (t.command == null || t.command.trim().length() == 0) continue;
            if (t.id == null || t.id.length() == 0) continue;
            if (today.equals(state.getString("done_" + t.id, ""))) continue;
            if (today.equals(state.getString("give_" + t.id, ""))) continue;

            Long ra = retryAt.get(t.id);
            if (ra != null && now < ra.longValue()) continue;
            if (inflight.contains(t.id)) continue;
            if (now < dueAt(t, today)) continue;

            fire(t, false);
        }
    }

    private void handleManual(Config.Manual m) {
        if (m.at <= lastManualAt) return;
        lastManualAt = m.at;

        String today = today();
        List<Target> plan = new ArrayList<>();
        int skipped = 0;
        for (Target t : new ArrayList<>(targets)) {
            if (t == null || t.id == null || t.id.length() == 0) continue;
            if (t.command == null || t.command.trim().length() == 0) continue;
            if (!m.targets(t.id)) continue;
            if (inflight.contains(t.id)) continue;
            if (!m.force) {
                if (!t.enabled) {
                    skipped++;
                    continue;
                }
                if (today.equals(state.getString("done_" + t.id, ""))) {
                    skipped++;
                    continue;
                }
            }
            plan.add(t);
        }

        if (plan.isEmpty()) {
            log("手动签到：没有可发送的条目（跳过 " + skipped + "）");
            toast(skipped > 0
                    ? "没有要发的：今天都已成功，或条目已停用"
                    : "没有要发的：还没配置启用的签到指令", "manual-none");
            return;
        }

        for (Target t : plan) {
            if (m.force) {
                state.edit()
                        .putString("done_" + t.id, "")
                        .putString("try_" + t.id, "")
                        .remove("give_" + t.id)
                        .apply();
            }
            retryAt.remove(t.id);
            log("手动签到：" + t.label() + " → " + t.command);
            fire(t, true);
        }
        toast("⚡ 手动签到已发出 " + plan.size() + " 条", "manual-fire");
    }

    private void fire(final Target t, final boolean manual) {
        inflight.add(t.id);
        if (!manual) log("开始签到：" + t.label() + " → " + t.command);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                final TgBridge.Result[] holder = new TgBridge.Result[1];
                try {
                    holder[0] = TgBridge.send(ctx, cl, state, t);
                } catch (Throwable e) {
                    TgBridge.Result bad = new TgBridge.Result();
                    bad.error = e.getClass().getSimpleName() + ": " + e.getMessage();
                    holder[0] = bad;
                }
                TgBridge.Result res = holder[0];
                if (res != null) {
                    sendStatus(t.id, res.ok, statusText(res), manual ? "manual" : "auto");
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        settle(t, holder[0], manual);
                    }
                });
            }
        });
    }

    /** 回传给界面的结果文案：账号槽 + 群里是否真查到了这条。 */
    private String statusText(TgBridge.Result r) {
        if (r == null) return "内部错误：无结果";
        if (!r.ok) {
            return r.floodWait > 0 ? "限流 " + r.floodWait + "s" : r.error;
        }
        StringBuilder sb = new StringBuilder("成功");
        if (r.account >= 0) sb.append("·账号").append(r.account + 1);
        sb.append(r.verified ? "·群内已确认" : "·群内没查到这条");
        if (r.note != null && r.note.length() > 0) sb.append("（").append(r.note).append("）");
        return sb.toString();
    }

    private void settle(Target t, TgBridge.Result r, boolean manual) {
        inflight.remove(t.id);
        String today = today();
        String prefix = manual ? "手动签到" : "签到";

        if (r == null) {
            r = new TgBridge.Result();
            r.error = "内部错误：无结果";
        }

        if (r.ok) {
            state.edit()
                    .putString("done_" + t.id, today)
                    .putString("try_" + t.id, "")
                    .remove("give_" + t.id)
                    .apply();
            if (r.account >= 0) {
                state.edit().putInt("used_" + t.id, r.account).apply();
            }
            String where = (r.account >= 0 ? "账号 " + (r.account + 1) : "")
                    + (r.note != null && r.note.length() > 0 ? "（" + r.note + "）" : "");
            log(prefix + "成功：" + t.label() + "（" + t.target + "）" + where
                    + "，群内核实=" + (r.verified ? "有这条" : "没查到"));
            if (!r.verified) {
                // RPC 说成功了，但会话最近几条里没有这条：可能进了别的号，也可能被群限制。
                log("注意：" + t.label() + " 的 To 已在服务器成功返回，但在会话记录里没查到内容「"
                        + t.command + "」，请到群里确认一下。");
            }
            toast((r.verified ? "✅ " : "⚠ ") + prefix + "成功：" + t.label()
                    + (r.note != null && r.note.length() > 0 ? "（" + r.note + "）" : ""), t.id);
            return;
        }

        if (r.floodWait > 0) {
            retryAt.put(t.id, Long.valueOf(System.currentTimeMillis() + (r.floodWait + 5) * 1000L));
            log("FLOOD_WAIT " + r.floodWait + "s，稍后自动重试：" + t.label());
            toast("⏳ Telegram 限流 " + r.floodWait + " 秒：" + t.label(), t.id);
            return;
        }

        int attempts = bumpAttempts(t.id, today);
        log(prefix + "失败（今日第 " + attempts + " 次）：" + t.label() + "：" + r.error);
        if (attempts <= t.retries) {
            retryAt.put(t.id, Long.valueOf(System.currentTimeMillis() + 90000L * attempts));
            toast("⚠ " + prefix + "失败，稍后重试：" + t.label() + "（" + r.error + "）", t.id);
        } else {
            // 今天不再试了：不加这个标记会每 20 秒重来一次，一直刷同一个错误
            state.edit().putString("give_" + t.id, today).apply();
            toast("❌ " + prefix + "失败：" + t.label() + "：" + r.error, t.id);
        }
    }

    // ────────────────────────────── 时间与状态 ──────────────────────────────

    private String today() {
        return dayFmt.format(new Date());
    }

    /** 今天的计划发送时刻：HH:mm + 按「条目+日期」稳定计算的随机偏移。 */
    private long dueAt(Target t, String today) {
        int h = 8;
        int m = 0;
        try {
            String[] p = Config.normalizeTime(t.time).split(":");
            h = Integer.parseInt(p[0]);
            m = Integer.parseInt(p[1]);
        } catch (Throwable ignored) {
        }
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, h);
        c.set(Calendar.MINUTE, m);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long base = c.getTimeInMillis();

        int spread = Math.max(0, Math.min(180, t.jitter));
        if (spread > 0) {
            int off = Math.abs((String.valueOf(t.id) + today).hashCode()) % (spread + 1);
            base += off * 60000L;
        }
        return base;
    }

    private int bumpAttempts(String id, String today) {
        String key = "try_" + id;
        String v = state.getString(key, "");
        int n = 0;
        String prefix = today + "#";
        if (v != null && v.startsWith(prefix)) {
            try {
                n = Integer.parseInt(v.substring(prefix.length()));
            } catch (Throwable ignored) {
            }
        }
        n++;
        state.edit().putString(key, prefix + n).apply();
        return n;
    }

    private void toast(String msg, String id) {
        if (msg == null) return;
        long now = System.currentTimeMillis();
        String prev = lastToast.get(id);
        if (prev != null) {
            int sep = prev.indexOf('\u0000');
            if (sep > 0) {
                String text = prev.substring(sep + 1);
                try {
                    long ts = Long.parseLong(prev.substring(0, sep));
                    if (text.equals(msg) && now - ts < 60000L) return;
                } catch (Throwable ignored) {
                }
            }
        }
        lastToast.put(id, now + "\u0000" + msg);
        try {
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ────────────────────────────── 日志 ──────────────────────────────

    private void log(String s) {
        try {
            xi.log(Log.INFO, TAG, s);
        } catch (Throwable ignored) {
        }
    }

    private void logErr(String s, Throwable t) {
        try {
            xi.log(Log.ERROR, TAG, s, t);
        } catch (Throwable ignored) {
        }
    }
}
