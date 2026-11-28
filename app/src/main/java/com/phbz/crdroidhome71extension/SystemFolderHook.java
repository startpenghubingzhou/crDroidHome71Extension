package com.phbz.crdroidhome71extension;

import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * system 文件夹功能，独立于 WorkspaceFillerHook。
 *
 * 时序：
 * 1. bindAllApplications.before  → 保存 Launcher 实例；标记首次铺桌候选
 * 2. AddWorkspaceItemsTask.execute.before
 *    → 从 mItemList 移除系统应用
 *    → 同步创建 system folder（写 DB + addItem 入内存）
 *    → 同步写入每个系统应用子项（写 DB + folderInfo.add + addItem）
 *    → post UI 线程创建 FolderIcon 并放到 (0,0)
 * 3. execute 主体继续，只铺非系统应用，从 (1,0) 开始
 *
 * 修复记录：
 * - 旧版用 appState.getContext() 反查 Launcher.getLauncher(ctx)，
 *   Application context 找不到 BaseActivity，抛
 *   "Cannot find BaseActivity in parent tree"。
 * - 现改为在 bindAllApplications.before 保存 p.thisObject 作为 sLauncher。
 */
public class SystemFolderHook {

    private static final String TAG = MainHook.TAG + "/SystemFolder";

    private static final String INITIALIZED =
            "/data/data/com.android.launcher3/files/crDroidHome71Extension_db/initialized";

    private static final int CONTAINER_DESKTOP = -100;

    private static volatile Object sLauncher;
    private static volatile boolean sFirstLaunchCandidate = false;
    private static volatile boolean sSystemFolderCreated = false;

    /** 供 WorkspaceFillerHook 首装“遮罩+重排”流程在 runAddFill 铺桌后重建 system 文件夹。
     *  复用本类已验证的 isSystemApp / createSystemFolder / postCreateFolderIcon，不新增外部符号。 */
    public static void rebuildSystemFolder(Object appState, Object model,
                                           java.util.List<?> apps, ClassLoader cl,
                                           Object launcher,
                                           java.util.Set<String> hotseatPkgs) {
        try {
            if (apps == null || apps.isEmpty()) { XposedBridge.log(TAG + ": rebuild empty apps"); return; }
            if (appState == null || model == null) { XposedBridge.log(TAG + ": rebuild null arg"); return; }
            Context appCtx;
            try { appCtx = (Context) XposedHelpers.callMethod(appState, "getContext"); }
            catch (Throwable t) { appCtx = null; }
            if (appCtx == null) { XposedBridge.log(TAG + ": rebuild appCtx null"); return; }
            PackageManager pm = appCtx.getPackageManager();
            java.util.List<Object> systemApps = new ArrayList<>();
            int skippedDock = 0;
            for (Object app : apps) {
                if (!isSystemApp(pm, app)) continue;
                // 跳过 dock(hotseat) 里的系统应用：chrome/dialer/messaging 等已在 dock，
                // 不能再塞进 system 文件夹造成 dock 一份、文件夹里又一份的重复。
                String pkg = pkgOf(app);
                if (pkg != null && hotseatPkgs != null && hotseatPkgs.contains(pkg)) {
                    skippedDock++;
                    continue;
                }
                systemApps.add(app);
            }
            XposedBridge.log(TAG + ": rebuild skip dock system apps=" + skippedDock);
            if (systemApps.isEmpty()) { XposedBridge.log(TAG + ": rebuild no system apps"); return; }
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            if (launcher != null) sLauncher = launcher;   // postCreateFolderIcon 依赖
            Object folderInfo = createSystemFolder(appCtx, bgDataModel, systemApps, cl);
            if (folderInfo == null) { XposedBridge.log(TAG + ": rebuild createSystemFolder failed"); return; }
            sSystemFolderCreated = true;
            sFirstLaunchCandidate = false;
            postCreateFolderIcon(folderInfo, cl);
            XposedBridge.log(TAG + ": rebuild system folder done, apps=" + systemApps.size());
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": rebuildSystemFolder error " + t);
        }
    }

    /** 供 WorkspaceFillerHook 判定某 app 是否系统应用（复用私有 isSystemApp，口径一致）。 */
    public static boolean isSystemAppPkg(Object appState, Object app) {
        try {
            if (appState == null || app == null) return false;
            Context appCtx = (Context) XposedHelpers.callMethod(appState, "getContext");
            if (appCtx == null) return false;
            return isSystemApp(appCtx.getPackageManager(), app);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        if (lp.processName != null && !MainHook.PKG.equals(lp.processName)) return;

        // Hook 1: bindAllApplications.before 保存 Launcher + 标记首次铺桌候选
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass(
                            "com.android.launcher3.Launcher", lp.classLoader),
                    "bindAllApplications",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            sLauncher = p.thisObject;
                            sFirstLaunchCandidate = !new File(INITIALIZED).exists();
                        }
                    });
            XposedBridge.log(TAG + ": hook bindAllApplications marker ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook bindAllApplications marker fail " + t);
        }

        // Hook 2: AddWorkspaceItemsTask.execute.before 拦截系统应用
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.model.AddWorkspaceItemsTask",
                    lp.classLoader, "execute",
                    "com.android.launcher3.LauncherAppState",
                    "com.android.launcher3.model.BgDataModel",
                    "com.android.launcher3.model.AllAppsList",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            if (!sFirstLaunchCandidate) return;
                            if (sSystemFolderCreated) return;
                            try {
                                interceptSystemApps(p);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": intercept error " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook AddWorkspaceItemsTask.execute ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook AddWorkspaceItemsTask.execute fail " + t);
        }
    }

    private static void interceptSystemApps(XC_MethodHook.MethodHookParam p) {
        Object task = p.thisObject;
        Object appState = p.args[0];
        Object bgDataModel = p.args[1];

        Context appCtx = (Context) XposedHelpers.callMethod(appState, "getContext");
        if (appCtx == null) {
            XposedBridge.log(TAG + ": appCtx null");
            return;
        }
        ClassLoader cl = appCtx.getClassLoader();
        PackageManager pm = appCtx.getPackageManager();

        List<?> itemList = (List<?>) XposedHelpers.getObjectField(task, "mItemList");
        if (itemList == null || itemList.isEmpty()) {
            XposedBridge.log(TAG + ": mItemList empty");
            return;
        }

        // 分离系统应用
        List<Object> systemApps = new ArrayList<>();
        Iterator<?> it = itemList.iterator();
        while (it.hasNext()) {
            Object pair = it.next();
            Object first = XposedHelpers.getObjectField(pair, "first");
            if (first == null) continue;
            if (isSystemApp(pm, first)) {
                systemApps.add(first);
                it.remove();
            }
        }

        if (systemApps.isEmpty()) {
            XposedBridge.log(TAG + ": no system apps, skip");
            sFirstLaunchCandidate = false;
            return;
        }

        XposedBridge.log(TAG + ": intercepted " + systemApps.size()
                + " system apps, others=" + itemList.size());

        Object folderInfo = createSystemFolder(appCtx, bgDataModel, systemApps, cl);
        if (folderInfo == null) {
            XposedBridge.log(TAG + ": createSystemFolder failed, abort");
            return;
        }

        sSystemFolderCreated = true;
        sFirstLaunchCandidate = false;

        postCreateFolderIcon(folderInfo, cl);
    }

    /**
     * 系统应用判定：ApplicationInfo.flags 含 FLAG_SYSTEM。
     * 更新过的系统应用仍保留 FLAG_SYSTEM，因此也会进 system 文件夹。
     */
    private static boolean isSystemApp(PackageManager pm, Object item) {
        try {
            String cls = item.getClass().getName();
            if (!"com.android.launcher3.model.data.AppInfo".equals(cls)
                    && !"com.android.launcher3.model.data.WorkspaceItemInfo".equals(cls)) {
                return false;
            }
            Object componentName = null;
            try {
                componentName = XposedHelpers.getObjectField(item, "componentName");
            } catch (Throwable ignored) {}
            if (componentName == null) {
                try {
                    componentName = XposedHelpers.callMethod(item, "getTargetComponent");
                } catch (Throwable ignored) {}
            }
            if (componentName == null) return false;
            String pkg = ((ComponentName) componentName).getPackageName();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 提取 item 包名：与 isSystemApp 同款 componentName / getTargetComponent 提取口径。
     *  仅用于 dock 去重比对，不新增外部符号。 */
    private static String pkgOf(Object item) {
        if (item == null) return null;
        Object componentName = null;
        try { componentName = XposedHelpers.getObjectField(item, "componentName"); } catch (Throwable ignored) {}
        if (componentName == null) {
            try { componentName = XposedHelpers.callMethod(item, "getTargetComponent"); } catch (Throwable ignored) {}
        }
        if (componentName instanceof ComponentName) {
            String pkg = ((ComponentName) componentName).getPackageName();
            if (pkg != null && !pkg.isEmpty()) return pkg;
        }
        return null;
    }

    private static Object createSystemFolder(Context ctx, Object bgDataModel,
                                             List<Object> systemApps, ClassLoader cl) {
        try {
            // 1. 生成 folder id
            int folderId = generateNewItemId(ctx, cl);
            if (folderId <= 0) {
                XposedBridge.log(TAG + ": folderId invalid " + folderId);
                return null;
            }

            // 2. 构造 FolderInfo
            Object folderInfo = XposedHelpers.newInstance(
                    XposedHelpers.findClass(
                            "com.android.launcher3.model.data.FolderInfo", cl));
            XposedHelpers.setObjectField(folderInfo, "title", "system");
            XposedHelpers.setIntField(folderInfo, "id", folderId);
            XposedHelpers.setIntField(folderInfo, "container", CONTAINER_DESKTOP);
            XposedHelpers.setIntField(folderInfo, "screenId", 0);
            XposedHelpers.setIntField(folderInfo, "cellX", 0);
            XposedHelpers.setIntField(folderInfo, "cellY", 0);
            XposedHelpers.setIntField(folderInfo, "spanX", 1);
            XposedHelpers.setIntField(folderInfo, "spanY", 1);
            XposedHelpers.setIntField(folderInfo, "rank", 0);

            if (!writeItemToDb(ctx, folderInfo, folderId, cl)) {
                XposedBridge.log(TAG + ": write folder DB fail");
                return null;
            }

            // 3. 同步加入内存模型（findSpaceForItem 读的就是 itemsIdMap）
            XposedHelpers.callMethod(bgDataModel, "addItem", ctx, folderInfo, true);

            // 4. 处理每个系统应用
            int written = 0;
            for (int i = 0; i < systemApps.size(); i++) {
                Object app = systemApps.get(i);
                Object wi = XposedHelpers.callMethod(app, "makeWorkspaceItem");
                int wiId = generateNewItemId(ctx, cl);
                if (wiId <= 0) continue;

                XposedHelpers.setIntField(wi, "id", wiId);
                XposedHelpers.setIntField(wi, "container", folderId);
                XposedHelpers.setIntField(wi, "screenId", 0);
                XposedHelpers.setIntField(wi, "cellX", -1);
                XposedHelpers.setIntField(wi, "cellY", -1);
                XposedHelpers.setIntField(wi, "spanX", 1);
                XposedHelpers.setIntField(wi, "spanY", 1);
                XposedHelpers.setIntField(wi, "rank", i);

                if (!writeItemToDb(ctx, wi, wiId, cl)) {
                    XposedBridge.log(TAG + ": write wi DB fail id=" + wiId);
                    continue;
                }

                // FolderInfo.add 只填 contents 并通知 listeners（此时无 listeners）
                XposedHelpers.callMethod(folderInfo, "add", wi, false);
                // container=folderId 且 p3=true，只进 itemsIdMap，不进 workspaceItems
                XposedHelpers.callMethod(bgDataModel, "addItem", ctx, wi, true);
                written++;
            }

            XposedBridge.log(TAG + ": system folder created id=" + folderId
                    + " apps=" + written + "/" + systemApps.size());
            return folderInfo;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": createSystemFolder error " + t);
            return null;
        }
    }

    private static int generateNewItemId(Context ctx, ClassLoader cl) {
        try {
            Class<?> settingsCls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherSettings$Settings", cl);
            Bundle b = (Bundle) XposedHelpers.callStaticMethod(settingsCls, "call",
                    ctx.getContentResolver(), "generate_new_item_id");
            return b != null ? b.getInt("value") : -1;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": generateNewItemId fail " + t);
            return -1;
        }
    }

    /**
     * 同步写 Favorites 表。路径与 ModelWriter.addItemToDatabase 的 lambda 一致：
     * ContentWriter + onAddToDatabase + put("_id") + getValues + insert。
     */
    private static boolean writeItemToDb(Context ctx, Object itemInfo, int id, ClassLoader cl) {
        try {
            Class<?> cwCls = XposedHelpers.findClass(
                    "com.android.launcher3.util.ContentWriter", cl);
            Object cw = XposedHelpers.newInstance(cwCls, ctx);
            XposedHelpers.callMethod(itemInfo, "onAddToDatabase", cw);
            XposedHelpers.callMethod(cw, "put", "_id", Integer.valueOf(id));
            ContentValues cv = (ContentValues) XposedHelpers.callMethod(cw, "getValues", ctx);

            Class<?> favCls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherSettings$Favorites", cl);
            Uri uri = (Uri) XposedHelpers.getStaticObjectField(favCls, "CONTENT_URI");
            Uri result = ctx.getContentResolver().insert(uri, cv);
            return result != null;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": writeItemToDb fail " + t);
            return false;
        }
    }

    /**
     * 用 bindAllApplications.before 保存的 sLauncher 直接 runOnUiThread，
     * 不再从 Application context 反查 BaseActivity。
     */
    private static void postCreateFolderIcon(Object folderInfo, ClassLoader cl) {
        try {
            final Object launcher = sLauncher;
            if (launcher == null) {
                XposedBridge.log(TAG + ": launcher null, skip icon creation");
                return;
            }
            final ClassLoader fCl = cl;
            XposedHelpers.callMethod(launcher, "runOnUiThread", new Runnable() {
                @Override public void run() {
                    createFolderIconRetry(launcher, folderInfo, fCl, 0);
                }
            });
            XposedBridge.log(TAG + ": posted createFolderIcon to UI thread");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": postCreateFolderIcon error " + t);
        }
    }

    /** 首屏 CellLayout 可能在首装那刻还没绑出来，带上限重试等它就绪再摆 FolderIcon。
     *  取首屏一律走 Launcher 自带的 getCurrentPage()+getChildAt(...)（Launcher.smali:3338/3342、
     *  4105/4109 同款写法），getPageAt(0) 兜底；不再用 getScreenWithId(0)——真机首屏 screenId
     *  通常非 0，取到 null 会让 FolderIcon 永远摆不上（旧版 page0 null abort 的根因）。
     *  只复用现成符号，延时用标准 Handler(Looper.getMainLooper())。 */
    private static void createFolderIconRetry(final Object launcher, final Object folderInfo,
                                              final ClassLoader cl, final int attempt) {
        try {
            Object workspace = XposedHelpers.callMethod(launcher, "getWorkspace");
            if (workspace == null) {
                rescheduleFolderIcon(launcher, folderInfo, cl, attempt);
                return;
            }
            Object page0 = resolveFirstScreen(workspace);
            if (page0 == null) {
                // 首屏确实还没绑：确保至少有一屏，再等下一轮
                if (attempt == 0) {
                    try { XposedHelpers.callMethod(workspace, "insertNewWorkspaceScreenBeforeEmptyScreen", 0); }
                    catch (Throwable ignored) {}
                }
                rescheduleFolderIcon(launcher, folderInfo, cl, attempt);
                return;
            }
            placeFolderIcon(launcher, page0, folderInfo, cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": createFolderIconRetry error " + t);
        }
    }

    /** 取当前首屏 CellLayout：getCurrentPage()→getChildAt(idx)，越界/为空再 getPageAt(0)。
     *  全部为 Launcher.smali 已核对符号，零新增。 */
    private static Object resolveFirstScreen(Object workspace) {
        try {
            int cur = XposedHelpers.getIntField(workspace, "mCurrentPage");
            if (cur < 0) cur = 0;
            Object page = XposedHelpers.callMethod(workspace, "getChildAt", cur);
            if (page != null && isCellLayout(page)) return page;
            // 索引越界时退回第 0 个子页
            if (cur != 0) {
                Object p0 = XposedHelpers.callMethod(workspace, "getChildAt", 0);
                if (p0 != null && isCellLayout(p0)) return p0;
            }
            Object byIdx = XposedHelpers.callMethod(workspace, "getPageAt", 0);
            if (byIdx != null && isCellLayout(byIdx)) return byIdx;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": resolveFirstScreen error " + t);
        }
        return null;
    }

    private static boolean isCellLayout(Object o) {
        return o != null
                && "com.android.launcher3.CellLayout".equals(o.getClass().getName());
    }

    private static void rescheduleFolderIcon(final Object launcher, final Object folderInfo,
                                             final ClassLoader cl, final int attempt) {
        final int next = attempt + 1;
        if (next > 30) {
            XposedBridge.log(TAG + ": page0 still null after " + attempt + " retries, abort");
            return;
        }
        XposedBridge.log(TAG + ": page0 null, retry " + next);
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    createFolderIconRetry(launcher, folderInfo, cl, next);
                }
            }, 150L);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": rescheduleFolderIcon error " + t);
        }
    }

    private static void placeFolderIcon(Object launcher, Object page0, Object folderInfo, ClassLoader cl) {
        try {
            Class<?> layoutCls = XposedHelpers.findClass(
                    "com.android.launcher3.R$layout", cl);
            int layoutId = XposedHelpers.getStaticIntField(layoutCls, "folder_icon");

            Class<?> fiCls = XposedHelpers.findClass(
                    "com.android.launcher3.folder.FolderIcon", cl);
            Object folderIcon = XposedHelpers.callStaticMethod(fiCls,
                    "inflateFolderAndIcon", layoutId, launcher, page0, folderInfo);
            if (folderIcon == null) {
                XposedBridge.log(TAG + ": inflateFolderAndIcon null");
                return;
            }

            Class<?> lpCls = XposedHelpers.findClass(
                    "com.android.launcher3.CellLayout$LayoutParams", cl);
            Object lp = XposedHelpers.newInstance(lpCls, 0, 0, 1, 1);
            XposedHelpers.setBooleanField(lp, "canReorder", true);

            int folderId = XposedHelpers.getIntField(folderInfo, "id");
            XposedHelpers.callMethod(page0, "addViewToCellLayout",
                    folderIcon, -1, folderId, lp, true);

            XposedBridge.log(TAG + ": FolderIcon placed at (0,0) id=" + folderId);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": createFolderIcon error " + t);
        }
    }
}