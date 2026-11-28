package com.phbz.crdroidhome71extension;

import android.graphics.Canvas;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 应用抽屉 / 手势 / Scrim / 三角绘制相关 Hook。
 *
 * v37 关键修复：
 *  1. 三角（drag handle）是 Drawable.draw 画的，不是 Canvas.drawPath/Line/RoundRect，
 *     原 Hook 6（Canvas 层）拦不住反而误杀 ShelfScrimView.drawBackground 的背景绘制，已移除。
 *  2. 三角首次出现的真实路径是 startDragHandleEducationAnim -> getOverlay().add(drawable)，
 *     overlay 绘制绕过 onDraw / drawDragHandle，新增对 startDragHandleEducationAnim 的拦截。
 *  3. 原 Hook 5b（ShelfScrimView.onDraw）移除，改为让 onDraw 完整跑：
 *     drawBackground 正常绘制、drawDragHandle 被 Hook 5 拦截。
 */
public class  AppDrawerHook {

    private static final String TAG = MainHook.TAG + "/AppDrawer";

    private static final String TOUCH =
            "com.android.launcher3.uioverrides.touchcontrollers.PortraitStatesTouchController";
    private static final String TOUCH_ALLAPPS =
            "com.android.launcher3.touch.AllAppsSwipeController";
    private static final String TOUCH_OVERVIEW_ALLAPPS =
            "com.android.launcher3.uioverrides.touchcontrollers.OverviewToAllAppsTouchController";
    private static final String ALLAPPS_TRANSITION =
            "com.android.launcher3.allapps.AllAppsTransitionController";
    private static final String STATE = "com.android.launcher3.LauncherState";
    private static final String SCRIM_VIEW = "com.android.launcher3.views.ScrimView";

    private static boolean firstSkip = true;
    private static boolean firstEduSkip = true;

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        final Class<?> stateCls;
        final Object allState;
        final Object normState;
        try {
            stateCls = XposedHelpers.findClass(STATE, lp.classLoader);
            allState = XposedHelpers.getStaticObjectField(stateCls, "ALL_APPS");
            normState = XposedHelpers.getStaticObjectField(stateCls, "NORMAL");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": resolve state fail " + t);
            return;
        }

        // Hook 1: 竖屏手势拦截
        try {
            XposedHelpers.findAndHookMethod(TOUCH, lp.classLoader, "getTargetState",
                    stateCls, boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (p.getResult() == allState) p.setResult(normState);
                        }
                    });
            XposedBridge.log(TAG + ": hook portrait drawer ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook portrait drawer fail " + t);
        }

        // Hook 2: 通用 AllAppsSwipeController
        try {
            XposedHelpers.findAndHookMethod(TOUCH_ALLAPPS, lp.classLoader, "getTargetState",
                    stateCls, boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (p.getResult() == allState) p.setResult(normState);
                        }
                    });
            XposedBridge.log(TAG + ": hook AllAppsSwipe ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook AllAppsSwipe fail " + t);
        }

        // Hook 3: 横屏 OverviewToAllAppsTouchController
        try {
            XposedHelpers.findAndHookMethod(TOUCH_OVERVIEW_ALLAPPS, lp.classLoader, "getTargetState",
                    stateCls, boolean.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (p.getResult() == allState) p.setResult(normState);
                        }
                    });
            XposedBridge.log(TAG + ": hook OverviewToAllApps ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook OverviewToAllApps fail " + t);
        }

        // Hook 4: 横屏兜底 AllAppsTransitionController.onDragStart
        try {
            XposedHelpers.findAndHookMethod(ALLAPPS_TRANSITION, lp.classLoader, "onDragStart",
                    boolean.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                Object launcher = XposedHelpers.getObjectField(p.thisObject, "mLauncher");
                                if (launcher == null) return;
                                boolean inAllApps = (boolean) XposedHelpers.callMethod(
                                        launcher, "isInState", allState);
                                if (!inAllApps) p.setResult(null);
                            } catch (Throwable ignored) {}
                        }
                    });
            XposedBridge.log(TAG + ": hook AllAppsTransition.onDragStart ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook AllAppsTransition.onDragStart fail " + t);
        }

        // Hook 5: 跳过 ScrimView.drawDragHandle（onDraw 路径的三角）
        // ShelfScrimView.onDraw 内部 drawDragHandle 也走这里，同样被拦截
        try {
            XposedHelpers.findAndHookMethod(SCRIM_VIEW, lp.classLoader, "drawDragHandle",
                    Canvas.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            p.setResult(null);
                            if (firstSkip) {
                                firstSkip = false;
                                XposedBridge.log(TAG + ": skip ScrimView.drawDragHandle");
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook ScrimView.drawDragHandle ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook ScrimView.drawDragHandle fail " + t);
        }

        // Hook 5c: 拦截 startDragHandleEducationAnim —— 首次上滑三角的根因
        // 该方法会 mDragHandle = null 并 getOverlay().add(drawable)，
        // overlay 绘制绕过 onDraw / drawDragHandle，Hook 5 拦不住，必须返回 false 阻止
        try {
            XposedHelpers.findAndHookMethod(SCRIM_VIEW, lp.classLoader,
                    "startDragHandleEducationAnim", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            p.setResult(false);
                            if (firstEduSkip) {
                                firstEduSkip = false;
                                XposedBridge.log(TAG + ": skip startDragHandleEducationAnim");
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook ScrimView.startDragHandleEducationAnim ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook ScrimView.startDragHandleEducationAnim fail " + t);
        }
    }
}