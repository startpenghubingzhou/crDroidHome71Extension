package com.phbz.crdroidhome71extension;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class WorkspaceFillerHook {

    private static final String TAG = MainHook.TAG + "/WorkspaceFiller";

    private static final String CRDROID71EXTENSION_DIR =
            "/data/data/com.android.launcher3/files/crDroidHome71Extension_db";
    private static final String INITIALIZED = CRDROID71EXTENSION_DIR + "/initialized";

    private static final int CONTAINER_DESKTOP = -100;
    private static final int CONTAINER_HOTSEAT = -101;   // hotseat/dock 容器值（固定区 README 已核对）
    private static final int[] DESKTOP_ITEM_TYPES = { 0, 1, 6 };

    private static volatile boolean sFilled = false;
    // 首装“遮罩”方案接线：allApps 就绪信号 + 暂存 launcher/model/apps 供 overlay 在
    // finishFirstPageBind 之后触发“仅铺桌”（删除已让给 overlay 走 Launcher.removeItem）。
    private static volatile boolean sAllAppsReady = false;
    private static volatile Object sPendingLauncher = null;
    private static volatile Object sPendingAppState = null;
    private static volatile Object sPendingModel = null;
    private static volatile ArrayList<?> sPendingApps = null;
    private static volatile ClassLoader sPendingCl = null;
    private static final ThreadLocal<Boolean> sInFillTask = new ThreadLocal<>();
    // 只标记“我们自己”铺桌任务的实例；默认工作区加载等其它 AddWorkspaceItemsTask
    // 的 p.thisObject != sOurFillTask，据此区分来源（日志 src=OURS/OTHER）。
    private static volatile Object sOurFillTask = null;

    /** 供外部（如 HotseatCountHook.addPkgsToDesktop）把自己的 AddWorkspaceItemsTask
     *  注册成“OURS”，使 execute 钩子置 sInFillTask=true → isSystemApp 钩子把系统应用
     *  当普通应用处理，与首装铺桌对称，避免 dock 溢出里的系统应用上不了桌。 */
    public static void markOurFillTask(Object task) { sOurFillTask = task; }
    // execute 前快照 itemsIdMap 的 id 集合，execute 后 diff 出本次真正落库的图标，
    // 打印其 (screen, cellX, cellY) —— 一次性定位“n=19 却没铺上”的去向。
    private static final java.util.Set<Integer> sPreExecIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    // 首装清理桌面文件夹时，把文件夹内的包名记在这里，铺桌时一并跳过——
    // 文件夹整体清除，里面的应用（如 Play 商店）不因“它是普通 App”而被重新铺回桌面。
    private static volatile java.util.Set<String> sFolderRemovedPkgs =
            java.util.Collections.emptySet();

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        if (lp.processName != null && !MainHook.PKG.equals(lp.processName)) return;

        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("com.android.launcher3.Launcher", lp.classLoader),
                    "bindAllApplications",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            onAllAppsReady(p.thisObject);
                        }
                    });
            XposedBridge.log(TAG + ": hook bindAllApplications ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook bindAllApplications fail " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.model.AddWorkspaceItemsTask",
                    lp.classLoader, "execute",
                    "com.android.launcher3.LauncherAppState",
                    "com.android.launcher3.model.BgDataModel",
                    "com.android.launcher3.model.AllAppsList",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            // 只有我们自己入队的那一个 task 实例才算 OURS；
                            // Launcher 默认工作区加载等其它任务一律 OTHER，首屏 trick 不再误伤它们。
                            boolean ours = (p.thisObject == sOurFillTask);
                            sInFillTask.set(ours ? Boolean.TRUE : Boolean.FALSE);
                            // 每任务探针：打出来源、item 数、是否携带 chrome、包名清单，
                            // 用于点名桌面 chrome 究竟被哪个 AddWorkspaceItemsTask 铺出。
                            try {
                                Object tl = XposedHelpers.getObjectField(p.thisObject, "mItemList");
                                int n = (tl != null) ? (int) XposedHelpers.callMethod(tl, "size") : -1;
                                boolean hasChrome = false;
                                StringBuilder sb = new StringBuilder();
                                if (tl instanceof Iterable) {
                                    for (Object pair : (Iterable<?>) tl) {
                                        Object first = XposedHelpers.getObjectField(pair, "first");
                                        String pkg = packageNameOf(first);
                                        if (pkg != null) {
                                            if (sb.length() > 0) sb.append(',');
                                            sb.append(pkg);
                                            if (pkg.toLowerCase().contains("chrome")) hasChrome = true;
                                        }
                                    }
                                }
                                XposedBridge.log(TAG + ": EXECUTE src=" + (ours ? "OURS" : "OTHER")
                                        + " n=" + n + " hasChrome=" + hasChrome
                                        + " pkgs=[" + sb + "]");
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": EXECUTE probe err " + t);
                            }
                            // 落点诊断：execute 前快照桌面现有 id（仅 OURS）
                            if (ours) snapshotDesktopIds(p);
                        }
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            boolean ours = (p.thisObject == sOurFillTask);
                            if (ours) dumpLandedItems(p);
                            sInFillTask.remove();
                        }
                    });
            XposedBridge.log(TAG + ": hook AddWorkspaceItemsTask.execute ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook AddWorkspaceItemsTask.execute fail " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.util.PackageManagerHelper",
                    lp.classLoader, "isSystemApp",
                    Context.class, android.content.Intent.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            if (Boolean.TRUE.equals(sInFillTask.get())) {
                                p.setResult(false);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook PackageManagerHelper.isSystemApp ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook PackageManagerHelper.isSystemApp fail " + t);
        }

        // 新增：让铺桌从第一页开始
        // findSpaceForItem 索引从 1 开始，跳过 workspaceScreens[0]
        // 在铺桌任务里把 [0] 改成 [0, 0] 让 get(1) 拿到第一页
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("com.android.launcher3.model.BgDataModel", lp.classLoader),
                    "collectWorkspaceScreens",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (!Boolean.TRUE.equals(sInFillTask.get())) return;
                            Object intArray = p.getResult();
                            if (intArray == null) return;
                            try {
                                int sz = (int) XposedHelpers.callMethod(intArray, "size");
                                if (sz <= 0) return;
                                // 取第一个可视屏的 screenId（system 文件夹所在页），
                                // 复制到 [0] 与 [1]：findSpaceForItem 跳过 [0]、从 [1] 开始填，
                                // 从而强制图标从第一页(文件夹之后)紧密铺满，不再因屏数>=2 落到第二页。
                                int first = (int) XposedHelpers.callMethod(intArray, "get", 0);
                                XposedBridge.log(TAG + ": collectWorkspaceScreens sz=" + sz + " firstScreenId=" + first);

                                Class<?> intArrayCls = XposedHelpers.findClass(
                                        "com.android.launcher3.util.IntArray",
                                        intArray.getClass().getClassLoader());
                                Object newArray = XposedHelpers.newInstance(intArrayCls);
                                XposedHelpers.callMethod(newArray, "add", first);
                                XposedHelpers.callMethod(newArray, "add", first);
                                p.setResult(newArray);
                                XposedBridge.log(TAG + ": [0] -> [0,0] to enable first screen fill (firstScreenId=" + first + ")");
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": first screen hook error " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook collectWorkspaceScreens ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook collectWorkspaceScreens fail " + t);
        }
    }

    private static void onAllAppsReady(Object launcher) {
        if (sFilled) return;
        try {
            if (new File(INITIALIZED).exists()) {
                sFilled = true;
                XposedBridge.log(TAG + ": already initialized, skip (preserve user layout)");
                return;
            }

            Context launcherCtx;
            try {
                launcherCtx = (Context) XposedHelpers.callMethod(launcher, "getApplicationContext");
            } catch (Throwable t) {
                launcherCtx = (Context) launcher;
            }
            if (launcherCtx == null) { XposedBridge.log(TAG + ": ctx null"); return; }

            ClassLoader cl = launcherCtx.getClassLoader();

            Object appState;
            try {
                Class<?> appStateCls = XposedHelpers.findClass(
                        "com.android.launcher3.LauncherAppState", cl);
                appState = XposedHelpers.callStaticMethod(appStateCls, "getInstance", launcherCtx);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": getInstance fail " + t);
                return;
            }
            if (appState == null) { XposedBridge.log(TAG + ": appState null"); return; }

            Object model = XposedHelpers.callMethod(appState, "getModel");
            if (model == null) { XposedBridge.log(TAG + ": model null"); return; }

            Object allAppsList;
            try {
                allAppsList = XposedHelpers.getObjectField(model, "mBgAllAppsList");
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": get mBgAllAppsList fail " + t);
                return;
            }
            if (allAppsList == null) { XposedBridge.log(TAG + ": mBgAllAppsList null"); return; }

            ArrayList<?> apps;
            try {
                apps = (ArrayList<?>) XposedHelpers.getObjectField(allAppsList, "data");
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": read data fail " + t);
                return;
            }
            if (apps == null || apps.isEmpty()) {
                XposedBridge.log(TAG + ": apps empty, abort");
                return;
            }

            int M = countDesktopAppIcons(model);
            int N = apps.size();
            XposedBridge.log(TAG + ": first install, M=" + M + " N=" + N + ", defer to overlay");

            // 首装改为“遮罩”方案：不在 loader 线程自动删除+铺桌（会与 view 未就绪冲突、
            // 且文件夹走不到 Launcher.removeItem）。只记录信号与上下文，等 FirstRunOverlayHook
            // 在 finishFirstPageBind（UI 线程、view 已绑完）后先走 removeItem 移除、再回调 runAddFill。
            sAllAppsReady = true;
            sPendingLauncher = launcher;
            sPendingAppState = appState;
            sPendingModel = model;
            sPendingApps = apps;
            sPendingCl = cl;
            return;

            // 旧路径保留（首装不再走；非首装也不会进到这里，因 sFilled/initialized 已拦截）：
            /*
            Object modelExecutor;
            try {
                Class<?> executorsCls = XposedHelpers.findClass(
                        "com.android.launcher3.util.Executors", cl);
                modelExecutor = XposedHelpers.getStaticObjectField(executorsCls, "MODEL_EXECUTOR");
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": get MODEL_EXECUTOR fail " + t);
                return;
            }

            final Object fLauncher = launcher;
            final Object fAppState = appState;
            final Object fModel = model;
            final ArrayList<?> fApps = apps;
            final ClassLoader fCl = cl;

            Runnable fillTask = new Runnable() {
                @Override public void run() {
                    doFillInBackground(fLauncher, fAppState, fModel, fApps, fCl);
                }
            };

            sFilled = true;
            XposedHelpers.callMethod(modelExecutor, "execute", fillTask);
            XposedBridge.log(TAG + ": fill posted to MODEL_EXECUTOR");
            */
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": onAllAppsReady error " + t);
        }
    }

    // ---------- 供 FirstRunOverlayHook 调用（首装遮罩方案） ----------

    /** 主动从当前模型抓取 allApps 并填充 pending 信号；抓到非空 apps 返回 true。
     *  供 overlay 在其 bindAllApplications（apps 已就绪）之后调用——不再被动等
     *  WorkspaceFiller 自己的 bindAllApplications 回调置位（真机上该回调可能不命中，
     *  导致 sAllAppsReady 永假、runAddFill 永远 abort、清空后不重排）。 */
    public static boolean markAllAppsReady(Object launcher) {
        try {
            if (launcher == null) return false;
            Context ctx;
            try { ctx = (Context) XposedHelpers.callMethod(launcher, "getApplicationContext"); }
            catch (Throwable t) { ctx = (Context) launcher; }
            if (ctx == null) return false;
            ClassLoader cl = ctx.getClassLoader();
            Class<?> appStateCls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherAppState", cl);
            Object appState = XposedHelpers.callStaticMethod(appStateCls, "getInstance", ctx);
            if (appState == null) return false;
            // 用 getModel()（onAllAppsReady 已验证可用），不依赖字段名 mModel
            Object model = XposedHelpers.callMethod(appState, "getModel");
            if (model == null) return false;
            Object allAppsList = XposedHelpers.getObjectField(model, "mBgAllAppsList");
            if (allAppsList == null) return false;
            ArrayList<?> data = (ArrayList<?>) XposedHelpers.getObjectField(allAppsList, "data");
            if (data == null || data.isEmpty()) return false;
            sAllAppsReady = true;
            sPendingLauncher = launcher;
            sPendingAppState = appState;
            sPendingModel = model;
            sPendingApps = data;
            sPendingCl = cl;
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": markAllAppsReady fail " + t);
            return false;
        }
    }

    public static boolean isAllAppsReady() {
        return sAllAppsReady && sPendingApps != null && !sPendingApps.isEmpty();
    }

    /** 首装是否待处理：就绪 + 未跑过 + initialized 标记不存在 */
    public static boolean isFirstRunPending() {
        if (sFilled) return false;
        try {
            java.io.File f = new java.io.File(
                    "/data/data/com.android.launcher3/files/crDroidHome71Extension_db/initialized");
            if (f.exists()) return false;
        } catch (Throwable ignored) {}
        return true;
    }

    /** overlay 移除完成后调用：仅铺桌（跳过 dock 包名），完成后跑 onDone */
    public static void runAddFill(final Object launcher, final Runnable onDone) {
        if (sFilled) { runDone(onDone); return; }
        // 未就绪时先不置 sFilled——否则一次 abort 就把状态烧死，后续重试全被
        // 上面的 if(sFilled) 挡掉，导致“清空了却永远不重排”。就绪检查通过后才置位。
        if (!isAllAppsReady()) {
            XposedBridge.log(TAG + ": runAddFill but apps not ready, abort fill");
            runDone(onDone);
            return;
        }
        sFilled = true;
        final Object appState = sPendingAppState;
        final Object model = sPendingModel;
        final ArrayList<?> apps = sPendingApps;
        final ClassLoader cl = sPendingCl;
        Object modelExecutor;
        try {
            Class<?> executorsCls = XposedHelpers.findClass("com.android.launcher3.util.Executors", cl);
            modelExecutor = XposedHelpers.getStaticObjectField(executorsCls, "MODEL_EXECUTOR");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": runAddFill get MODEL_EXECUTOR fail " + t);
            runDone(onDone);
            return;
        }
        final Object fLauncher = launcher != null ? launcher : sPendingLauncher;
        XposedBridge.log(TAG + ": runAddFill posted (add-only, after overlay remove)");
        try {
            XposedHelpers.callMethod(modelExecutor, "execute", new Runnable() {
                @Override public void run() {
                    try {
                        refreshAllIcons(appState, apps, cl);
                        java.util.Set<String> hotseatPkgs = collectHotseatPackages(model);
                        // 计算系统应用包名集合：铺桌时跳过，避免系统应用既散落桌面又进文件夹
                        java.util.Set<String> systemPkgs = new java.util.HashSet<>();
                        for (Object app : apps) {
                            if (SystemFolderHook.isSystemAppPkg(appState, app)) {
                                String sp = packageNameOf(app);
                                if (sp != null) systemPkgs.add(sp);
                            }
                        }
                        // 先重建 system 文件夹（同步写 DB + 内存 addItem + post 建 FolderIcon），
                        // 使其先入 itemsIdMap，随后铺桌的 findSpaceForItem 会避开 (0,0) 的文件夹。
                        SystemFolderHook.rebuildSystemFolder(appState, model, apps, cl, fLauncher, hotseatPkgs);
                        Object task = buildAddTask(apps, hotseatPkgs, systemPkgs, cl);
                        sOurFillTask = task;
                        if (task != null) {
                            XposedHelpers.callMethod(model, "enqueueModelUpdateTask", task);
                            XposedBridge.log(TAG + ": add-only enqueued, skippedHotseat="
                                    + hotseatPkgs.size() + " skippedSys=" + systemPkgs.size());
                        }
                        new java.io.File(CRDROID71EXTENSION_DIR).mkdirs();
                        writeTextFile(INITIALIZED, "1");
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": runAddFill error " + t);
                    }
                    runDone(onDone);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": runAddFill execute fail " + t);
            runDone(onDone);
        }
    }

    private static void runDone(Runnable onDone) {
        if (onDone == null) return;
        try { onDone.run(); } catch (Throwable ignored) {}
    }

    private static void doFillInBackground(Object launcher, Object appState, Object model,
                                           ArrayList<?> apps, ClassLoader cl) {
        XposedBridge.log(TAG + ": doFill START thread=" + Thread.currentThread().getName());
        try {
            refreshAllIcons(appState, apps, cl);

            // ① 桌面(container==-100)已有图标：全部删除，参与紧密重排（原有逻辑，不动）
            ArrayList<Object> toDelete = collectDesktopAppIcons(model);
            XposedBridge.log(TAG + ": existing desktop apps=" + toDelete.size());

            Object matcher = null;
            if (!toDelete.isEmpty()) {
                matcher = makeItemIdsMatcher(toDelete, cl);
                if (matcher != null) {
                    try {
                        Object writer = XposedHelpers.callMethod(model, "getWriter", false, false);
                        XposedHelpers.callMethod(writer, "deleteItemsFromDatabase", matcher);
                        XposedBridge.log(TAG + ": delete submitted");
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": delete submit fail " + t);
                    }
                } else {
                    XposedBridge.log(TAG + ": matcher null");
                }
            }

            // ② 仅收集 dock(container==-101) 已有包名：铺桌时跳过这些，避免桌面再铺一份造成重复。
            //    影响范围严格限定在 dock，桌面图标不受此集合约束、照常全部参与重排。
            java.util.Set<String> hotseatPkgs = collectHotseatPackages(model);
            XposedBridge.log(TAG + ": hotseat pkgs=" + hotseatPkgs.size()
                    + " (only container==" + CONTAINER_HOTSEAT + ", desktop items NOT touched by this set)");

            // ③ 关键：删完 DB 后，把被删项同步从内存 BgDataModel.itemsIdMap 摘掉，
            //    使随后 AddWorkspaceItemsTask 的 findSpaceForItem 看不到第一页旧图标（如 Google Play），
            //    从 [0,0] 紧密铺。不能用 forceReload——异步整库重载会冲掉正在进行的填充，
            //    真机验证会导致桌面一个图标都不落（空荡荡）。这里只做定向内存摘除，不重载。
            if (!toDelete.isEmpty()) {
                removeFromMemoryModel(model, toDelete);
            }

            Object task = buildAddTask(apps, hotseatPkgs, null, cl);
            if (task == null) { XposedBridge.log(TAG + ": buildAddTask fail"); return; }
            sOurFillTask = task;   // 标记“自己”的 task 实例，execute hook 据此判 src=OURS
            XposedHelpers.callMethod(model, "enqueueModelUpdateTask", task);
            XposedBridge.log(TAG + ": task enqueued OK (after in-memory desktop clear)");

            // 即时 UI 兜底刷新（reload 会重新绑定；这里再补一次确保旧图标立刻消失）
            if (matcher != null) {
                notifyUiRemove(launcher, model, matcher);
            }

            writeTextFile(INITIALIZED, "1");
            XposedBridge.log(TAG + ": doFill END, wrote initialized");

        } catch (Throwable t) {
            XposedBridge.log(TAG + ": doFillInBackground error " + t);
        }
    }

    private static void refreshAllIcons(Object appState, ArrayList<?> apps, ClassLoader cl) {
        Object iconCache;
        try {
            iconCache = XposedHelpers.callMethod(appState, "getIconCache");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": getIconCache fail " + t);
            return;
        }

        Method getTitleAndIcon;
        try {
            Class<?> iconCacheCls = XposedHelpers.findClass(
                    "com.android.launcher3.icons.IconCache", cl);
            getTitleAndIcon = XposedHelpers.findMethodExact(
                    iconCacheCls, "getTitleAndIcon",
                    "com.android.launcher3.model.data.ItemInfoWithIcon", boolean.class);
            getTitleAndIcon.setAccessible(true);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": findMethodExact getTitleAndIcon fail " + t);
            return;
        }

        Method removeMethod = null;
        try {
            Class<?> baseCls = XposedHelpers.findClass(
                    "com.android.launcher3.icons.cache.BaseIconCache", cl);
            removeMethod = XposedHelpers.findMethodExact(
                    baseCls, "remove",
                    "android.content.ComponentName", "android.os.UserHandle");
            removeMethod.setAccessible(true);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": findMethodExact remove fail (optional) " + t);
        }

        int realOk = 0, stillLow = 0, fail = 0;
        String firstErr = null;

        for (Object app : apps) {
            try {
                if (removeMethod != null) {
                    try {
                        Object component = XposedHelpers.getObjectField(app, "componentName");
                        Object user = XposedHelpers.getObjectField(app, "user");
                        if (component != null && user != null) {
                            removeMethod.invoke(iconCache, component, user);
                        }
                    } catch (Throwable ignored) {}
                }

                getTitleAndIcon.invoke(iconCache, app, false);

                Object bitmap = XposedHelpers.getObjectField(app, "bitmap");
                boolean isLow;
                if (bitmap == null) {
                    isLow = true;
                } else {
                    try {
                        isLow = (boolean) XposedHelpers.callMethod(bitmap, "isLowRes");
                    } catch (Throwable t) {
                        isLow = true;
                    }
                }
                if (isLow) stillLow++; else realOk++;
            } catch (Throwable t) {
                fail++;
                if (firstErr == null) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    firstErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                }
            }
        }

        XposedBridge.log(TAG + ": icons realOk=" + realOk
                + " stillLow=" + stillLow
                + " fail=" + fail
                + (firstErr != null ? " firstErr=" + firstErr : ""));
    }

    private static boolean isDesktopAppItem(Object item) {
        try {
            int container = XposedHelpers.getIntField(item, "container");
            if (container != CONTAINER_DESKTOP) return false;
            int itemType = XposedHelpers.getIntField(item, "itemType");
            for (int t : DESKTOP_ITEM_TYPES) {
                if (itemType == t) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int countDesktopAppIcons(Object model) {
        int count = 0;
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return 0;
                for (Object item : (Iterable<?>) itemsIdMap) {
                    if (isDesktopAppItem(item)) count++;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": countDesktopAppIcons error " + t);
        }
        return count;
    }

    // 重排前整体清理桌面：container != -101(dock) 的一切全部收集——桌面图标(-100)、
    // 文件夹本身(-100,itemType=2)、文件夹内图标(container=文件夹id)、小组件(-100)、
    // deep shortcut 等一律清掉；只保留 dock(-101)。不用 pass2 二次匹配文件夹id（真机验证
    // 会漏掉文件夹内图标导致残留），改为单条规则一次扫净。
    private static ArrayList<Object> collectDesktopAppIcons(Object model) {
        ArrayList<Object> result = new ArrayList<>();
        java.util.Set<Integer> folderIds = new java.util.HashSet<>();
        java.util.Set<Integer> unexpected = new java.util.HashSet<>();
        java.util.Set<String> folderPkgs = new java.util.HashSet<>();
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            ClassLoader fCl = bgDataModel.getClass().getClassLoader();
            Class<?> folderCls = null;
            try {
                folderCls = XposedHelpers.findClass(
                        "com.android.launcher3.model.data.FolderInfo", fCl);
            } catch (Throwable ignored) {}
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return result;
                for (Object item : (Iterable<?>) itemsIdMap) {
                    try {
                        int container = XposedHelpers.getIntField(item, "container");
                        if (container == CONTAINER_HOTSEAT) continue;   // dock 一律不碰
                        result.add(item);
                        if (folderCls != null && folderCls.isInstance(item)) {
                            folderIds.add(XposedHelpers.getIntField(item, "id"));
                        }
                        // 记录 -100/-101 之外的异常容器值，便于真机核对是否还有第三种桌面容器
                        if (container != CONTAINER_DESKTOP && container != CONTAINER_HOTSEAT) {
                            unexpected.add(container);
                            // 既非桌面也非 dock 的项即“文件夹内图标”：连同其包名一起记下，
                            // 铺桌时跳过，让文件夹整体清除、里面的应用不因是普通 App 而被铺回桌面
                            String fp = packageNameOf(item);
                            if (fp != null) folderPkgs.add(fp);
                        }
                    } catch (Throwable ignored) {}
                }
            }
            sFolderRemovedPkgs = folderPkgs;   // 交给 buildAddTask 在铺桌时跳过
            XposedBridge.log(TAG + ": collectDesktopAppIcons total=" + result.size()
                    + " desktopFolders=" + folderIds.size()
                    + " folderRemovedPkgs=" + folderPkgs
                    + " unexpectedContainers=" + unexpected);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": collect fail " + t);
        }
        return result;
    }

    // ---------- execute 落点诊断：快照 + diff 打印 (screen,cell) ----------

    /** execute 前：把桌面(container != -101)现有 item 的 id 记进 sPreExecIds。 */
    private static void snapshotDesktopIds(XC_MethodHook.MethodHookParam p) {
        try {
            sPreExecIds.clear();
            Object appState = p.args[0];
            Object bg = p.args[1]; // BgDataModel
            if (bg == null && appState != null) {
                Object model = XposedHelpers.callMethod(appState, "getModel");
                bg = XposedHelpers.getObjectField(model, "mBgDataModel");
            }
            if (bg == null) return;
            Object itemsIdMap = XposedHelpers.getObjectField(bg, "itemsIdMap");
            if (!(itemsIdMap instanceof Iterable)) return;
            for (Object item : (Iterable<?>) itemsIdMap) {
                try {
                    int container = XposedHelpers.getIntField(item, "container");
                    if (container == CONTAINER_HOTSEAT) continue;
                    sPreExecIds.add(XposedHelpers.getIntField(item, "id"));
                } catch (Throwable ignored) {}
            }
            XposedBridge.log(TAG + ": EXECUTE snapshot preIds=" + sPreExecIds.size());
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": snapshotDesktopIds err " + t);
        }
    }

    /** execute 后：找出本次新落库的桌面 item，打印包名与 (screen,cellX,cellY)。 */
    private static void dumpLandedItems(XC_MethodHook.MethodHookParam p) {
        try {
            Object appState = p.args[0];
            Object bg = p.args[1];
            if (bg == null && appState != null) {
                Object model = XposedHelpers.callMethod(appState, "getModel");
                bg = XposedHelpers.getObjectField(model, "mBgDataModel");
            }
            if (bg == null) return;
            Object itemsIdMap = XposedHelpers.getObjectField(bg, "itemsIdMap");
            if (!(itemsIdMap instanceof Iterable)) return;
            int landed = 0, onScreen0 = 0, otherScreen = 0, hotseat = 0;
            StringBuilder sb = new StringBuilder();
            for (Object item : (Iterable<?>) itemsIdMap) {
                int id;
                try { id = XposedHelpers.getIntField(item, "id"); } catch (Throwable ig) { continue; }
                if (sPreExecIds.contains(id)) continue; // 只看本次新增
                int container = -1;
                try { container = XposedHelpers.getIntField(item, "container"); } catch (Throwable ig) {}
                if (container == CONTAINER_HOTSEAT) { hotseat++; continue; }
                landed++;
                int screen = -1, cx = -1, cy = -1;
                try { screen = XposedHelpers.getIntField(item, "screenId"); } catch (Throwable ig) {}
                try { cx = XposedHelpers.getIntField(item, "cellX"); } catch (Throwable ig) {}
                try { cy = XposedHelpers.getIntField(item, "cellY"); } catch (Throwable ig) {}
                if (screen == 0) onScreen0++; else otherScreen++;
                if (sb.length() > 0) sb.append(' ');
                String pkg = packageNameOf(item);
                sb.append('(').append(pkg).append('@').append(screen)
                        .append(',').append(cx).append(',').append(cy).append(')');
            }
            XposedBridge.log(TAG + ": EXECUTE landed=" + landed
                    + " onScreen0=" + onScreen0 + " otherScreen=" + otherScreen
                    + " hotseat=" + hotseat + " :: " + sb);
            sPreExecIds.clear();
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": dumpLandedItems err " + t);
        }
    }

    private static Object makeItemIdsMatcher(ArrayList<Object> items, ClassLoader cl) {
        try {
            Class<?> mapCls = XposedHelpers.findClass(
                    "com.android.launcher3.util.IntSparseArrayMap", cl);
            Object map = XposedHelpers.newInstance(mapCls);
            for (Object item : items) {
                int id = XposedHelpers.getIntField(item, "id");
                XposedHelpers.callMethod(map, "put", id, Boolean.TRUE);
            }
            Class<?> matcherCls = XposedHelpers.findClass(
                    "com.android.launcher3.util.ItemInfoMatcher", cl);
            return XposedHelpers.callStaticMethod(
                    matcherCls, "ofItemIds", map, Boolean.FALSE);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": makeItemIdsMatcher fail " + t);
            return null;
        }
    }

    // 删除提交后，把被删项从内存 BgDataModel.itemsIdMap 定向摘除，
    // 使随后 AddWorkspaceItemsTask.findSpaceForItem 看不到第一页旧图标（如 Google Play），
    // 从 [0,0] 紧密铺。只碰桌面项、不碰 dock(-101)，不 forceReload（重载会冲掉填充）。
    private static void removeFromMemoryModel(Object model, ArrayList<Object> toDelete) {
        try {
            // 收集被删项的 id 集合
            java.util.HashSet<Integer> ids = new java.util.HashSet<>();
            for (Object item : toDelete) {
                try { ids.add(XposedHelpers.getIntField(item, "id")); } catch (Throwable ignored) {}
            }
            if (ids.isEmpty()) return;
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            if (bgDataModel == null) return;
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return;
                // itemsIdMap 为 ArrayList<ItemInfo>（Iterable 已验证），用 Iterator.remove() 定向摘除
                if (itemsIdMap instanceof java.util.Collection) {
                    java.util.Iterator<?> it = ((java.util.Collection<?>) itemsIdMap).iterator();
                    while (it.hasNext()) {
                        Object item = it.next();
                        try {
                            if (ids.contains(XposedHelpers.getIntField(item, "id"))) it.remove();
                        } catch (Throwable ignored) {}
                    }
                }
            }
            XposedBridge.log(TAG + ": removed " + ids.size() + " desktop item(s) from memory model");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": removeFromMemoryModel fail " + t);
        }
    }

    private static void notifyUiRemove(Object launcher, Object model, Object matcher) {
        try {
            Runnable r = new Runnable() {
                @Override public void run() {
                    try {
                        Object[] callbacks = (Object[]) XposedHelpers.callMethod(model, "getCallbacks");
                        for (Object cb : callbacks) {
                            XposedHelpers.callMethod(cb, "bindWorkspaceComponentsRemoved", matcher);
                        }
                        XposedBridge.log(TAG + ": UI removed notified");
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": notify ui fail " + t);
                    }
                }
            };
            XposedHelpers.callMethod(launcher, "runOnUiThread", r);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": notifyUiRemove fail " + t);
        }
    }

    private static Object buildAddTask(ArrayList<?> apps, java.util.Set<String> hotseatPkgs,
                                       java.util.Set<String> systemPkgs, ClassLoader cl) {
        Class<?> taskCls;
        try {
            taskCls = XposedHelpers.findClass(
                    "com.android.launcher3.model.AddWorkspaceItemsTask", cl);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": task class not found");
            return null;
        }
        try {
            Class<?> pairCls = XposedHelpers.findClass("android.util.Pair", cl);
            ArrayList<Object> pairs = new ArrayList<>();
            int skipped = 0;
            java.util.Set<String> folderPkgs = sFolderRemovedPkgs;
            for (Object app : apps) {
                // 包名若已在 dock(hotseat)、属于被清除的桌面文件夹、或为系统应用(交给
                // SystemFolderHook 打成 system 文件夹)，一律跳过不再铺到桌面：
                // 根治 dock 图标重复 + 文件夹内应用(如 Play 商店)被铺回桌面 + 系统应用散落桌面
                String pkg = packageNameOf(app);
                boolean inHotseat = pkg != null && hotseatPkgs.contains(pkg);
                boolean inRemovedFolder = pkg != null && folderPkgs.contains(pkg);
                boolean isSys = pkg != null && systemPkgs != null && systemPkgs.contains(pkg);
                // 探针：命中 dock、命中被删文件夹、或包名含 chrome 的，打出来便于核对
                if (pkg != null && (inHotseat || inRemovedFolder || isSys || pkg.toLowerCase().contains("chrome"))) {
                    XposedBridge.log(TAG + ": buildAddTask app pkg=" + pkg
                            + " inHotseat=" + inHotseat + " inRemovedFolder=" + inRemovedFolder
                            + " isSys=" + isSys
                            + " -> " + ((inHotseat || inRemovedFolder || isSys) ? "SKIP" : "ADD"));
                }
                if (inHotseat || inRemovedFolder || isSys) {
                    skipped++;
                    continue;
                }
                pairs.add(XposedHelpers.callStaticMethod(pairCls, "create", app, null));
            }
            Object task = XposedHelpers.newInstance(taskCls, pairs);
            XposedBridge.log(TAG + ": task via List<Pair> pairs=" + pairs.size()
                    + " skippedHotseat=" + skipped);
            return task;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": build task fail " + t);
            return null;
        }
    }

    /** 收集 hotseat(container=-101) 里已有项的包名集合 */
    private static java.util.Set<String> collectHotseatPackages(Object model) {
        java.util.Set<String> pkgs = new java.util.HashSet<>();
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return pkgs;
                int scanned = 0, hotseatHit = 0, hotseatNullPkg = 0;
                for (Object item : (Iterable<?>) itemsIdMap) {
                    try {
                        int container = XposedHelpers.getIntField(item, "container");
                        scanned++;
                        if (container != CONTAINER_HOTSEAT) continue;   // 桌面(-100)/其他一律跳过
                        String pkg = packageNameOf(item);
                        if (pkg != null) {
                            pkgs.add(pkg); hotseatHit++;
                        } else {
                            // 捞不到包名的 dock 项：打 id/itemType 便于定位（如 intent 型快捷方式Chrome）
                            hotseatNullPkg++;
                            int itype = -1; try { itype = XposedHelpers.getIntField(item, "itemType"); } catch (Throwable ig) {}
                            int iid = -1; try { iid = XposedHelpers.getIntField(item, "id"); } catch (Throwable ig) {}
                            XposedBridge.log(TAG + ": hotseat item NULL pkg id=" + iid + " itemType=" + itype);
                        }
                    } catch (Throwable ignored) {}
                }
                XposedBridge.log(TAG + ": collectHotseatPackages scanned=" + scanned
                        + " hotseatOnly=" + hotseatHit + " hotseatNullPkg=" + hotseatNullPkg
                        + " pkgs=" + pkgs + " (desktop items NOT excluded)");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": collectHotseatPackages fail " + t);
        }
        return pkgs;
    }

    /**
     * 取 ItemInfo 的包名：先读 public componentName 字段（AppInfo / WorkspaceItemInfo 均有，
     * 见固定区 README ItemInfo 全 public），取不到再退回 getTargetComponent()，
     * 最后再退回 getTargetPackage()。返回 null 表示该 item 无包名（文件夹/微件等）。
     */
    private static String packageNameOf(Object item) {
        if (item == null) return null;
        Object comp = null;
        try {
            comp = XposedHelpers.getObjectField(item, "componentName");
        } catch (Throwable ignored) {}
        if (comp == null) {
            try {
                comp = XposedHelpers.callMethod(item, "getTargetComponent");
            } catch (Throwable ignored) {}
        }
        if (comp instanceof android.content.ComponentName) {
            String pkg = ((android.content.ComponentName) comp).getPackageName();
            if (pkg != null && !pkg.isEmpty()) return pkg;
        }
        // 兜底1：intent 型快捷方式(ItemInfo.getIntent() 非空但 getComponent()/mComponentName 均空时，
        //        getTargetComponent() 返回 null，见 ItemInfo.smali:1141)。直接读 intent 目标包名。
        //        getIntent() 为 ItemInfo public 方法(ItemInfo.smali:1132)，Intent 为标准 android API。
        try {
            Object intent = XposedHelpers.callMethod(item, "getIntent");
            if (intent instanceof android.content.Intent) {
                android.content.Intent i = (android.content.Intent) intent;
                android.content.ComponentName ic = i.getComponent();
                if (ic != null) {
                    String pkg = ic.getPackageName();
                    if (pkg != null && !pkg.isEmpty()) return pkg;
                }
                String pkg = i.getPackage();
                if (pkg != null && !pkg.isEmpty()) return pkg;
            }
        } catch (Throwable ignored) {}
        // 兜底2：部分 item 无 componentName 但有目标包名
        try {
            String pkg = (String) XposedHelpers.callMethod(item, "getTargetPackage");
            if (pkg != null && !pkg.isEmpty()) return pkg;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void writeTextFile(String path, String content) {
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(content.getBytes("UTF-8"));
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": write " + path + " fail " + t);
        }
    }
}