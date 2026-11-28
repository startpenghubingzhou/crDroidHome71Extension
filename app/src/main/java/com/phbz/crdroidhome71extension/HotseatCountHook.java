package com.phbz.crdroidhome71extension;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.ref.WeakReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
/** HotseatCountHook —— 拆分为入口层：initGrid 覆盖 numHotseatIcons + 注册配置观察者。
 * 搬迁：MoveDockIconHelper；隐藏：HideDockHook。
 */
public final class HotseatCountHook {

    private static final String TAG = "crdroidhome71extension/Dock";

    private static final Uri CONTENT_URI = ConfigProvider.CONTENT_URI;
    private static final String COL_DOCK_COUNT = ConfigProvider.COL_DOCK_COUNT;

    private static volatile boolean sObserverRegistered = false;

    public static void install(final XC_LoadPackage.LoadPackageParam lp) {
        MoveDockIconHelper.install(lp);   // 迁移闸 + 碰撞兜底，须先于搬迁
        HideDockHook.install(lp);         // finishBindingItems/onResume 重施隐藏态
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.InvariantDeviceProfile", lp.classLoader,
                    "initGrid", Context.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            MoveDockIconHelper.sIdpRef =
                                    new WeakReference<Object>(param.thisObject);
                            applyCountToIdp(param.thisObject);
                            registerObserver(param.thisObject);
                        }
                    });
            Log.d(TAG, "hook initGrid ok");
        } catch (Throwable t) {
            Log.d(TAG, "hook initGrid failed: " + t.getMessage());
        }
    }

    private static void applyCountToIdp(Object idp) {
        try {
            Context ctx = (Context) XposedHelpers.getObjectField(idp, "mContext");
            if (ctx == null) return;
            // 单一真值源：隐藏→0，否则→保存的 dock_count。与 observer 完全一致。
            // 隐藏态下即便 IDP 被重建(initGrid 重跑)也把 numHotseatIcons 写 0，
            // 否则会按保存值把 dock 撑回空槽，与“隐藏 Dock”对冲。
            int count = HideDockHook.effectiveTargetCount(ctx);
            XposedHelpers.setIntField(idp, "numHotseatIcons", count);
            Log.d(TAG, "numHotseatIcons overridden -> " + count);
        } catch (Throwable t) {
            Log.d(TAG, "applyCountToIdp failed: " + t.getMessage());
        }
    }

    private static void registerObserver(Object idp) {
        if (sObserverRegistered) return;
        try {
            Context ctx = (Context) XposedHelpers.getObjectField(idp, "mContext");
            if (ctx == null) return;
            final Context appCtx = ctx.getApplicationContext();
            if (appCtx == null) return;
            ContentResolver cr = appCtx.getContentResolver();
            Handler h = new Handler(Looper.getMainLooper());
            cr.registerContentObserver(CONTENT_URI, false, new ContentObserver(h) {
                @Override
                public void onChange(boolean selfChange) {
                    // 隐藏 Dock = 先把 dock 里所有图标搬到桌面（复用 changeDockCount 的搬迁逻辑：
                    // collectOverflowHotseat + sMoveQueue + worker + moveItemInDatabase，-101→-100），
                    // 再折叠 dock 栏。隐藏时有效数量按 0 走，让 changeDockCount 把全部 dock 图标搬走；
                    // 不能再用 readCount（配置值，如 5），否则会把 dock 又撑回去、与隐藏对冲。
                    boolean hide = HideDockHook.isHidden(appCtx);
                    Object launcher = MoveDockIconHelper.getLauncher();
                    Log.d(TAG, "observer onChange, hide=" + hide
                            + " launcherRef=" + (launcher != null));
                    // 有效数量只认单一真值源 resolveTargetCount：隐藏→0（全搬走），
                    // 非隐藏→保存的 dock_count（不是最大值、不硬编码 5）。增减/隐藏/恢复三路同源。
                    // 注意：这里绝不写 dock_count pref，隐藏不改变用户期望数量。
                    int v = HideDockHook.effectiveTargetCount(appCtx);
                    Log.d(TAG, "observer onChange, hide=" + hide + " target=" + v
                            + " (savedDockCount=" + MoveDockIconHelper.readSavedCount(appCtx) + ")");
                    // 折叠/展开 dock 栏（纯视觉：GONE + height0 + hotseatBarSizePx 归零 + reapplyUi）
                    HideDockHook.applyHideDock(launcher, hide);
                    MoveDockIconHelper.changeDockCount(appCtx, v);
                }
            });
            sObserverRegistered = true;
            Log.d(TAG, "observer registered");
        } catch (Throwable t) {
            Log.d(TAG, "registerObserver failed: " + t.getMessage());
        }
    }
}
