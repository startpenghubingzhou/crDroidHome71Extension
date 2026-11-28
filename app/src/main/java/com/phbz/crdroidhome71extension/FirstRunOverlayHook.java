package com.phbz.crdroidhome71extension;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 首装启动遮罩：等桌面 view 绑出后，对桌面每个图标/文件夹/小组件 view 直接调用
 * Launcher.removeItem(view, info, true) —— 即“长按 -> 移除”按钮走的同一句，
 * 文件夹自动命中 FolderInfo 分支整夹删除（含 Play/Chrome），完成后触发铺桌并撤遮罩。
 */
public final class FirstRunOverlayHook {

    private static final String TAG = "crdroidhome71extension/FirstRunOverlay";
    private static final int CONTAINER_HOTSEAT = -101;

    private static volatile boolean sInstalled = false;
    private static volatile boolean sBound = false;
    private static volatile boolean sAllAppsReady = false;
    private static volatile boolean sRan = false;
    private static volatile boolean sReloadRequested = false;
    private static volatile View sOverlay = null;

    private static final Object sLock = new Object();

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        XposedBridge.log(TAG + ": install enter, process=" + lp.processName);
        if (sInstalled) return;
        sInstalled = true;
        try {
            hookLauncher(lp);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": install hookLauncher err: " + t);
        }
    }

    private static void hookLauncher(XC_LoadPackage.LoadPackageParam lp) {
        // 首屏 view 绑完。真实签名 finishFirstPageBind(ViewOnDrawExecutor)V（Launcher.smali:4926），
        // 用 hookAllMethods 按方法名匹配所有重载，避免 #exact 签名不匹配导致 NoSuchMethodError。
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("com.android.launcher3.Launcher", lp.classLoader),
                    "finishFirstPageBind",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            sBound = true;
                            XposedBridge.log(TAG + ": hook finishFirstPageBind ok");
                            maybeRun(param.thisObject);
                        }
                    });
            XposedBridge.log(TAG + ": hook finishFirstPageBind registered");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook finishFirstPageBind FAIL: " + t);
        }
        // onResume 兜底
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.Launcher", lp.classLoader,
                    "onResume",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            sBound = true;
                            XposedBridge.log(TAG + ": hook onResume ok");
                            maybeRun(param.thisObject);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook onResume FAIL: " + t);
        }
        // allApps 到齐。真实签名 bindAllApplications(AppInfo[], int)V（Launcher.smali:3082），
        // 与 WorkspaceFiller 已验证写法一致，用 hookAllMethods 按方法名匹配，不指定参数类型。
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("com.android.launcher3.Launcher", lp.classLoader),
                    "bindAllApplications",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            sAllAppsReady = true;
                            XposedBridge.log(TAG + ": hook bindAllApplications ok");
                            maybeRun(param.thisObject);
                        }
                    });
            XposedBridge.log(TAG + ": hook bindAllApplications registered");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook bindAllApplications FAIL: " + t);
        }
        // 重绑完成信号：finishBindingItems(I)V（Launcher.smali:4824 public）。
        // forceReload 触发 LoaderTask 重载后，桌面重新 bind 完会调它 —— 此刻图标已着屏，才撤遮罩。
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("com.android.launcher3.Launcher", lp.classLoader),
                    "finishBindingItems",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (!sReloadRequested) return;
                            sReloadRequested = false;
                            XposedBridge.log(TAG + ": finishBindingItems after reload -> hide overlay");
                            hideOverlay((Activity) param.thisObject, sOverlay, "reload done");
                        }
                    });
            XposedBridge.log(TAG + ": hook finishBindingItems registered");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook finishBindingItems FAIL: " + t);
        }
    }

    private static void maybeRun(Object launcher) {
        if (launcher == null) return;
        if (!WorkspaceFillerHook.isFirstRunPending()) return;
        synchronized (sLock) {
            if (sRan) return;
            if (!sBound || !sAllAppsReady) return;
            sRan = true;
        }
        XposedBridge.log(TAG + ": first-run sequence START (bound=true)");
        final Activity act = (Activity) launcher;
        // 遮罩同步先挂，压住整个移除+铺桌
        final View overlay = showOverlaySync(act);
        sOverlay = overlay;
        XposedBridge.log(TAG + ": overlay shown");
        // 等桌面 view 真绑出来，再走移除按钮逻辑
        removeWhenReady(act, overlay, 0);
    }

    // 带上限重试：等桌面绑出图标 view 后再移除，根治“只删到首屏 1 个 / 0 个”
    private static void removeWhenReady(final Activity act, final View overlay, final int attempt) {
        int icons = countDesktopIcons(act);
        if (icons == 0 && attempt < 30) {
            XposedBridge.log(TAG + ": removeWhenReady attempt=" + attempt + " icons=0, retry");
            act.getWindow().getDecorView().postDelayed(new Runnable() {
                @Override public void run() { removeWhenReady(act, overlay, attempt + 1); }
            }, 150);
            return;
        }
        XposedBridge.log(TAG + ": removeWhenReady attempt=" + attempt + " icons=" + icons + " -> remove");
        int removed = removeDesktopItemsViaRemoveItem(act);
        XposedBridge.log(TAG + ": removed " + removed + " desktop item(s) via Launcher.removeItem");
        finishFill(act, overlay);
    }

    // 统计桌面（非 dock）图标 view 数
    private static int countDesktopIcons(Activity act) {
        try {
            Object workspace = XposedHelpers.callMethod(act, "getWorkspace");
            if (!(workspace instanceof ViewGroup)) return 0;
            final int[] cnt = {0};
            collectItemViews((ViewGroup) workspace, cnt, null, 0);
            return cnt[0];
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": countDesktopIcons err: " + t);
            return 0;
        }
    }

    // 递归遍历桌面 view，对每个非 dock 项调用 Launcher.removeItem(view, info, true)
    private static int removeDesktopItemsViaRemoveItem(Activity act) {
        final int[] removed = {0};
        try {
            Object workspace = XposedHelpers.callMethod(act, "getWorkspace");
            if (!(workspace instanceof ViewGroup)) return 0;
            removeItemViewsRecursive(act, (ViewGroup) workspace, removed, 0);
            // 收尾：合并空屏
            try {
                Object ws = XposedHelpers.callMethod(act, "getWorkspace");
                XposedHelpers.callMethod(ws, "stripEmptyScreens");
            } catch (Throwable ignore) {}
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": removeDesktopItemsViaRemoveItem err: " + t);
        }
        return removed[0];
    }

    // 收集用（只计数）
    private static void collectItemViews(ViewGroup group, int[] cnt, Object ignore, int depth) {
        if (depth > 12) return;
        int n = group.getChildCount();
        for (int i = 0; i < n; i++) {
            View child = group.getChildAt(i);
            Object tag = child.getTag();
            if (isItemInfo(tag) && containerOf(tag) != CONTAINER_HOTSEAT) {
                cnt[0]++;
            }
            if (child instanceof ViewGroup) {
                collectItemViews((ViewGroup) child, cnt, ignore, depth + 1);
            }
        }
    }

    // 移除用：先收齐再逐个 removeItem，避免遍历中改结构
    private static void removeItemViewsRecursive(final Activity act, ViewGroup group, final int[] removed, int depth) {
        if (depth > 12) return;
        final java.util.List<View> targets = new java.util.ArrayList<View>();
        gatherTargets(group, targets, depth);
        for (View v : targets) {
            Object info = v.getTag();
            try {
                Boolean ok = (Boolean) XposedHelpers.callMethod(act, "removeItem", v, info, true);
                if (ok != null && ok) removed[0]++;
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": removeItem one err id=" + idOf(info) + " : " + t);
            }
        }
    }

    private static void gatherTargets(ViewGroup group, java.util.List<View> out, int depth) {
        if (depth > 12) return;
        int n = group.getChildCount();
        for (int i = 0; i < n; i++) {
            View child = group.getChildAt(i);
            Object tag = child.getTag();
            if (isItemInfo(tag) && containerOf(tag) != CONTAINER_HOTSEAT) {
                out.add(child);
            } else if (child instanceof ViewGroup) {
                gatherTargets((ViewGroup) child, out, depth + 1);
            }
        }
    }

    private static boolean isItemInfo(Object o) {
        if (o == null) return false;
        try {
            Class<?> c = XposedHelpers.findClass("com.android.launcher3.model.data.ItemInfo", o.getClass().getClassLoader());
            return c.isInstance(o);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int containerOf(Object info) {
        try { return XposedHelpers.getIntField(info, "container"); } catch (Throwable t) { return Integer.MIN_VALUE; }
    }

    private static int idOf(Object info) {
        try { return XposedHelpers.getIntField(info, "id"); } catch (Throwable t) { return -999; }
    }

    private static void hideOverlay(final Activity act, final View overlay, String reason) {
        XposedBridge.log(TAG + ": hideOverlay requested (" + reason + "), posting to UI");
        try {
            act.getWindow().getDecorView().post(new Runnable() {
                @Override public void run() {
                    try {
                        if (overlay != null && overlay.getParent() != null) {
                            ViewGroup dr = getDragLayer(act);
                            if (dr != null) dr.removeView(overlay);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": hide overlay err: " + t);
                    }
                    XposedBridge.log(TAG + ": overlay hidden");
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hideOverlay post err: " + t);
        }
    }

    // 落库已由 WorkspaceFiller 的 AddWorkspaceItemsTask(src=OURS) 完成（日志 landed=19 onScreen0=19 为证），
    // 但 add 任务跑完后桌面 view 不会自动重新 bind —— 图标不着屏，遮罩一撤就是空桌，
    // 直到强停/重启触发 LoaderTask 重载才显示。这里主动调 LauncherModel.forceReload()V
    // （LauncherModel.smali:13 public，注释第26行明确“改完DB可forceReload让桌面刷新”），
    // 与强停重启走的 startLoader 同一条路，让 19 个图标不重启即上桌。
    private static void triggerForceReload(Activity act) {
        try {
            Object appState = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("com.android.launcher3.LauncherAppState", act.getClassLoader()),
                    "getInstance", act);
            Object model = XposedHelpers.callMethod(appState, "getModel");
            XposedHelpers.callMethod(model, "forceReload");
            XposedBridge.log(TAG + ": forceReload triggered");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": forceReload FAIL: " + t);
        }
    }

    private static void finishFill(final Activity act, final View overlay) {
        // 关键：铺桌前置条件是 allApps 就绪。首装序列由 bindAllApplications 触发的那一刻，
        // WorkspaceFiller 的 sAllAppsReady 可能还没置真 —— 直接调 runAddFill 会被
        // “apps not ready, abort fill” 打回并立刻回调 onDone，遮罩秒撤、桌面清空后没人铺 → 不重排。
        // 所以这里改成等 apps 就绪再铺，遮罩期间保持不撤。
        fillWhenReady(act, overlay, 0);
    }

    // 带上限重试：每轮主动调 markAllAppsReady 从当前模型抓 apps（自给自足），
    // 抓到非空 apps 再 runAddFill。不再被动轮询 isAllAppsReady()——那个标志只由
    // WorkspaceFiller 自己的 bindAllApplications 回调置位，真机上该回调常不命中，
    // 导致永远 false、清空后不重排。这里在 overlay 的 bindAllApplications（apps 已就绪）
    // 之后调用，markAllAppsReady 应立即成功。
    private static void fillWhenReady(final Activity act, final View overlay, final int attempt) {
        boolean ready;
        try { ready = WorkspaceFillerHook.markAllAppsReady(act); } catch (Throwable t) { ready = false; }
        if (!ready && attempt < 40) {
            XposedBridge.log(TAG + ": fillWhenReady attempt=" + attempt + " apps not ready, retry");
            act.getWindow().getDecorView().postDelayed(new Runnable() {
                @Override public void run() { fillWhenReady(act, overlay, attempt + 1); }
            }, 150);
            return;
        }
        XposedBridge.log(TAG + ": fillWhenReady attempt=" + attempt + " appsReady=" + ready
                + " -> runAddFill");
        try {
            // onDone 由 runAddFill 在铺桌真正入队（add 落库）后回调。
            // 这里不直接撤遮罩——落库了但 view 没 bind，撤了是空桌。
            // 先 forceReload 触发重绑，等 finishBindingItems 命中（=重绑完成）再撤。
            WorkspaceFillerHook.runAddFill(act, new Runnable() {
                @Override public void run() {
                    XposedBridge.log(TAG + ": add-fill callback fired -> forceReload");
                    sReloadRequested = true;
                    triggerForceReload(act);
                    // 兜底：forceReload 后 finishBindingItems 若迟迟不命中，也给遮罩一个撤出口
                    act.getWindow().getDecorView().postDelayed(new Runnable() {
                        @Override public void run() {
                            if (sReloadRequested) {
                                sReloadRequested = false;
                                hideOverlay(act, overlay, "reload fallback");
                            }
                        }
                    }, 2500);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": runAddFill err: " + t);
            hideOverlay(act, overlay, "runAddFill err");
        }
        // 兜底：极端情况下 onDone 未触发，遮罩也不会永久黑屏
        act.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (overlay != null && overlay.getParent() != null) {
                        ViewGroup dr = getDragLayer(act);
                        if (dr != null) dr.removeView(overlay);
                        XposedBridge.log(TAG + ": overlay hidden by fallback (still attached)");
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": fallback hide err: " + t);
                }
            }
        }, 4000);
    }

    private static ViewGroup getDragLayer(Activity act) {
        try {
            Object dr = XposedHelpers.callMethod(act, "getDragLayer");
            if (dr instanceof ViewGroup) return (ViewGroup) dr;
        } catch (Throwable ignore) {}
        try {
            View v = act.getWindow().getDecorView().findViewById(android.R.id.content);
            if (v instanceof ViewGroup) return (ViewGroup) v;
        } catch (Throwable ignore) {}
        return null;
    }

    private static View showOverlaySync(Activity act) {
        ViewGroup dragLayer = getDragLayer(act);
        FrameLayout overlay = new FrameLayout(act);
        overlay.setBackgroundColor(0xFF000000);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setFilterTouchesWhenObscured(true);
        ProgressBar pb = new ProgressBar(act);
        FrameLayout.LayoutParams pblp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        pblp.gravity = android.view.Gravity.CENTER;
        pb.setIndeterminate(true);
        overlay.addView(pb, pblp);
        android.widget.TextView tv = new android.widget.TextView(act);
        tv.setText("crDroid71Extension正在启动...");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(16f);
        FrameLayout.LayoutParams tvlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tvlp.gravity = android.view.Gravity.CENTER;
        tvlp.topMargin = dp(act, 48);
        overlay.addView(tv, tvlp);
        if (dragLayer != null) {
            dragLayer.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return overlay;
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
