package io.github.nagramcheckin;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Process;
import android.content.pm.PackageManager;

/**
 * 模块 App 侧的配置出口 + 状态回收口（备用通道）。
 *
 * <p><b>注意</b>：这条通道对大部分宿主是<b>不可用</b>的。宿主（Nagram）没有声明
 * QUERY_ALL_PACKAGES，Android 11+ 的包可见性会让它查不到本 authority，直接抛
 * SecurityException。所以真正在用的是 {@link ConfReceiver} 的广播通道；
 * 这里留着是为了「宿主恰好可见本 App」（例如官方客户端声明了 QUERY_ALL_PACKAGES）的情况。</p>
 */
public class ConfProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    private boolean allowed() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == 0) return true;
        try {
            PackageManager pm = getContext().getPackageManager();
            String[] pkgs = pm.getPackagesForUid(uid);
            if (pkgs != null) {
                for (String p : pkgs) {
                    if (Config.isHost(p)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        if (!allowed()) return null;
        String path = uri.getLastPathSegment();
        SharedPreferences sp = getContext().getSharedPreferences(Config.PREFS, 0);

        if ("targets".equals(path)) {
            MatrixCursor c = new MatrixCursor(new String[]{"json", "enabled"});
            c.addRow(new Object[]{
                    sp.getString(Config.K_TARGETS, "[]"),
                    Config.readEnabled(sp) ? 1 : 0
            });
            return c;
        }
        if ("status".equals(path)) {
            SharedPreferences rp = getContext().getSharedPreferences(Config.STATUS_PREFS, 0);
            MatrixCursor c = new MatrixCursor(new String[]{"json"});
            c.addRow(new Object[]{rp.getString(Config.STATUS_KEY, "{}")});
            return c;
        }
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        if (!allowed()) return null;
        if (!"status".equals(uri.getLastPathSegment()) || values == null) return null;

        String id = values.getAsString("id");
        if (id == null) return null;
        Long at = values.getAsLong("at");
        StatusStore.put(getContext(), id,
                at == null ? System.currentTimeMillis() : at.longValue(),
                values.getAsInteger("ok") != null && values.getAsInteger("ok").intValue() != 0,
                values.getAsString("msg"),
                values.getAsString("src"));
        return Uri.withAppendedPath(uri, id);
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        if (!allowed()) return 0;
        if ("status".equals(uri.getLastPathSegment())) {
            getContext().getSharedPreferences(Config.STATUS_PREFS, 0)
                    .edit().remove(Config.STATUS_KEY).apply();
            return 1;
        }
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }
}
