package io.github.nagramcheckin;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一条「签到指令」配置：在哪个会话、发什么内容、每天几点发。
 * 只有用户手动添加的条目，模块不做任何自动学习。
 */
public final class Target {

    public String id = "";
    /** 备注名，可为空 */
    public String name = "";
    /** 会话标识：@username / t.me/xxx / -100xxxxxxxxxx */
    public String target = "";
    /** 要发送的签到指令，例如 /checkin */
    public String command = "";
    /** 每天发送时间，HH:mm */
    public String time = "08:00";
    /** 随机延迟分钟数（0~60），按条目+日期稳定计算，避免每天同一秒发 */
    public int jitter = 0;
    /** 失败重试次数（0~3） */
    public int retries = 1;
    /**
     * 账号槽：0 表示第一个账号；-1 表示「自动」——先试第一个已登录的号，
     * 发不进去就换另一个已登录的号（多账号客户端的号与号之间会话是不互通的）。
     */
    public int account = -1;
    public boolean enabled = true;

    public String label() {
        if (name != null && name.trim().length() > 0) return name.trim();
        String t = target == null ? "" : target.trim();
        return t.length() > 0 ? t : "未命名";
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("target", target);
        o.put("command", command);
        o.put("time", time);
        o.put("jitter", jitter);
        o.put("retries", retries);
        o.put("account", account);
        o.put("enabled", enabled);
        return o;
    }

    public static Target fromJson(JSONObject o) {
        Target t = new Target();
        t.id = o.optString("id", "");
        t.name = o.optString("name", "");
        t.target = o.optString("target", "");
        t.command = o.optString("command", "");
        t.time = o.optString("time", "08:00");
        t.jitter = o.optInt("jitter", 0);
        t.retries = o.optInt("retries", 1);
        t.account = o.optInt("account", -1);
        t.enabled = o.optBoolean("enabled", true);
        return t;
    }

    public Target copy() {
        try {
            return fromJson(toJson());
        } catch (JSONException e) {
            return new Target();
        }
    }
}
