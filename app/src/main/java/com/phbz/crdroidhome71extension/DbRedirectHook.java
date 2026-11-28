package com.phbz.crdroidhome71extension;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class DbRedirectHook {

    private static final String TAG = MainHook.TAG + "/DbRedirect";

    private static final String BASE_DIR     = "/data/data/com.android.launcher3/files/crDroidHome71Extension_db";
    private static final String ORIGINAL_DIR = BASE_DIR + "/original";
    private static final String ACTIVE_DIR   = BASE_DIR + "/active";
    private static final String INSTALL_ID   = BASE_DIR + "/install_id";

    private static final Object sLock = new Object();
    private static boolean sInitialized = false;

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        if (lp.processName != null && !MainHook.PKG.equals(lp.processName)) return;

        try {
            XposedHelpers.findAndHookMethod(
                    "android.app.ContextImpl",
                    lp.classLoader,
                    "getDatabasePath",
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            String name = (String) param.args[0];
                            if (name == null || !isLauncherDb(name)) return;

                            File originalFile = (File) param.getResult();
                            if (originalFile == null) return;

                            try {
                                File activeFile = redirect(name, originalFile);
                                if (activeFile != null) {
                                    param.setResult(activeFile);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": redirect error for " + name + ": " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": hook ContextImpl.getDatabasePath ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook getDatabasePath fail " + t);
        }
    }

    private static boolean isLauncherDb(String name) {
        if ("app_icons.db".equals(name)) return true;
        if ("launcher.db".equals(name)) return true;
        if (name.startsWith("launcher") && name.endsWith(".db")) return true;
        return false;
    }

    private static File redirect(String name, File originalFile) throws IOException {
        synchronized (sLock) {
            if (!sInitialized) {
                initDirsAndCheckInstallId();
                sInitialized = true;
            }

            File activeFile = new File(ACTIVE_DIR, name);
            File originalSnapshot = new File(ORIGINAL_DIR, name);

            if (originalFile.exists() && !originalSnapshot.exists()) {
                copyWithWalShm(originalFile, originalSnapshot);
                XposedBridge.log(TAG + ": snapshot original " + name
                        + " size=" + originalSnapshot.length());
            }
            if (!activeFile.exists() && originalSnapshot.exists()) {
                copyWithWalShm(originalSnapshot, activeFile);
                XposedBridge.log(TAG + ": init active " + name
                        + " size=" + activeFile.length());
            }

            return activeFile;
        }
    }

    /**
     * install_id 检测与清理。
     *
     * 决策树：
     *   1. 目录不存在                                → 真正的首次安装，创建 + 写 id
     *   2. 目录存在，无 install_id 文件              → 从旧版本升级/误删 → 清理 + 重建 + 写 id
     *   3. 目录存在，install_id 存在且一致           → 覆盖升级/平装/正常重启 → 保留
     *   4. 目录存在，install_id 存在但不一致         → 卸载重装 → 清理 + 重建 + 写 id
     *   5. 读不到 currentId（PackageManager 失败）   → 保守沿用，不误删
     */
    private static void initDirsAndCheckInstallId() throws IOException {
        File baseDir = new File(BASE_DIR);
        boolean dirExisted = baseDir.exists();

        long currentId = readModuleInstallTime();
        long savedId = readInstallIdFile();

        String reason;
        boolean needClean = false;

        if (!dirExisted) {
            reason = "first install";
        } else if (currentId <= 0) {
            reason = "cannot read module install time, reuse existing data (id=" + savedId + ")";
        } else if (savedId <= 0) {
            needClean = true;
            reason = "legacy data without install_id, will clean (new id=" + currentId + ")";
        } else if (savedId != currentId) {
            needClean = true;
            reason = "install_id changed " + savedId + " -> " + currentId + ", will clean";
        } else {
            reason = "install_id consistent " + currentId + ", preserve data";
        }

        XposedBridge.log(TAG + ": " + reason);

        if (needClean) {
            deleteRecursively(baseDir);
        }

        File originalDir = new File(ORIGINAL_DIR);
        File activeDir = new File(ACTIVE_DIR);
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw new IOException("mkdir base fail: " + BASE_DIR);
        }
        if (!originalDir.exists() && !originalDir.mkdirs()) {
            throw new IOException("mkdir original fail: " + ORIGINAL_DIR);
        }
        if (!activeDir.exists() && !activeDir.mkdirs()) {
            throw new IOException("mkdir active fail: " + ACTIVE_DIR);
        }

        if (currentId > 0) {
            writeInstallIdFile(currentId);
        }
    }

    private static long readModuleInstallTime() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(atCls, "currentApplication");
            if (app == null) return 0;
            Context ctx = (Context) app;
            PackageManager pm = ctx.getPackageManager();
            return pm.getPackageInfo(MainHook.MODULE_PKG, 0).firstInstallTime;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": read module install time fail " + t);
            return 0;
        }
    }

    private static long readInstallIdFile() {
        File f = new File(INSTALL_ID);
        if (!f.exists()) return 0;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[32];
            int n = in.read(buf);
            if (n <= 0) return 0;
            return Long.parseLong(new String(buf, 0, n).trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void writeInstallIdFile(long id) {
        try (FileOutputStream out = new FileOutputStream(INSTALL_ID)) {
            out.write(String.valueOf(id).getBytes("UTF-8"));
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": write install_id fail " + t);
        }
    }

    private static void deleteRecursively(File f) {
        if (!f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        f.delete();
    }

    private static void copyWithWalShm(File src, File dst) throws IOException {
        copyFile(src, dst);
        File srcWal = new File(src.getPath() + "-wal");
        File srcShm = new File(src.getPath() + "-shm");
        if (srcWal.exists()) copyFile(srcWal, new File(dst.getPath() + "-wal"));
        if (srcShm.exists()) copyFile(srcShm, new File(dst.getPath() + "-shm"));
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}