package io.github.nagramcheckin;

import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 配置读写。同一份键值读写于两个位置：
 * - 模块 App 进程：普通 SharedPreferences（可写），由界面保存；
 * - 宿主（Nagram）进程：通过 libxposed API 102 的 remote preferences 只读读取。
 * 两边共用文件名 {@link #PREFS} 与同一套键，所以改动无需重启即可能生效。
 */
public final class Config {

    public static final String PREFS = "nci_config";
    public static final String K_ENABLED = "enabled";
    public static final String K_TARGETS = "targets";
    public static final String K_VERBOSE = "verbose";

    /** ConfProvider 的 authority（宿主侧也用它拼 content:// URI）。 */
    public static final String AUTHORITY = "io.github.nagramcheckin.conf";
    public static final String STATUS_PREFS = "nci_report";
    public static final String STATUS_KEY = "status";

    // ────────────────── 模块 App ↔ 宿主 的广播通道 ──────────────────
    //
    // 为什么不走 provider：宿主（Nagram）没声明 QUERY_ALL_PACKAGES，Android 11+ 的包可见性
    // 会让它查不到我们的 authority，直接抛 SecurityException。也不走 remote preferences：
    // 它读的是框架自己的存储，不是本 App 的 shared_prefs，拿到的永远是空。
    // 广播没有这两个限制，所以配置下发和手动触发都走这里。

    /** 模块 App → 宿主：推送整份配置（targets / enabled / token）。 */
    public static final String ACTION_CONFIG = "io.github.nagramcheckin.action.CONFIG";
    /** 模块 App → 宿主：请求立即签到。 */
    public static final String ACTION_MANUAL = "io.github.nagramcheckin.action.MANUAL";
    /** 宿主 → 模块 App：刚启动、手上没配置，索要一份。 */
    public static final String ACTION_REQUEST = "io.github.nagramcheckin.action.REQUEST";
    /** 宿主 → 模块 App：回传一次签到结果。 */
    public static final String ACTION_STATUS = "io.github.nagramcheckin.action.STATUS";
    /** 索要配置用的显式组件（显式不受包可见性影响）。 */
    public static final String RECEIVER_CLASS = "io.github.nagramcheckin.ConfReceiver";

    public static final String EX_TARGETS = "targets";
    public static final String EX_ENABLED = "enabled";
    public static final String EX_TOKEN = "token";
    public static final String EX_AT = "at";
    public static final String EX_FORCE = "force";
    public static final String EX_IDS = "ids";
    public static final String EX_ID = "id";
    public static final String EX_OK = "ok";
    public static final String EX_MSG = "msg";
    public static final String EX_SRC = "src";

    /** 防伪令牌：第一次下发时由宿主记住，之后对不上的一律忽略。 */
    public static final String K_TOKEN = "token";
    /** 宿主侧的配置缓存（广播收到的存这里，宿主进程重启也不丢）。 */
    public static final String CACHE_PREFS = "nci_cache";
    public static final String CACHE_TARGETS = "cache_targets";
    public static final String CACHE_ENABLED = "cache_enabled";
    public static final String CACHE_TOKEN = "cache_token";

    /** 手动请求超过这个时间就不再执行，避免昨天点的按钮今天开机时才发出去。 */
    public static final long MANUAL_TTL_MS = 5 * 60 * 1000L;

    /** 允许注入的宿主包名（Nagram 家族 + 官方客户端）。 */
    private static final String[] HOSTS = {
            "xyz.nextalone.nagram",
            "nu.gpu.nagram",
            "nu.gpu.nagramx",
            "nu.gpu.nagram.web",
            "fork.risin42.nagramx",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "com.exteraless.app"
    };

    private Config() {
    }

    public static boolean isHost(String pkg) {
        if (pkg == null) return false;
        for (String h : HOSTS) {
            if (h.equals(pkg)) return true;
        }
        return false;
    }

    public static boolean readEnabled(SharedPreferences sp) {
        try {
            return sp.getBoolean(K_ENABLED, true);
        } catch (Throwable t) {
            return true;
        }
    }

    public static List<Target> readTargets(SharedPreferences sp) {
        List<Target> out = new ArrayList<>();
        String raw = null;
        try {
            raw = sp.getString(K_TARGETS, "");
        } catch (Throwable ignored) {
        }
        return parse(raw);
    }

    /** 把 JSON 数组文本解析成条目列表，脏数据一律跳过。 */
    public static List<Target> parse(String raw) {
        List<Target> out = new ArrayList<>();
        if (raw == null || raw.trim().length() == 0) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Target t = Target.fromJson(o);
                if (t.id == null || t.id.length() == 0) t.id = "t" + i;
                out.add(t);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static String toJson(List<Target> list) {
        JSONArray arr = new JSONArray();
        for (Target t : list) {
            try {
                arr.put(t.toJson());
            } catch (Throwable ignored) {
            }
        }
        return arr.toString();
    }

    /**
     * remote preferences 在宿主进程里是只读快照，配置改动后需要 reload 才能看到。
     * libxposed 的实现在部分框架版本里带 reload()，有就调，没有就算了（重启宿主同样生效）。
     */
    public static void reload(SharedPreferences sp) {
        if (sp == null) return;
        try {
            Method m = sp.getClass().getMethod("reload");
            m.invoke(sp);
        } catch (Throwable ignored) {
        }
    }

    /** 校验 HH:mm。 */
    public static boolean validTime(String s) {
        if (s == null) return false;
        String v = s.trim();
        if (!v.matches("\\d{1,2}:\\d{2}")) return false;
        String[] p = v.split(":");
        try {
            int h = Integer.parseInt(p[0]);
            int m = Integer.parseInt(p[1]);
            return h >= 0 && h <= 23 && m >= 0 && m <= 59;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 归一化时间到 HH:mm。 */
    public static String normalizeTime(String s) {
        if (!validTime(s)) return "08:00";
        String[] p = s.trim().split(":");
        return String.format("%02d:%02d", Integer.parseInt(p[0]), Integer.parseInt(p[1]));
    }

    // ────────────────────────── 手动签到请求 ──────────────────────────

    /** 解析后的手动请求。 */
    public static final class Manual {
        public long at;
        public boolean force;
        public final List<String> ids = new ArrayList<>();

        /** 只让指定条目受益（ids 非空）；一键签到不带 ids，表示全部。 */
        public boolean targets(String id) {
            return ids.isEmpty() || ids.contains(id);
        }
    }

    /** 从广播 Intent 里解析手动请求；非法或过期返回 null。 */
    public static Manual manualFrom(Intent it) {
        if (it == null) return null;
        Manual m = new Manual();
        m.at = it.getLongExtra(EX_AT, 0L);
        m.force = it.getIntExtra(EX_FORCE, 0) != 0;
        String csv = it.getStringExtra(EX_IDS);
        if (csv != null && csv.length() > 0) {
            for (String s : csv.split(",")) {
                String v = s.trim();
                if (v.length() > 0) m.ids.add(v);
            }
        }
        if (m.at <= 0L) return null;
        if (System.currentTimeMillis() - m.at > MANUAL_TTL_MS) return null;
        return m;
    }
}
