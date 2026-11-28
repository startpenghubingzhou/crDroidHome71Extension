package com.phbz.crdroidhome71extension;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    public static final String TAG = "crdroidhome71extension";
    public static final String VERSION = "v41-install-id";
    public static final String PKG = "com.android.launcher3";
    public static final String MODULE_PKG = "com.phbz.crdroidhome71extension";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;
        XposedBridge.log(TAG + ": module loaded " + VERSION);

        DbRedirectHook.install(lp);

        AppDrawerHook.install(lp);
        SettingsHook.install(lp);
        RemoveButtonHook.install(lp);
        WorkspaceFillerHook.install(lp);
        FirstRunOverlayHook.install(lp);
        SystemFolderHook.install(lp);
        FolderBlurHook.install(lp);
        MoveDockIconHelper.install(lp); // 迁移闸+碰撞兜底，须先于数量/隐藏
        HideDockHook.install(lp);
        HotseatCountHook.install(lp);
    }
}