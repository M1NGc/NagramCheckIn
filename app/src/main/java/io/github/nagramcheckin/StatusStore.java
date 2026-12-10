package io.github.nagramcheckin;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 签到结果的落库。宿主通过广播把 at/ok/msg/src 推过来，这里合并进
 * {@link Config#STATUS_PREFS}，界面读同一份 prefs 就能显示状态标志。
 */
final class StatusStore {

    private static final int MAX_ENTRIES = 60;

    private StatusStore() {
    }

    static void put(Context ctx, String id, long at, boolean ok, String msg, String src) {
        if (id == null || id.length() == 0) return;
        SharedPreferences rp = ctx.getSharedPreferences(Config.STATUS_PREFS, Context.MODE_PRIVATE);
        JSONObject all;
        try {
            all = new JSONObject(rp.getString(Config.STATUS_KEY, "{}"));
        } catch (Throwable t) {
            all = new JSONObject();
        }
        try {
            JSONObject e = new JSONObject();
            e.put("at", at <= 0 ? System.currentTimeMillis() : at);
            e.put("ok", ok ? 1 : 0);
            e.put("msg", msg == null ? "" : msg);
            e.put("src", src == null ? "auto" : src);
            all.put(id, e);

            // 条目删了又加会留下旧记录，超过上限就从头丢弃
            if (all.length() > MAX_ENTRIES) {
                java.util.Iterator<String> it = all.keys();
                while (it.hasNext() && all.length() > MAX_ENTRIES) {
                    it.next();
                    it.remove();
                }
            }
        } catch (Throwable ignored) {
        }
        rp.edit().putString(Config.STATUS_KEY, all.toString()).apply();
    }
}
