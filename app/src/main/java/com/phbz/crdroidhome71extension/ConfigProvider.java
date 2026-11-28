package com.phbz.crdroidhome71extension;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriMatcher;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.util.Log;

/**
 * 把桌面扩展配置以 ContentProvider 形式提供给 Launcher(untrusted_app) 读取。
 * 配置只存一份在插件自家 SharedPreferences（desktop_settings），不碰 Launcher 家目录。
 * exported=true 且不加 signature 权限（插件与 Launcher 签名不同，signature 权限永远授不出）。
 */
public class ConfigProvider extends ContentProvider {

    private static final String TAG = "ConfigProvider";

    public static final String PREFS_NAME = "desktop_settings";
    public static final String KEY_BLUR_ENABLED = "blur_enabled";
    public static final String KEY_BLUR_LEVEL = "blur_level";
    public static final String KEY_WALLPAPER_BLUR_ENABLED = "wallpaper_blur_enabled";
    public static final String KEY_INNER_BLUR_ENABLED = "inner_blur_enabled";
    public static final String KEY_INNER_BLUR_LEVEL = "inner_blur_level";
    public static final String KEY_DOCK_COUNT = "dock_count";
    public static final String KEY_HIDE_DOCK = "hide_dock";

    public static final String AUTHORITY = "com.phbz.crdroidhome71extension.blurconfig";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY + "/config");

    public static final String COL_ENABLED = "enabled";
    public static final String COL_LEVEL = "level";
    public static final String COL_WALLPAPER_ENABLED = "wallpaper_enabled";
    public static final String COL_INNER_ENABLED = "inner_enabled";
    public static final String COL_INNER_LEVEL = "inner_level";
    public static final String COL_DOCK_COUNT = "dock_count";
    public static final String COL_HIDE_DOCK = "hide_dock";

    public static final int DEFAULT_DOCK_COUNT = 5;

    private static final int MATCH_CONFIG = 1;
    private static final UriMatcher MATCHER = new UriMatcher(UriMatcher.NO_MATCH);

    static {
        MATCHER.addURI(AUTHORITY, "config", MATCH_CONFIG);
    }

    public static void notifyChanged(Context ctx) {
        try {
            if (ctx != null) {
                ctx.getContentResolver().notifyChange(CONTENT_URI, null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "notifyChanged fail", t);
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        if (MATCHER.match(uri) != MATCH_CONFIG) return null;
        Context ctx = getContext();
        if (ctx == null) return null;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean enabled = prefs.getBoolean(KEY_BLUR_ENABLED, false);
        int level = prefs.getInt(KEY_BLUR_LEVEL, 60);
        boolean wallpaperEnabled = prefs.getBoolean(KEY_WALLPAPER_BLUR_ENABLED, true);
        boolean innerEnabled = prefs.getBoolean(KEY_INNER_BLUR_ENABLED, false);
        int innerLevel = prefs.getInt(KEY_INNER_BLUR_LEVEL, 60);
        int dockCount = prefs.getInt(KEY_DOCK_COUNT, DEFAULT_DOCK_COUNT);
        boolean hideDock = prefs.getBoolean(KEY_HIDE_DOCK, false);

        MatrixCursor c = new MatrixCursor(new String[]{
                COL_ENABLED, COL_LEVEL, COL_WALLPAPER_ENABLED, COL_INNER_ENABLED,
                COL_INNER_LEVEL, COL_DOCK_COUNT, COL_HIDE_DOCK
        });
        c.addRow(new Object[]{
                enabled ? 1 : 0, level, wallpaperEnabled ? 1 : 0, innerEnabled ? 1 : 0,
                innerLevel, dockCount, hideDock ? 1 : 0
        });
        return c;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.com.phbz.crdroidhome71extension.config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
