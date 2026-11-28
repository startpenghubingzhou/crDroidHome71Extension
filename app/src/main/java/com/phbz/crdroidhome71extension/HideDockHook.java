package com.phbz.crdroidhome71extension;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
/** HideDockHook —— 从 HotseatCountHook 拆出的“隐藏 Dock”模块。
 * 栏折叠/展开（GONE + height0 + hotseatBarSizePx 归零 + reapplyUi）逐字搬自
 * HotseatCountHook.applyHideDock（orig 1306-1394）；图标搬迁复用 MoveDockIconHelper。
 */
public final class HideDockHook {

    private static final String TAG = "crdroidhome71extension/Dock";

    private static final Uri CONTENT_URI = ConfigProvider.CONTENT_URI;
    private static final String COL_HIDE_DOCK = ConfigProvider.COL_HIDE_DOCK;

    // 隐藏 Dock 时缓存 hotseat 原始占位高度，取消勾选时原样恢复（<=0 表示尚未缓存）
    private static volatile int sOrigHotseatBarSize = 0;   // DeviceProfile.hotseatBarSizePx 原值
    private static volatile int sOrigHotseatLpHeight = 0;  // Hotseat view LayoutParams.height 原值

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        // forceReload/重绑会重建 hotseat view、可见性复位为 VISIBLE → finishBindingItems 后重施
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.Launcher", lp.classLoader,
                    "finishBindingItems", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            MoveDockIconHelper.setLauncher(param.thisObject);
                            reapply(param.thisObject);
                        }
                    });
            Log.d(TAG, "hook finishBindingItems(I) ok");
        } catch (Throwable t) {
            Log.d(TAG, "hook finishBindingItems(I) failed: " + t.getMessage());
        }
        // 纯切换“隐藏”不触发 finishBindingItems，但 onResume 一定会走
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.Launcher", lp.classLoader,
                    "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            MoveDockIconHelper.setLauncher(param.thisObject);
                            reapply(param.thisObject);
                        }
                    });
            Log.d(TAG, "hook onResume ok");
        } catch (Throwable t) {
            Log.d(TAG, "hook onResume failed: " + t.getMessage());
        }
    }

    /** 与 observer 同源重施：隐藏→0，非隐藏→保存的 dock_count；先折叠/展开栏，再搬图标。 */
    static void reapply(Object launcher) {
        try {
            if (launcher == null) return;
            android.content.Context c = (android.content.Context)
                    XposedHelpers.callMethod(launcher, "getApplicationContext");
            if (c == null) return;
            boolean hide = isHidden(c);
            applyHideDock(launcher, hide);
            // 幂等：oldCount==target 时 changeDockCount 内部直接 return
            MoveDockIconHelper.changeDockCount(c, effectiveTargetCount(c));
        } catch (Throwable t) {
            Log.d(TAG, "reapply hide fail: " + t.getMessage());
        }
    }

    /** 单一真值源：隐藏→0（图标全搬走），否则→保存的 dock_count（不是最大值、不硬编码）。 */
    static int effectiveTargetCount(Context ctx) {
        if (isHidden(ctx)) return MoveDockIconHelper.MIN_COUNT;
        return MoveDockIconHelper.readSavedCount(ctx);
    }

    static boolean isHidden(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Cursor c = cr.query(CONTENT_URI, null, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int i = c.getColumnIndex(COL_HIDE_DOCK);
                        if (i >= 0) return c.getInt(i) == 1;
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "readHideDock failed: " + t.getMessage());
        }
        return false;
    }

    /**
     * 隐藏 Dock 的「栏折叠/展开」部分（纯视觉）。图标搬迁不在这里做——由调用方(observer onChange)
     * 隐藏时先 {@code changeDockCount(ctx, 0)} 复用本文件现成的搬迁逻辑把 dock 图标全搬到桌面
     * （collectOverflowHotseat + sMoveQueue + worker + moveItemInDatabase，-101→-100），再调本方法折叠栏；
     * 取消隐藏时 changeDockCount(ctx, 配置数量) 走放大方向恢复。
     *
     * 仅 setVisibility(GONE) 不够——workspace 可用高度在 layout 时仍减 DeviceProfile.hotseatBarSizePx
     * （DeviceProfile.smali:1461/1834/1898），底部会留等高空白。故三件事一起做：
     *   ① Hotseat view 设 GONE + LayoutParams.height=0（折叠 view 自身占位）
     *   ② DeviceProfile.hotseatBarSizePx 归零（public 字段，DeviceProfile.smali:84），
     *      让 workspace 可用区计算不再扣 dock 高度 → 底部空白被 workspace 吃掉
     *   ③ Launcher.reapplyUi()V 按当前 profile 重算 padding 并重排 hotseat
     * 符号核对：Launcher.getHotseat()[5187]/getDeviceProfile()/reapplyUi() 均 invoke-virtual 真身；
     * Hotseat extends CellLayout→ViewGroup→View（Hotseat.smali:3-4），setVisibility/setLayoutParams/
     * getLayoutParams 是 android.view 框架 API（非 Launcher3 符号）。原始高度缓存，取消勾选时原样恢复。
     */
    public static void applyHideDock(Object launcher, boolean hide) {
        // 弱引用失效时用强引用兜底（getLauncher 内含 sLauncherStrong）；仍为空才真是拿不到 Launcher
        if (launcher == null) launcher = MoveDockIconHelper.getLauncher();
        if (launcher == null) {
            Log.d(TAG, "applyHideDock skip: launcher null (hide=" + hide + ")");
            return;
        }
        try {
            Object hotseat = XposedHelpers.callMethod(launcher, "getHotseat");
            if (!(hotseat instanceof android.view.View)) {
                Log.d(TAG, "applyHideDock skip: getHotseat() not a View (hide=" + hide + ")");
                return;
            }
            final android.view.View hv = (android.view.View) hotseat;
            // 取当前 DeviceProfile（Launcher.getDeviceProfile 真身）
            Object dp = null;
            try { dp = XposedHelpers.callMethod(launcher, "getDeviceProfile"); } catch (Throwable ignored) {}

            if (hide) {
                // 首次隐藏时缓存原始高度，供恢复用（只在 >0 时缓存，避免把归零后的值当原始值）
                try {
                    android.view.ViewGroup.LayoutParams lp0 = hv.getLayoutParams();
                    if (lp0 != null && lp0.height > 0 && sOrigHotseatLpHeight <= 0) {
                        sOrigHotseatLpHeight = lp0.height;
                    }
                } catch (Throwable ignored) {}
                try {
                    if (dp != null) {
                        int cur = XposedHelpers.getIntField(dp, "hotseatBarSizePx");
                        if (cur > 0 && sOrigHotseatBarSize <= 0) sOrigHotseatBarSize = cur;
                    }
                } catch (Throwable ignored) {}
                // ① 折叠 view
                hv.setVisibility(android.view.View.GONE);
                try {
                    android.view.ViewGroup.LayoutParams lp = hv.getLayoutParams();
                    if (lp != null) { lp.height = 0; hv.setLayoutParams(lp); }
                } catch (Throwable ignored) {}
                // ② profile dock 高度归零
                try {
                    if (dp != null) XposedHelpers.setIntField(dp, "hotseatBarSizePx", 0);
                } catch (Throwable ignored) {}
            } else {
                // 恢复：先还原 profile 高度，再还原 view 高度，最后 VISIBLE
                try {
                    if (dp != null && sOrigHotseatBarSize > 0) {
                        XposedHelpers.setIntField(dp, "hotseatBarSizePx", sOrigHotseatBarSize);
                    }
                } catch (Throwable ignored) {}
                try {
                    android.view.ViewGroup.LayoutParams lp = hv.getLayoutParams();
                    if (lp != null && sOrigHotseatLpHeight > 0) {
                        lp.height = sOrigHotseatLpHeight; hv.setLayoutParams(lp);
                    }
                } catch (Throwable ignored) {}
                hv.setVisibility(android.view.View.VISIBLE);
            }
            // ③ 触发重排：按当前 profile 重算 workspace padding + hotseat 布局
            try {
                XposedHelpers.callMethod(launcher, "reapplyUi");
            } catch (Throwable t) {
                // 兜底：reapplyUi 不可用时直接请求 workspace 重排
                try {
                    Object ws = XposedHelpers.callMethod(launcher, "getWorkspace");
                    if (ws instanceof android.view.View) ((android.view.View) ws).requestLayout();
                } catch (Throwable ignored) {}
            }
            Log.d(TAG, "applyHideDock -> " + (hide ? "GONE" : "VISIBLE")
                    + " origBarSize=" + sOrigHotseatBarSize + " origLpHeight=" + sOrigHotseatLpHeight);
        } catch (Throwable t) {
            Log.d(TAG, "applyHideDock failed: " + t.getMessage());
        }
    }
}
