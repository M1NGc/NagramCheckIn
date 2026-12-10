package io.github.nagramcheckin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * 模块 App 侧的广播入口，两条作用：
 *
 * <ul>
 *   <li>{@link Config#ACTION_REQUEST}：宿主刚启动、手上没配置，索要一份 → 回推配置；</li>
 *   <li>{@link Config#ACTION_STATUS}：宿主回传签到结果 → 存进 STATUS_PREFS 给界面显示。</li>
 * </ul>
 *
 * <p>宿主用显式组件（Intent#setComponent）发过来：Android 8 起自定义 action 的隐式广播不再
 * 投递给静态注册的接收器，显式广播既不受此限制，也不受包可见性限制。</p>
 */
public class ConfReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        SharedPreferences sp = context.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);

        if (Config.ACTION_REQUEST.equals(act)) {
            Push.config(context, sp);
            return;
        }

        if (Config.ACTION_STATUS.equals(act)) {
            // 只认自己发过令牌的宿主，别的 App 冒充写状态一律忽略
            String token = intent.getStringExtra(Config.EX_TOKEN);
            String mine = sp.getString(Config.K_TOKEN, "");
            if (mine != null && mine.length() > 0 && !mine.equals(token)) return;

            StatusStore.put(context,
                    intent.getStringExtra(Config.EX_ID),
                    intent.getLongExtra(Config.EX_AT, 0L),
                    intent.getIntExtra(Config.EX_OK, 0) != 0,
                    intent.getStringExtra(Config.EX_MSG),
                    intent.getStringExtra(Config.EX_SRC));
        }
    }
}
