package io.github.nagramcheckin;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.UUID;

/**
 * 模块 App 侧的广播发送。宿主没有包可见性、也读不到我们的 prefs，所以
 * 「配置下发」和「手动签到」都靠广播推过去。
 */
final class Push {

    private Push() {
    }

    /** 第一次下发时生成并记住令牌，宿主之后只认这个令牌，防止别的 App 冒充触发。 */
    static String ensureToken(SharedPreferences sp) {
        String t = sp.getString(Config.K_TOKEN, "");
        if (t == null || t.length() < 8) {
            t = UUID.randomUUID().toString();
            sp.edit().putString(Config.K_TOKEN, t).apply();
        }
        return t;
    }

    /** 推送整份配置。 */
    static void config(Context ctx, SharedPreferences sp) {
        try {
            Intent i = new Intent(Config.ACTION_CONFIG);
            i.putExtra(Config.EX_TARGETS, sp.getString(Config.K_TARGETS, "[]"));
            i.putExtra(Config.EX_ENABLED, Config.readEnabled(sp));
            i.putExtra(Config.EX_TOKEN, ensureToken(sp));
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 请求立即签到。顺手先推一遍配置——用户可能刚改完就点，宿主手上的旧配置会漏发或发错。
     *
     * @param ids 逗号分隔的条目 id；null/空表示全部
     */
    static void manual(Context ctx, SharedPreferences sp, String ids, boolean force) {
        try {
            config(ctx, sp);
            Intent i = new Intent(Config.ACTION_MANUAL);
            i.putExtra(Config.EX_AT, System.currentTimeMillis());
            i.putExtra(Config.EX_FORCE, force ? 1 : 0);
            if (ids != null && ids.length() > 0) i.putExtra(Config.EX_IDS, ids);
            i.putExtra(Config.EX_TOKEN, ensureToken(sp));
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }
}
