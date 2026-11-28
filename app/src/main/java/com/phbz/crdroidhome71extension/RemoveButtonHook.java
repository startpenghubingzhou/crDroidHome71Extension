package com.phbz.crdroidhome71extension;

import android.view.View;
import android.view.ViewGroup;
import android.view.View.MeasureSpec;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class RemoveButtonHook {

    private static final String TAG = MainHook.TAG + "/RemoveButton";
    private static final String DELETE_DROP_TARGET = "com.android.launcher3.DeleteDropTarget";
    private static final String DROP_TARGET_BAR = "com.android.launcher3.DropTargetBar";
    private static final String ITEM_INFO = "com.android.launcher3.model.data.ItemInfo";

    private static final String CLS_WORKSPACE_ITEM =
            "com.android.launcher3.model.data.WorkspaceItemInfo";
    private static final String CLS_WIDGET_INFO =
            "com.android.launcher3.model.data.LauncherAppWidgetInfo";
    private static final String CLS_FOLDER_INFO =
            "com.android.launcher3.model.data.FolderInfo";

    private static boolean firstBlockLog = true;
    private static boolean firstUnknownLog = true;

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        installSupportsDrop(lp);
        installDropTargetBarGuard(lp);
    }

    /** 按 ItemInfo 类型区分是否允许拖拽删除（文件夹保持拦截，删文件夹会连带丢桌面图标） */
    private static void installSupportsDrop(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(
                    DELETE_DROP_TARGET, lp.classLoader, "supportsDrop",
                    ITEM_INFO, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                Object info = p.args[0];
                                if (info == null) { p.setResult(false); return; }
                                String cn = info.getClass().getName();

                                if (CLS_WIDGET_INFO.equals(cn)) return;

                                if (CLS_WORKSPACE_ITEM.equals(cn)
                                        || CLS_FOLDER_INFO.equals(cn)) {
                                    p.setResult(false);
                                    if (firstBlockLog) {
                                        firstBlockLog = false;
                                        XposedBridge.log(TAG + ": blocked kind=" + cn);
                                    }
                                    return;
                                }

                                if (firstUnknownLog) {
                                    firstUnknownLog = false;
                                    XposedBridge.log(TAG + ": blocked UNKNOWN class=" + cn);
                                }
                                p.setResult(false);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": supportsDrop hook error: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook DeleteDropTarget.supportsDrop ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook DeleteDropTarget.supportsDrop fail " + t);
        }
    }

    /**
     * 根治 DropTargetBar 除零崩溃（直接兜测量/布局主流程，不再依赖 getVisibleButtonsCount）。
     *
     * smali 分析（DropTargetBar.smali，mIsVertical == false 水平布局分支）：
     *  - onMeasure:145  invoke-direct getVisibleButtonsCount() -> v0
     *  - onMeasure:146  div-int v0, p1, v0          （p1 = widthSize）
     *  - onLayout:181   invoke-direct getVisibleButtonsCount() -> p1
     *  - onLayout:182   div-int/2addr p4, p1         （p4 = right-left）
     *
     * 拖文件夹时 supportsDrop 对 FolderInfo 返回 false → DeleteDropTarget 也 GONE
     * → 所有 ButtonDropTarget 都 GONE → getVisibleButtonsCount()==0 → 除零崩溃。
     *
     * 之前 hook getVisibleButtonsCount 返回 max(1,...) 在实机上没能拦住 146 行（日志显示
     * hook 已 ok 却仍崩同一行），故改为在 onMeasure / onLayout 入口直接判据：
     * 只要没有任何可见子按钮，就给 0 尺寸并阻断原方法，彻底跳过两处除法。
     * 判据只用 View 真实子视图状态（getChildCount + getVisibility），不经过私有方法。
     */
    private static void installDropTargetBarGuard(XC_LoadPackage.LoadPackageParam lp) {
        try {
            final Class<?> barCls = XposedHelpers.findClass(DROP_TARGET_BAR, lp.classLoader);

            // 兜 onMeasure：无可见按钮时给 0 尺寸并跳过原逻辑，避免 onMeasure:146 width/0
            XposedHelpers.findAndHookMethod(barCls, "onMeasure",
                    int.class, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                ViewGroup bar = (ViewGroup) p.thisObject;
                                int w = MeasureSpec.getSize((int) p.args[0]);
                                if (w == 0 || !hasVisibleChild(bar)) {
                                    // setMeasuredDimension 是 View 的 protected 方法，跨包需反射调用
                                    XposedHelpers.callMethod(bar, "setMeasuredDimension", 0, 0);
                                    p.setResult(null); // 阻断原 onMeasure，跳过除零
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": onMeasure guard error: " + t);
                            }
                        }
                    });

            // 兜 onLayout：无可见按钮时不布局，避免 onLayout:182 (right-left)/count 除零
            XposedHelpers.findAndHookMethod(barCls, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                ViewGroup bar = (ViewGroup) p.thisObject;
                                if (!hasVisibleChild(bar)) {
                                    p.setResult(null); // 无可见按钮直接返回，跳过除法
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": onLayout guard error: " + t);
                            }
                        }
                    });

            XposedBridge.log(TAG + ": hook DropTargetBar.onMeasure/onLayout ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook DropTargetBar guard fail " + t);
        }
    }

    private static boolean hasVisibleChild(ViewGroup bar) {
        int n = bar.getChildCount();
        for (int i = 0; i < n; i++) {
            View c = bar.getChildAt(i);
            if (c != null && c.getVisibility() != View.GONE) return true;
        }
        return false;
    }
}
