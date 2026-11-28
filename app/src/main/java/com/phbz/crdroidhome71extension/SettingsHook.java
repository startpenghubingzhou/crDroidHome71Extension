package com.phbz.crdroidhome71extension;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Bundle;
import android.os.UserHandle;
import android.text.TextUtils;

import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

@SuppressWarnings("deprecation")
public class SettingsHook {

    private static final String TAG = MainHook.TAG + "/Settings";

    private static final String LAUNCHER_MODEL = "com.android.launcher3.LauncherModel";
    private static final String SESSION_RECEIVER =
            "com.android.launcher3.SessionCommitReceiver";
    private static final String INSTALL_SHORTCUT =
            "com.android.launcher3.InstallShortcutReceiver";
    private static final String LAUNCHER_SETTINGS_FRAGMENT =
            "com.android.launcher3.settings.SettingsActivity$LauncherSettingsFragment";
    private static final String APP_DRAWER_KEY = "app_drawer";
    private static final String TARGET_DESKTOP_SETTINGS =
            "com.phbz.crdroidhome71extension.DesktopSettingsActivity";

    /** 需要强制 true 的 key：运行时逻辑保证功能生效 */
    private static final Set<String> FORCE_TRUE_KEYS = new HashSet<>();
    /** 需要从 UI 隐藏的 key：用户看不到也改不了 */
    private static final Set<String> HIDE_KEYS = new HashSet<>();
    static {
        // 将新应用放在主屏幕上
        FORCE_TRUE_KEYS.add("pref_add_icon_to_home");
        HIDE_KEYS.add("pref_add_icon_to_home");
        // 允许编辑（主屏幕编辑模式）
        FORCE_TRUE_KEYS.add("pref_workspace_edit");
        HIDE_KEYS.add("pref_workspace_edit");
    }

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        // Hook 7a: LauncherModel.onPackageAdded → queueAppIconAddition + flush
        try {
            XposedHelpers.findAndHookMethod(LAUNCHER_MODEL, lp.classLoader, "onPackageAdded",
                    String.class, UserHandle.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            String pkg = (String) p.args[0];
                            UserHandle user = (UserHandle) p.args[1];
                            if (pkg == null || user == null) return;
                            XposedBridge.log(TAG + ": onPackageAdded " + pkg);

                            Context ctx = getContextFromLauncherModel(p.thisObject);
                            if (ctx == null) {
                                XposedBridge.log(TAG + ": ctx null");
                                return;
                            }
                            queueAndFlush(ctx, pkg, user, lp.classLoader);
                        }
                    });
            XposedBridge.log(TAG + ": hook LauncherModel.onPackageAdded ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook LauncherModel.onPackageAdded fail " + t);
        }

        // Hook 7b: SessionCommitReceiver.onReceive → queueAppIconAddition + flush
        try {
            XposedHelpers.findAndHookMethod(SESSION_RECEIVER, lp.classLoader, "onReceive",
                    Context.class, Intent.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Context ctx = (Context) p.args[0];
                            Intent intent = (Intent) p.args[1];
                            if (ctx == null || intent == null) return;

                            PackageInstaller.SessionInfo info =
                                    intent.getParcelableExtra(PackageInstaller.EXTRA_SESSION);
                            UserHandle user = intent.getParcelableExtra(Intent.EXTRA_USER);
                            if (info == null || user == null) return;

                            String pkg = info.getAppPackageName();
                            if (TextUtils.isEmpty(pkg)) return;

                            XposedBridge.log(TAG + ": onReceive pkg=" + pkg);
                            queueAndFlush(ctx, pkg, user, lp.classLoader);
                        }
                    });
            XposedBridge.log(TAG + ": hook SessionCommitReceiver.onReceive ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook SessionCommitReceiver.onReceive fail " + t);
        }

        // Hook 8: 强制 SharedPreferencesImpl.getBoolean 对目标 key 返回 true
        try {
            XposedHelpers.findAndHookMethod(
                    "android.app.SharedPreferencesImpl", lp.classLoader,
                    "getBoolean", String.class, boolean.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            String key = (String) p.args[0];
                            if (FORCE_TRUE_KEYS.contains(key)) {
                                p.setResult(true);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook SharedPreferencesImpl.getBoolean ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook SharedPreferencesImpl.getBoolean fail " + t);
        }

        // Hook 9: androidx.preference.PreferenceGroup.addPreference —— 只 setVisible(false)
        try {
            XposedHelpers.findAndHookMethod(
                    "androidx.preference.PreferenceGroup", lp.classLoader,
                    "addPreference", "androidx.preference.Preference",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            hideIfTarget(p.args[0], "androidx");
                        }
                    });
            XposedBridge.log(TAG + ": hook androidx PreferenceGroup ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook androidx PreferenceGroup fail " + t);
        }

        // Hook 10: android.preference.PreferenceGroup.addPreference —— 旧 API 兜底
        try {
            XposedHelpers.findAndHookMethod(
                    "android.preference.PreferenceGroup", lp.classLoader,
                    "addPreference", "android.preference.Preference",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            hideIfTarget(p.args[0], "android");
                        }
                    });
            XposedBridge.log(TAG + ": hook android PreferenceGroup ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook android PreferenceGroup fail " + t);
        }

        // Hook 11: 把 app_drawer 改名为"桌面设置"，点击跳转到模块的 DesktopSettingsActivity
        try {
            XposedHelpers.findAndHookMethod(
                    LAUNCHER_SETTINGS_FRAGMENT, lp.classLoader, "onCreatePreferences",
                    Bundle.class, String.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object fragment = p.thisObject;
                                Object appDrawer = XposedHelpers.callMethod(
                                        fragment, "findPreference", APP_DRAWER_KEY);
                                if (appDrawer == null) {
                                    XposedBridge.log(TAG + ": app_drawer pref not found");
                                    return;
                                }
                                XposedHelpers.callMethod(appDrawer, "setTitle", "扩展设置");
                                XposedHelpers.callMethod(appDrawer, "setSummary",
                                        "扩展您的桌面设置");
                                Intent newIntent = new Intent();
                                newIntent.setClassName(
                                        "com.phbz.crdroidhome71extension",
                                        TARGET_DESKTOP_SETTINGS);
                                newIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                newIntent.putExtra("caller", "launcher_settings");
                                XposedHelpers.callMethod(appDrawer, "setIntent", newIntent);
                                XposedBridge.log(TAG + ": redirected app_drawer -> "
                                        + TARGET_DESKTOP_SETTINGS);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": app_drawer hook fail " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook LauncherSettingsFragment ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook LauncherSettingsFragment fail " + t);
        }
    }

    private static void hideIfTarget(Object pref, String source) {
        try {
            if (pref == null) return;
            String key = (String) XposedHelpers.callMethod(pref, "getKey");
            if (key != null && HIDE_KEYS.contains(key)) {
                XposedHelpers.callMethod(pref, "setVisible", false);
                XposedBridge.log(TAG + ": hid " + source + " pref key=" + key);
            }
        } catch (Throwable ignored) {}
    }

    private static void queueAndFlush(Context ctx, String pkg, UserHandle user, ClassLoader cl) {
        try {
            Class<?> scr = XposedHelpers.findClass(SESSION_RECEIVER, cl);
            XposedHelpers.callStaticMethod(scr, "queueAppIconAddition", ctx, pkg, user);
            XposedBridge.log(TAG + ": queuedAppIconAddition " + pkg);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": queueAppIconAddition fail " + t);
            return;
        }

        try {
            Class<?> isr = XposedHelpers.findClass(INSTALL_SHORTCUT, cl);
            XposedHelpers.callStaticMethod(isr, "flushInstallQueue", ctx);
            XposedBridge.log(TAG + ": flushedInstallQueue");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": flushInstallQueue fail " + t);
        }
    }

    private static Context getContextFromLauncherModel(Object model) {
        String[] names = {"mApp", "mContext", "mLauncherAppState"};
        for (String name : names) {
            try {
                Object obj = XposedHelpers.getObjectField(model, name);
                if (obj == null) continue;
                if (obj instanceof Context) return (Context) obj;
                try {
                    Object ctx = XposedHelpers.callMethod(obj, "getContext");
                    if (ctx instanceof Context) return (Context) ctx;
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
        }
        return null;
    }
}