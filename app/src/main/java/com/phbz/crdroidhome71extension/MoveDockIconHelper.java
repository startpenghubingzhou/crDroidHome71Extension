package com.phbz.crdroidhome71extension;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
/** MoveDockIconHelper —— 从 HotseatCountHook 拆出的 Dock 图标搬迁共有层。
 * 纯代码搬运：方法体逐行照搬自 HotseatCountHook.java（备份 HotseatCountHook.java.bak），
 * 每段上方【orig】标注原行号；仅可见性（private→static 包内）与 sWorker 注释有调整。
 */
public final class MoveDockIconHelper {

    private static final String TAG = "crdroidhome71extension/Dock";

    private static final Uri CONTENT_URI = ConfigProvider.CONTENT_URI;
    private static final String COL_DOCK_COUNT = ConfigProvider.COL_DOCK_COUNT;

    private static final int DEFAULT_COUNT = ConfigProvider.DEFAULT_DOCK_COUNT;
    static final int MIN_COUNT = 0;
    static final int MAX_COUNT = 6;

    static final int CONTAINER_DESKTOP = -100;
    static final int CONTAINER_HOTSEAT = -101;

    static WeakReference<Object> sLauncherRef = new WeakReference<Object>(null);
    static volatile Object sLauncherStrong = null;
    static WeakReference<Object> sIdpRef = new WeakReference<Object>(null);
    static volatile Context sAppCtx;

    // 进程内已分配格位账本：key="screenId:cellX:cellY"。moveItemInDatabase 异步写库，
    // reload 前 itemsIdMap 里刚搬项 container 仍为 -101 → 连续缩容会撞格；每次成功 move
    // 立即登记，判空格时与 DB 快照取并集，只增不减。
    static final java.util.Set<String> sAllocatedCells =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    // 已搬 id 集：未提交前同一 id 会被再次当溢出项捡出重复搬，去重后任何 id 只搬一次。
    static final java.util.Set<Integer> sMovedIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    // 串行搬迁队列 + 单 worker：一次搬一个，等 container 真正变 -100 才搬下一个。
    static final java.util.LinkedList<Integer> sMoveQueue =
            new java.util.LinkedList<Integer>();
    private static volatile Thread sWorker;
    private static volatile boolean sWorkerStop = false;
    static final Object sWorkerLock = new Object();
    static volatile int sTargetDockCount = -1;

    // 迁移抑制闸：dock 变更窗口内 needsToMigrate 恒返回 false，使 migrateGridIfNeeded
    // 早退不碰 DB（V2:825→828），防 forceReload 把已搬到桌面的项收回 -101。
    static volatile boolean sSuppressMigration = false;

    static void setLauncher(Object launcher) {
        if (launcher != null) {
            sLauncherRef = new WeakReference<Object>(launcher); // 原版 .bak:89 语义：弱引用供 collect/processOne 等直接用点
            sLauncherStrong = launcher;                          // 强引用兜底，防弱引用被回收
        }
    }

    static Object getLauncher() {
        Object l = sLauncherRef.get();
        return l != null ? l : sLauncherStrong;
    }

    /** 供 HideDockHook 读取保存值/钳制（单一真值源的保存值部分）。 */
    static int readSavedCount(Context ctx) { return clamp(readCount(ctx)); }

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        hookNeedsToMigrate(lp, "com.android.launcher3.model.GridSizeMigrationTaskV2");
        hookNeedsToMigrate(lp, "com.android.launcher3.model.GridSizeMigrationTask");
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.model.ModelWriter",
                    lp.classLoader,
                    "deleteItemFromDatabase",
                    "com.android.launcher3.model.data.ItemInfo",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!sSuppressMigration) return;
                                Object item = param.args[0];
                                if (item == null) return;
                                int container = XposedHelpers.getIntField(item, "container");
                                int itemId = XposedHelpers.getIntField(item, "id");
                                boolean ours = (itemId >= 0)
                                        && (sMovedIds.contains(itemId) || sMoveQueue.contains(itemId));
                                if (container != CONTAINER_DESKTOP
                                        && !(container == CONTAINER_HOTSEAT && ours)) return;
                                if (relocateItemToFreeCell(param.thisObject, item)) {
                                    param.setResult(null);
                                    Log.d(TAG, "bind-collision averted: id=" + itemId
                                            + " pkg=" + packageNameOf(item) + " relocated instead of deleted");
                                }
                            } catch (Throwable t) {
                                Log.d(TAG, "deleteItemFromDatabase hook fail: " + t.getMessage());
                            }
                        }
                    });
            Log.d(TAG, "hook deleteItemFromDatabase ok");
        } catch (Throwable t) {
            Log.d(TAG, "hook deleteItemFromDatabase failed: " + t.getMessage());
        }
    }

    // 【orig HotseatCountHook.java:352-445】changeDockCount：缩小先入队搬移、后写数量；放大先开闸写数量再 reload
    public static void changeDockCount(final Context ctx, final int newCountRaw) {
        final int newCount = clamp(newCountRaw);
        try {
            Object idp = getIdp(ctx);
            if (idp == null) {
                Log.d(TAG, "changeDockCount: idp null");
                return;
            }
            int oldCount = clamp(XposedHelpers.getIntField(idp, "numHotseatIcons"));
            if (oldCount == newCount) return;

            // 开闸：整个 dock 变更窗口（move + 后续所有 forceReload）内抑制网格迁移，
            // 否则 forceReload 的 LoaderTask 会因 numHotseatIcons 与 pref 不等触发迁移，把已搬图标写回 dock。
            sSuppressMigration = true;

            // 缩小：把被裁掉的 dock 图标真正搬到 workspace。
            // 复用“用户把图标从 dock 拖回桌面”的落库逻辑：拿在册真实 ItemInfo，
            // 用 ModelWriter.moveItemInDatabase 把 container 从 -101 改成 -100 落到桌面空格。
            // 不再 new AppInfo 走 AddWorkspaceItemsTask——那条路对系统应用（chrome）会丢。
            //   ① 收集溢出项(此时 DB/itemsIdMap 完好，拿到真实 ItemInfo)
            //   ② 改数量
            //   ③ moveItemInDatabase 把每项搬到桌面空格（同拖拽；itemsIdMap 尚完好，过 checkItemInfoLocked 校验）
            //   ④ forceReload 按新数量重建 dock + 显示桌面新增项
            if (newCount < oldCount) {
                Overflow overflow = collectOverflowHotseat(newCount);
                if (overflow == null) {
                    Log.d(TAG, "changeDockCount: collect null, ABORT");
                    return;
                }
                // 【先搬后缩】本轮根因修复：绝不在搬走溢出项之前写小 numHotseatIcons。
                // 旧逻辑先写小再 reload，此时溢出项 container 仍为 -101 赖在 dock，bindItems
                // 按新容量摆不下 → Launcher.smali:3450 "Collision while binding" 分支把它删库
                // （chrome 正是这样丢的，日志标签 "Launcher" 不在 Dock tag 内故此前一直没看见）。
                // 现在：只入队，numHotseatIcons 的写入推迟到 worker 把全部溢出项搬到桌面并
                // DB 校验 -100 落库之后（见 drainCompleteReloadAndVerify），reload 只发一次，
                // 且 reload 时 dock 恰好只剩 targetDock 个，bindItems 无溢出可裁、无碰撞可删。
                sTargetDockCount = newCount;
                sAppCtx = ctx.getApplicationContext();
                // 按 id 去重入队：已搬过(sMovedIds)或已在队列的不重复入队。
                int enqueued = 0;
                synchronized (sWorkerLock) {
                    for (Integer id : overflow.ids) {
                        if (id == null || id < 0) continue;
                        if (sMovedIds.contains(id) || sMoveQueue.contains(id)) continue;
                        sMoveQueue.add(id);
                        enqueued++;
                    }
                }
                if (enqueued == 0 && sMoveQueue.isEmpty()) {
                    // 没有真正可搬的溢出（dock 实际数已 ≤ newCount，或已被前次 onChange 搬完）。
                    // 【补洞】此前这里只 forceReload 不写 numHotseatIcons → 容量停在旧值、dock 不缩，
                    // 正是“缩小了数量但 dock 图标依然没缩”的落点（日志 overflow ids=0 → dock resized only 反复出现）。
                    // 此刻 DB 里 dock 项已 ≤ newCount、无 move 待提交：写小容量后 bindItems 无溢出可裁、
                    // 无碰撞可删（BgDataModel.addItem 加载期零裁剪 + Launcher.bindItems:3424-3450 仅碰撞才删），
                    // 故先写容量再 reload 是安全的，dock 会真正缩到 newCount。
                    try {
                        XposedHelpers.setIntField(idp, "numHotseatIcons", newCount);
                        sTargetDockCount = newCount;
                    } catch (Throwable t) {
                        Log.d(TAG, "set numHotseatIcons (no-overflow) failed: " + t.getMessage());
                    }
                    // 此时无任何 move 待提交，reload 不会与写库抢跑，直接同步 reload。
                    forceReload(ctx);
                    Log.d(TAG, "changeDockCount: " + oldCount + " -> " + newCount
                            + ", no new overflow, dock resized to " + newCount);
                    return;
                }
                Log.d(TAG, "changeDockCount: " + oldCount + " -> " + newCount
                        + ", enqueued " + enqueued + " pkg(s) pkgs=" + pkgListOf(overflow.infos)
                        + ", queue=" + sMoveQueue);
                startWorkerIfNeeded();
                synchronized (sWorkerLock) { sWorkerLock.notifyAll(); }
                return;
            }

            // 放大方向本轮不处理（空槽留空，不重铺）
            XposedHelpers.setIntField(idp, "numHotseatIcons", newCount);
            sSuppressMigration = true; // 放大也会令 numHotseatIcons 与 pref 不等 → 抑制迁移防回捞
            forceReload(ctx);
            Log.d(TAG, "changeDockCount: " + oldCount + " -> " + newCount);
            // 给异步 LoaderTask 一个提交窗口后再放开闸，避免合法网格迁移被长期吞掉
            final Context relCtx = ctx.getApplicationContext();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    // 若期间又进入缩放窗口则不开闸
                    if (!sMoveQueue.isEmpty()) return;
                    sSuppressMigration = false;
                    Log.d(TAG, "enlarge: migration suppress OFF");
                }
            }, 800);
        } catch (Throwable t) {
            Log.d(TAG, "changeDockCount failed: " + t.getMessage());
        }
    }

    // 【orig HotseatCountHook.java:447-455】Overflow 内部类
    /** 溢出项载体：从 dock 搬走的那批图标的 id（删 dock 用）、包名（日志用）与在册真实 ItemInfo（搬桌面用） */
    private static final class Overflow {
        final ArrayList<Integer> ids = new ArrayList<>();
        final ArrayList<String> pkgs = new ArrayList<>();
        final ArrayList<Object> infos = new ArrayList<>();
    }

    // 【orig HotseatCountHook.java:459-552】collectOverflowHotseat：收集 container=-101 溢出项 + sMovedIds 陈旧标记自愈
    // ①只收集：遍历 itemsIdMap 取 container==-101 的 hotseat 项，按 rank+cellX 排序后取末 (size-newCount) 个
    private static Overflow collectOverflowHotseat(int newCount) {
        Overflow result = new Overflow();
        try {
            Object launcher = getLauncher();
            if (launcher == null) { Log.d(TAG, "collect: launcher null"); return null; }
            Object model = XposedHelpers.getObjectField(launcher, "mModel");
            if (model == null) { Log.d(TAG, "collect: model null"); return null; }

            ArrayList<Object> hotseatItems = new ArrayList<>();
            int totalScanned = 0;
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) { Log.d(TAG, "collect: itemsIdMap not Iterable"); return null; }
                for (Object item : (Iterable<?>) itemsIdMap) {
                    totalScanned++;
                    try {
                        if (XposedHelpers.getIntField(item, "container") == CONTAINER_HOTSEAT) {
                            hotseatItems.add(item);
                        }
                    } catch (Throwable ignored) {}
                }
            }
            StringBuilder dbg = new StringBuilder();
            for (Object it : hotseatItems) {
                int id = -1, rank = -1, cx = -1, cy = -1;
                try { id = XposedHelpers.getIntField(it, "id"); } catch (Throwable ignored) {}
                try { rank = XposedHelpers.getIntField(it, "rank"); } catch (Throwable ignored) {}
                try { cx = XposedHelpers.getIntField(it, "cellX"); } catch (Throwable ignored) {}
                try { cy = XposedHelpers.getIntField(it, "cellY"); } catch (Throwable ignored) {}
                dbg.append("[id=").append(id).append(" rank=").append(rank)
                        .append(" cellX=").append(cx).append(" cellY=").append(cy).append("]");
            }
            Log.d(TAG, "collect: scanned=" + totalScanned
                    + " hotseatTotal=" + hotseatItems.size() + " -> " + dbg);

            // 【自愈·根治错乱】凡当前在 dock(container==-101) 的项，一律不是“已搬”，清掉陈旧 sMovedIds 标记。
            // 必须对「全部 dock 项」做，不能只清溢出尾项：用户缩小→放大→把新图标拖回 dock 后再缩小时，
            // 保留项( index<newCount ) 若残留旧“已搬”标记(缩到0时留下的)，会让 pre-verify 误判为“漏搬”
            // 而把它们又搬走 → dock 被搬空、错乱。放在 no-overflow 早退之前，保证无溢出路径也自愈。
            for (Object it : hotseatItems) {
                int itemId = -1;
                try { itemId = XposedHelpers.getIntField(it, "id"); } catch (Throwable ignored) {}
                if (itemId >= 0 && sMovedIds.contains(itemId)) {
                    sMovedIds.remove(itemId);
                    Log.d(TAG, "collect: in-dock item clear stale moved mark id=" + itemId
                            + " pkg=" + packageNameOf(it));
                }
            }

            if (hotseatItems.size() <= newCount) {
                Log.d(TAG, "collect: hotseat " + hotseatItems.size() + " <= newCount " + newCount + ", no overflow");
                return result; // 空 ids → 调用方据此放弃
            }

            java.util.Collections.sort(hotseatItems, new java.util.Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    int ra = 0, rb = 0, xa = 0, xb = 0;
                    try { ra = XposedHelpers.getIntField(a, "rank"); } catch (Throwable ignored) {}
                    try { rb = XposedHelpers.getIntField(b, "rank"); } catch (Throwable ignored) {}
                    if (ra != rb) return ra - rb;
                    try { xa = XposedHelpers.getIntField(a, "cellX"); } catch (Throwable ignored) {}
                    try { xb = XposedHelpers.getIntField(b, "cellX"); } catch (Throwable ignored) {}
                    return xa - xb;
                }
            });
            for (int i = newCount; i < hotseatItems.size(); i++) {
                Object item = hotseatItems.get(i);
                int itemId = -1;
                try { itemId = XposedHelpers.getIntField(item, "id"); } catch (Throwable ignored) {}
                // 【自愈·本轮根因修复】该 id 此刻就在 dock(container==-101)：若它在 sMovedIds 里，
                // 说明之前的"已搬"被 forceReload 写回了 dock（缩到 0 再放大 0→N 循环里复现），
                // 旧标记已过时，必须清除——否则下游入队去重(changeDockCount 第 325 行)与 worker
                // 去重会把它当"搬过了"跳过，导致 overflow 判空、dock 缩不下去。
                // 日志实锤：hotseatTotal=4 却 "skip already-moved id=5" → overflow ids=0 →
                // "no new overflow, dock resized only" → 数字是 3 但 dock 依旧 4 个。
                // 溢出只由当前 dock 状态决定：按 rank 排序后末 (size-newCount) 个即溢出，不看历史标记。
                if (itemId >= 0 && sMovedIds.contains(itemId)) {
                    sMovedIds.remove(itemId);
                    Log.d(TAG, "collect: re-appear in dock, clear stale moved mark id=" + itemId
                            + " pkg=" + packageNameOf(item));
                }
                String pkg = packageNameOf(item);
                if (itemId >= 0) result.ids.add(itemId);
                if (pkg != null && !pkg.isEmpty()) result.pkgs.add(pkg);
                result.infos.add(item); // 在册真实 ItemInfo，供 moveItemInDatabase 复用拖拽落库
            }
            Log.d(TAG, "collect: overflow ids=" + result.ids.size() + " pkgs=" + result.pkgs.size());
        } catch (Throwable t) {
            Log.d(TAG, "collectOverflowHotseat failed: " + t.getMessage());
            return null;
        }
        return result;
    }

    // 【orig HotseatCountHook.java:631-688】startWorkerIfNeeded / workerLoop：单线程串行搬迁
    /**
     * @return 真实成功搬到桌面的数量（供调用方打准确日志，不再无条件按入参计数）
     */
    /**
     * 启动唯一搬迁 worker 线程（幂等，只启一次）。整个生命周期只有一个 worker，
     * changeDockCount 只往 sMoveQueue 入队并 notify，绝不 new 第二个线程 → 无并发。
     */
    private static void startWorkerIfNeeded() {
        if (sWorker != null && sWorker.isAlive()) return;
        synchronized (sWorkerLock) {
            if (sWorker != null && sWorker.isAlive()) return;
            sWorkerStop = false;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { workerLoop(); }
            }, "dock-move-worker");
            t.setDaemon(true);
            sWorker = t;
            t.start();
        }
    }

    /**
     * 单线程自旋 worker：wait 等活 → 一次搬一个（自旋等提交）→ 队列空才 reload 一次 →
     * reload 后做 DB 校验，发现仍卡在 dock 的 id 重新入队再搬，直到收敛。稳定优先。
     */
    private static void workerLoop() {
        while (!sWorkerStop) {
            Integer id = null;
            synchronized (sWorkerLock) {
                while (sMoveQueue.isEmpty() && !sWorkerStop) {
                    try { sWorkerLock.wait(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
                while (!sMoveQueue.isEmpty()) {
                    Integer cand = sMoveQueue.peekFirst();
                    if (cand == null || sMovedIds.contains(cand)) { sMoveQueue.pollFirst(); continue; }
                    id = cand;
                    break;
                }
            }
            if (sWorkerStop) break;
            if (id == null) continue;

            boolean placed = processOne(id);
            synchronized (sWorkerLock) { sMoveQueue.pollFirst(); }
            if (!placed) {
                // 无空格等异常：短暂退避后继续（下轮会尝试开新页），不自旋死循环
                try { Thread.sleep(200); } catch (Throwable ignored) {}
            }

            // 队列空了：reload 一次 + DB 校验自愈
            boolean empty;
            synchronized (sWorkerLock) { empty = sMoveQueue.isEmpty(); }
            if (empty) {
                drainCompleteReloadAndVerify();
            }
        }
        Log.d(TAG, "worker: exit");
    }

    // 【orig HotseatCountHook.java:690-736】processOne
    /** 搬单个 id：解析在册 ItemInfo → moveOne → 自旋等 container 真变 -100 落库。返回是否成功落桌面 */
    private static boolean processOne(int id) {
        try {
            Object launcher = getLauncher();
            if (launcher == null) { Log.d(TAG, "worker: launcher null"); return false; }
            Object model = XposedHelpers.getObjectField(launcher, "mModel");
            if (model == null) { Log.d(TAG, "worker: model null"); return false; }
            final Object fModel = model;
            Object writer = XposedHelpers.callMethod(launcher, "getModelWriter");
            if (writer == null) writer = XposedHelpers.callMethod(model, "getWriter", false, false);
            Object idp = getIdp(null);
            int cols = 5, rows = 4;
            if (idp != null) {
                try { cols = XposedHelpers.getIntField(idp, "numColumns"); } catch (Throwable ignored) {}
                try { rows = XposedHelpers.getIntField(idp, "numRows"); } catch (Throwable ignored) {}
            }
            Object workspace = XposedHelpers.callMethod(launcher, "getWorkspace");
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");

            Object info = resolveHotseatItem(model, id);
            if (info == null) {
                if (isDesktopItem(model, id)) { sMovedIds.add(id); return true; }
                return false;
            }
            boolean placed = moveOne(info, writer, workspace, bgDataModel, cols, rows);
            if (placed) {
                // 方案2（主）：自旋等写库真正“落盘”——直接查 Favorites 表该 id 的 container 列，
                // 确认 DB 里已是 -100 才算完成信号。内存 itemsIdMap.container 会被 ModelWriter
                // 入队前即时改掉、不可信（曾致 waitForCommit 秒过、reload 又读回 -101 旧行）。
                boolean committed = waitForCommitDb(model, sAppCtx, id, 3000);
                if (committed) {
                    sMovedIds.add(id);
                    Log.d(TAG, "worker: moved id=" + id + " committed(-100, db-verified)");
                } else {
                    // DB 3s 仍未落盘：不标 sMovedIds，直接返回 false 让上层重新入队再搬，
                    // 绝不在未落盘时就放行去 reload（这是 chrome/dialer 复活的真因）。
                    Log.d(TAG, "worker: id=" + id + " move returned but DB not -100, will retry");
                }
                return committed;
            }
            Log.d(TAG, "worker: no free cell for id=" + id);
            return false;
        } catch (Throwable t) {
            Log.d(TAG, "processOne failed id=" + id + ": " + t.getMessage());
            return false;
        }
    }

    // 【orig HotseatCountHook.java:738-828】drainCompleteReloadAndVerify：rebound 前置校验 + 写 numHotseatIcons + forceReload + DB 校验收敛
    /**
     * 队列空后唯一 reload 点 + DB 校验自愈：forceReload 会重读 DB 重建 dock。若某“已搬”id
     * 仍卡在 dock（container=-101，说明 move 未真正落库被读回），把它从 sMovedIds 移除并重新
     * 入队， worker 会再搬一轮。最多重试若干轮，避免极端情况下死循环。稳定优先于性能。
     */
    private static void drainCompleteReloadAndVerify() {
        Context ctx = sAppCtx;
        if (ctx == null) return;
        Object launcher = getLauncher();
        Object model = launcher == null ? null : XposedHelpers.getObjectField(launcher, "mModel");

        // ===== 方案1（兜底）：reload 前先“数 -101 条数”，不达标绝不 reload =====
        // 防 worker 提前报完成（曾致 queueLeft=1/2 却 drain-complete，dialer/messaging 压根没 move）。
        int reboundPre = 0;
        try {
            java.util.Set<Integer> hotseatNow = hotseatIdSet(model);
            // 仍卡在 dock 的“已搬”id = 陈旧标记(用户拖回/reload 写回)，只清标记，不在此重搬、也不从
            // hotseatNow 移除。是否真需要补搬，统一交给下面“dock 数 > target”的循环判定——
            // 否则会把本该保留在 dock 的图标误当漏搬搬走（缩小→放大→拖新图标进 dock→再缩小 时复现：
            // 保留项 1/2/3/4 因残留标记被全搬空，dock 变 0 的错乱真身）。
            for (Integer doneId : new java.util.ArrayList<Integer>(sMovedIds)) {
                if (hotseatNow.contains(doneId)) {
                    sMovedIds.remove(doneId);
                    Log.d(TAG, "pre-verify: id=" + doneId + " in dock, clear stale mark (not re-move)");
                }
            }
            // dock 实际条数仍 > targetDock，剩下的 = 漏搬项（既没搬过也不在队列）→ 补入队
            while (hotseatNow.size() > sTargetDockCount && sTargetDockCount >= 0) {
                int extra = hotseatNow.iterator().next();
                hotseatNow.remove(extra);
                if (extra >= 0 && !sMovedIds.contains(extra)) {
                    synchronized (sWorkerLock) {
                        if (!sMoveQueue.contains(extra)) sMoveQueue.add(extra);
                    }
                    reboundPre++;
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "pre-verify failed: " + t.getMessage());
        }
        if (reboundPre > 0) {
            // 有漏搬项被重新入队：跳过本次 reload，让 worker 继续搬，搬完再进来校验，直到收敛
            Log.d(TAG, "worker: pre-verify rebound=" + reboundPre + ", skip reload, keep draining");
            return;
        }

        // ===== 队列真空且 dock 条数已达标，才 reload 唯一一次 =====
        // 【先搬后缩】此刻所有溢出项已搬到桌面并 DB 校验 -100 落库、dock 里恰好剩 targetDock 个，
        // 才把 numHotseatIcons 写小（此前一直保持旧值，任何中途 reload 都不会裁掉未搬的溢出项）。
        try {
            Object idp = getIdp(ctx);
            if (idp != null && sTargetDockCount >= 0) {
                XposedHelpers.setIntField(idp, "numHotseatIcons", sTargetDockCount);
                Log.d(TAG, "worker: numHotseatIcons -> " + sTargetDockCount + " (after all moved)");
            }
        } catch (Throwable t) {
            Log.d(TAG, "set numHotseatIcons failed: " + t.getMessage());
        }
        try { Thread.sleep(200); } catch (Throwable ignored) {} // 给 MODEL_EXECUTOR 写库留提交窗口
        forceReload(ctx);
        try { Thread.sleep(300); } catch (Throwable ignored) {} // 等 reload 重绑完成再校验

        // ===== 方案2（主）：reload 后按 DB 逐 id 校验，识破“内存 -100、DB -101”假提交 =====
        int rebounded = 0;
        try {
            if (model != null) {
                for (Integer doneId : new java.util.ArrayList<Integer>(sMovedIds)) {
                    // 内存仍在 dock 或 DB 里仍非 -100，都算没落盘
                    boolean inDockMem = resolveHotseatItem(model, doneId) != null;
                    boolean dbOk = isDesktopItemInDb(ctx, doneId);
                    if (inDockMem || !dbOk) {
                        sMovedIds.remove(doneId);
                        synchronized (sWorkerLock) {
                            if (!sMoveQueue.contains(doneId)) sMoveQueue.add(doneId);
                        }
                        rebounded++;
                        Log.d(TAG, "verify: id=" + doneId + " rebound (memDock=" + inDockMem + ", dbOk=" + dbOk + ")");
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "verify failed: " + t.getMessage());
        }
        Log.d(TAG, "worker: drain-complete reload done, rebounded=" + rebounded
                + " queueLeft=" + sMoveQueue.size() + " targetDock=" + sTargetDockCount);
        // 全收敛（无回弹且队列空）才关闸；否则保持抑制，worker 下一轮还会 reload。
        if (rebounded == 0 && sMoveQueue.isEmpty()) {
            sSuppressMigration = false;
            Log.d(TAG, "worker: migration suppress OFF (converged)");
        }
    }

    // 【orig HotseatCountHook.java:830-851】resolveHotseatItem
    /** 从当前 itemsIdMap 取 id 对应、container 仍为 -101 的在册 ItemInfo；找不到返回 null */
    private static Object resolveHotseatItem(Object model, int id) {
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            if (bgDataModel == null) return null;
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return null;
                for (Object it : (Iterable<?>) itemsIdMap) {
                    try {
                        if (XposedHelpers.getIntField(it, "id") == id
                                && XposedHelpers.getIntField(it, "container") == CONTAINER_HOTSEAT) {
                            return it;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** id 对应项是否已落到桌面（container==-100） */

    // 【orig HotseatCountHook.java:852-868】isDesktopItem
    private static boolean isDesktopItem(Object model, int id) {
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            if (bgDataModel == null) return false;
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return false;
                for (Object it : (Iterable<?>) itemsIdMap) {
                    try {
                        if (XposedHelpers.getIntField(it, "id") == id
                                && XposedHelpers.getIntField(it, "container") == CONTAINER_DESKTOP) return true;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // 【orig HotseatCountHook.java:886-910】isDesktopItemInDb
    // 方案2 核心：直接查 LauncherSettings.Favorites 表该 _id 的 container 列，确认 DB 里已落盘成 -100。
    // 与 waitForCommit（读内存 itemsIdMap）不同，这里读的是 reload/startLoader 真正重读的那份 DB，
    // 因此能识破“内存已 -100、DB 还是 -101”的假提交。provider 是 Launcher 自身 authority，同进程自查询无权限问题。
    private static boolean isDesktopItemInDb(Context ctx, int id) {
        if (ctx == null || id < 0) return false;
        android.database.Cursor c = null;
        try {
            ClassLoader cl = ctx.getClassLoader();
            Class<?> favCls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherSettings$Favorites", cl);
            Object uri = XposedHelpers.getStaticObjectField(favCls, "CONTENT_URI");
            if (!(uri instanceof Uri)) { Log.d(TAG, "isDesktopItemInDb: no CONTENT_URI"); return false; }
            // 列名常量：LauncherSettings.Favorites._ID="_id" / .CONTAINER="container"（固定区 smali 已核对）
            String[] proj = new String[]{"container"};
            c = ctx.getContentResolver().query((Uri) uri, proj, "_id=?",
                    new String[]{String.valueOf(id)}, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex("container");
                if (idx >= 0) return c.getInt(idx) == CONTAINER_DESKTOP;
            }
        } catch (Throwable t) {
            Log.d(TAG, "isDesktopItemInDb fail id=" + id + ": " + t.getMessage());
        } finally {
            if (c != null) { try { c.close(); } catch (Throwable ignored) {} }
        }
        return false;
    }


    // 【orig HotseatCountHook.java:912-920】waitForCommitDb
    private static boolean waitForCommitDb(Object model, Context ctx, int id, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isDesktopItemInDb(ctx, id)) return true;
            try { Thread.sleep(50); } catch (Throwable ignored) {}
        }
        Log.d(TAG, "waitForCommitDb: timeout id=" + id + " (DB not -100 yet)");
        return false;
    }

    // 【orig HotseatCountHook.java:923-943】hotseatIdSet
    private static java.util.Set<Integer> hotseatIdSet(Object model) {
        java.util.Set<Integer> set = new java.util.HashSet<Integer>();
        if (model == null) return set;
        try {
            Object bgDataModel = XposedHelpers.getObjectField(model, "mBgDataModel");
            if (bgDataModel == null) return set;
            synchronized (bgDataModel) {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (!(itemsIdMap instanceof Iterable)) return set;
                for (Object it : (Iterable<?>) itemsIdMap) {
                    try {
                        if (XposedHelpers.getIntField(it, "container") == CONTAINER_HOTSEAT) {
                            int id = XposedHelpers.getIntField(it, "id");
                            if (id >= 0) set.add(id);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return set;
    }

    // 【orig HotseatCountHook.java:946-973】moveOne
    private static boolean moveOne(Object info, Object writer, Object workspace,
                                   Object bgDataModel, int cols, int rows) {
        boolean placed = false;
        // 方案B：DB 全表占用快照（container==-100），从源头避免落在已占格。
        // 内存 itemsIdMap 跨会话/异步写库窗口可能看不到刚落盘的桌面项（曾致 dialer 覆盖
        // chrome 已占的 (1,1)，bindItems 碰撞删除把 chrome 从 DB 干掉）。查库取并集最稳。
        java.util.Map<Integer, java.util.HashSet<String>> dbOcc = dbOccupiedAll(sAppCtx);
        try {
            int pageCount = screenOrderSize(workspace);
            for (int idx = 0; idx < pageCount && !placed; idx++) {
                int scr = screenIdAt(workspace, idx);
                if (scr < 0) continue;
                java.util.HashSet<String> occupied = occupiedOnScreen(bgDataModel, scr);
                java.util.HashSet<String> dbSet = dbOcc.get(scr);
                if (dbSet != null) occupied.addAll(dbSet);
                int[] cell = findFreeCell(occupied, cols, rows);
                if (cell == null) continue;
                placed = tryMove(writer, info, scr, cell[0], cell[1]);
            }
            if (!placed && ensureNewScreen(workspace)) {
                int scr = screenIdAt(workspace, 0);
                placed = tryMove(writer, info, scr, 0, 0);
            }
        } catch (Throwable t) {
            Log.d(TAG, "moveOne failed: " + t.getMessage());
        }
        return placed;
    }

    /** 把一个 dock 项真正搬进桌面空格：复用 ModelWriter.moveItemInDatabase（-101→-100，与拖拽落库同一句）。
     *  成功即登记 sAllocatedCells（key 格式 "scr:cx:cy"，与 occupiedOnScreen 解析、cellKey 三参重载一致），
     *  防连续缩容时 async 提交前撞同一格。 */
    private static boolean tryMove(Object writer, Object info, int scr, int cx, int cy) {
        try {
            XposedHelpers.callMethod(writer, "moveItemInDatabase",
                    info, CONTAINER_DESKTOP, scr, cx, cy);
            synchronized (sAllocatedCells) {
                sAllocatedCells.add(cellKey(scr, cx, cy));
            }
            Log.d(TAG, "move: id=" + safeId(info) + " -> screen " + scr + " (" + cx + "," + cy + ")");
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "tryMove fail scr=" + scr + " cell=" + cx + "," + cy + ": " + t.getMessage());
            return false;
        }
    }

    private static int safeId(Object info) {
        try { return XposedHelpers.getIntField(info, "id"); } catch (Throwable t) { return -999; }
    }

    // 【orig HotseatCountHook.java:980-1015】dbOccupiedAll
    private static java.util.Map<Integer, java.util.HashSet<String>> dbOccupiedAll(Context ctx) {
        java.util.Map<Integer, java.util.HashSet<String>> map =
                new java.util.HashMap<Integer, java.util.HashSet<String>>();
        if (ctx == null) return map;
        android.database.Cursor c = null;
        try {
            ClassLoader cl = ctx.getClassLoader();
            Class<?> favCls = XposedHelpers.findClass(
                    "com.android.launcher3.LauncherSettings$Favorites", cl);
            Object uri = XposedHelpers.getStaticObjectField(favCls, "CONTENT_URI");
            if (!(uri instanceof Uri)) return map;
            // 列常量：_ID / CONTAINER / SCREEN / CELLX / CELLY（固定区 smali 已核对）
            String[] proj = new String[]{"screen", "cellX", "cellY"};
            c = ctx.getContentResolver().query((Uri) uri, proj,
                    "container=?", new String[]{String.valueOf(CONTAINER_DESKTOP)}, null);
            if (c != null) {
                int iScreen = c.getColumnIndex("screen");
                int iCx = c.getColumnIndex("cellX");
                int iCy = c.getColumnIndex("cellY");
                while (c.moveToNext()) {
                    if (iScreen < 0 || iCx < 0 || iCy < 0) break;
                    int scr = c.getInt(iScreen);
                    int cx = c.getInt(iCx);
                    int cy = c.getInt(iCy);
                    java.util.HashSet<String> set = map.get(scr);
                    if (set == null) { set = new java.util.HashSet<String>(); map.put(scr, set); }
                    set.add(cx + ":" + cy);
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "dbOccupiedAll fail: " + t.getMessage());
        } finally {
            if (c != null) { try { c.close(); } catch (Throwable ignored) {} }
        }
        return map;
    }

    // 【orig HotseatCountHook.java:1018-1028】screenOrderSize
    private static int screenOrderSize(Object workspace) {
        if (workspace == null) return 0;
        try {
            Object order = XposedHelpers.getObjectField(workspace, "mScreenOrder");
            if (order != null) {
                Object r = XposedHelpers.callMethod(order, "size");
                return (r instanceof Integer) ? (Integer) r : 0;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    // 【orig HotseatCountHook.java:1031-1041】screenIdAt
    private static int screenIdAt(Object workspace, int idx) {
        if (workspace == null) return -1;
        try {
            Object order = XposedHelpers.getObjectField(workspace, "mScreenOrder");
            if (order != null) {
                Object r = XposedHelpers.callMethod(order, "get", idx);
                return (r instanceof Integer) ? (Integer) r : -1;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    // 【orig HotseatCountHook.java:1044-1054】ensureNewScreen
    private static boolean ensureNewScreen(Object workspace) {
        if (workspace == null) return false;
        try {
            XposedHelpers.callMethod(workspace, "insertNewWorkspaceScreenBeforeEmptyScreen", 0);
            Log.d(TAG, "move: inserted new empty screen");
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "move: insert screen fail " + t.getMessage());
            return false;
        }
    }

    // 【orig HotseatCountHook.java:1071-1105】occupiedOnScreen
    private static java.util.HashSet<String> occupiedOnScreen(Object bgDataModel, int scr) {
        java.util.HashSet<String> occupied = new java.util.HashSet<>();
        if (bgDataModel == null) return occupied;
        synchronized (bgDataModel) {
            try {
                Object itemsIdMap = XposedHelpers.getObjectField(bgDataModel, "itemsIdMap");
                if (itemsIdMap instanceof Iterable) {
                    for (Object it : (Iterable<?>) itemsIdMap) {
                        try {
                            if (XposedHelpers.getIntField(it, "container") == CONTAINER_DESKTOP
                                    && XposedHelpers.getIntField(it, "screenId") == scr) {
                                occupied.add(XposedHelpers.getIntField(it, "cellX") + ":"
                                        + XposedHelpers.getIntField(it, "cellY"));
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
        // 叠加本进程已 move 但 DB/reload 尚未反映的格位，防止连续缩容撞格。
        // 账本条目格式必须与 findFreeCell 一致（cellX,cellY 逗号），否则占用判定永远命中不到。
        synchronized (sAllocatedCells) {
            for (String key : sAllocatedCells) {
                int c = key.indexOf(':');
                if (c > 0) {
                    try {
                        if (Integer.parseInt(key.substring(0, c)) == scr) {
                            occupied.add(key.substring(c + 1)); // "cx:cy"
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        return occupied;
    }

    // 【orig HotseatCountHook.java:1108-1115】findFreeCell
    private static int[] findFreeCell(java.util.HashSet<String> occupied, int cols, int rows) {
        for (int y = 0; y < rows; y++) {
            for (int x = 0; x < cols; x++) {
                if (!occupied.contains(cellKey(x, y))) return new int[]{x, y};
            }
        }
        return null;
    }

    // 【orig HotseatCountHook.java:1118-1119】cellKey 两重载
    private static String cellKey(int cx, int cy) { return cx + ":" + cy; }
    private static String cellKey(int scr, int cx, int cy) { return scr + ":" + cx + ":" + cy; }

    // 【orig HotseatCountHook.java:1121-1125】pkgListOf
    private static String pkgListOf(ArrayList<Object> infos) {
        StringBuilder sb = new StringBuilder("[");
        for (Object i : infos) sb.append(packageNameOf(i)).append(',');
        return sb.append(']').toString();
    }

    // 【orig HotseatCountHook.java:1127-1143】makeItemIdsMatcher
    /** 用 id 列表构造 ItemInfoMatcher（与 WorkspaceFillerHook.makeItemIdsMatcher 同款符号） */
    private static Object makeItemIdsMatcher(ArrayList<Integer> ids, ClassLoader cl) {
        try {
            Class<?> mapCls = XposedHelpers.findClass(
                    "com.android.launcher3.util.IntSparseArrayMap", cl);
            Object map = XposedHelpers.newInstance(mapCls);
            for (int id : ids) {
                XposedHelpers.callMethod(map, "put", id, Boolean.TRUE);
            }
            Class<?> matcherCls = XposedHelpers.findClass(
                    "com.android.launcher3.util.ItemInfoMatcher", cl);
            return XposedHelpers.callStaticMethod(matcherCls, "ofItemIds", map, Boolean.FALSE);
        } catch (Throwable t) {
            Log.d(TAG, "makeItemIdsMatcher fail: " + t.getMessage());
            return null;
        }
    }

    // 【orig HotseatCountHook.java:1145-1165】notifyUiRemove
    /** 通知 UI 移除被删项（与 WorkspaceFillerHook.notifyUiRemove 同款符号：getCallbacks + bindWorkspaceComponentsRemoved + runOnUiThread） */
    private static void notifyUiRemove(final Object launcher, final Object model, final Object matcher) {
        try {
            Runnable r = new Runnable() {
                @Override public void run() {
                    try {
                        Object[] callbacks = (Object[]) XposedHelpers.callMethod(model, "getCallbacks");
                        for (Object cb : callbacks) {
                            XposedHelpers.callMethod(cb, "bindWorkspaceComponentsRemoved", matcher);
                        }
                        Log.d(TAG, "migrate: UI removed notified");
                    } catch (Throwable t) {
                        Log.d(TAG, "migrate: notify ui fail " + t.getMessage());
                    }
                }
            };
            XposedHelpers.callMethod(launcher, "runOnUiThread", r);
        } catch (Throwable t) {
            Log.d(TAG, "notifyUiRemove fail: " + t.getMessage());
        }
    }

    // 【orig HotseatCountHook.java:1167-1181】packageNameOf
    /** 取 ItemInfo/AppInfo 的包名：走 getTargetComponent()（ItemInfo.smali:254 已核对），退回 getTargetPackage()。 */
    private static String packageNameOf(Object item) {
        if (item == null) return null;
        Object comp = null;
        try { comp = XposedHelpers.callMethod(item, "getTargetComponent"); } catch (Throwable ignored) {}
        if (comp instanceof android.content.ComponentName) {
            String pkg = ((android.content.ComponentName) comp).getPackageName();
            if (pkg != null && !pkg.isEmpty()) return pkg;
        }
        try {
            String pkg = (String) XposedHelpers.callMethod(item, "getTargetPackage");
            if (pkg != null && !pkg.isEmpty()) return pkg;
        } catch (Throwable ignored) {}
        return null;
    }

    // 【orig HotseatCountHook.java:1183-1197】forceReload
    private static void forceReload(Context ctx) {
        try {
            Object launcher = getLauncher();
            Object model = null;
            if (launcher != null) {
                model = XposedHelpers.getObjectField(launcher, "mModel");
            }
            if (model != null) {
                XposedHelpers.callMethod(model, "forceReload");
                Log.d(TAG, "forceReload triggered");
            }
        } catch (Throwable t) {
            Log.d(TAG, "forceReload failed: " + t.getMessage());
        }
    }

    // 【orig HotseatCountHook.java:1225-1245】getIdp
    private static Object getIdp(Context ctx) {
        Object idp = sIdpRef.get();
        if (idp != null) return idp;
        if (ctx == null) return null;
        try {
            Class<?> idpCls = ctx.getClassLoader() != null
                    ? ctx.getClassLoader().loadClass("com.android.launcher3.InvariantDeviceProfile")
                    : Class.forName("com.android.launcher3.InvariantDeviceProfile");
            Object inst = XposedHelpers.getStaticObjectField(idpCls, "INSTANCE");
            if (inst != null) {
                idp = XposedHelpers.callMethod(inst, "get", ctx);
                if (idp != null) {
                    sIdpRef = new WeakReference<>(idp);
                    return idp;
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "getIdp failed: " + t.getMessage());
        }
        return null;
    }

    // 【orig HotseatCountHook.java:1247-1265】readCount
    private static int readCount(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            Cursor c = cr.query(CONTENT_URI, null, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int i = c.getColumnIndex(COL_DOCK_COUNT);
                        if (i >= 0) return clamp(c.getInt(i));
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "readCount failed: " + t.getMessage());
        }
        return DEFAULT_COUNT;
    }

    // 【orig HotseatCountHook.java:1267-1269】clamp
    private static int clamp(int v) {
        return Math.max(MIN_COUNT, Math.min(MAX_COUNT, v));
    }

    // 【orig HotseatCountHook.java:198-235】relocateItemToFreeCell（碰撞删除兜底重排）
    private static boolean relocateItemToFreeCell(Object writer, Object item) {
        try {
            Object launcher = getLauncher();
            if (launcher == null) return false;
            Object workspace = XposedHelpers.callMethod(launcher, "getWorkspace");
            Object idp = getIdp(null);
            int cols = 5, rows = 4;
            if (idp != null) {
                try { cols = XposedHelpers.getIntField(idp, "numColumns"); } catch (Throwable ignored) {}
                try { rows = XposedHelpers.getIntField(idp, "numRows"); } catch (Throwable ignored) {}
            }
            java.util.Map<Integer, java.util.HashSet<String>> dbOcc = dbOccupiedAll(sAppCtx);
            int pageCount = screenOrderSize(workspace);
            for (int idx = 0; idx < pageCount; idx++) {
                int scr = screenIdAt(workspace, idx);
                if (scr < 0) continue;
                java.util.HashSet<String> occupied = new java.util.HashSet<String>();
                java.util.HashSet<String> dbSet = dbOcc.get(scr);
                if (dbSet != null) occupied.addAll(dbSet);
                int[] cell = findFreeCell(occupied, cols, rows);
                if (cell == null) continue;
                XposedHelpers.callMethod(writer, "moveItemInDatabase",
                        item, CONTAINER_DESKTOP, scr, cell[0], cell[1]);
                Log.d(TAG, "relocate: -> screen " + scr + " (" + cell[0] + "," + cell[1] + ")");
                return true;
            }
            if (ensureNewScreen(workspace)) {
                int scr = screenIdAt(workspace, 0);
                XposedHelpers.callMethod(writer, "moveItemInDatabase",
                        item, CONTAINER_DESKTOP, scr, 0, 0);
                Log.d(TAG, "relocate: -> new screen " + scr + " (0,0)");
                return true;
            }
        } catch (Throwable t) {
            Log.d(TAG, "relocateItemToFreeCell fail: " + t.getMessage());
        }
        return false;
    }

    // 【orig HotseatCountHook.java:237-254】hookNeedsToMigrate
    private static void hookNeedsToMigrate(final XC_LoadPackage.LoadPackageParam lp, final String cls) {
        try {
            XposedHelpers.findAndHookMethod(cls, lp.classLoader, "needsToMigrate",
                    Context.class, "com.android.launcher3.InvariantDeviceProfile",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (sSuppressMigration) {
                                param.setResult(Boolean.FALSE); // 抑制迁移：判定“无需迁移”
                                Log.d(TAG, "needsToMigrate suppressed -> false (" + cls + ")");
                            }
                        }
                    });
            Log.d(TAG, "hook needsToMigrate ok: " + cls);
        } catch (Throwable t) {
            Log.d(TAG, "hook needsToMigrate failed (" + cls + "): " + t.getMessage());
        }
    }
}
