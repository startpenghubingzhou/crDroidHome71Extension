package com.phbz.crdroidhome71extension;

import android.app.WallpaperManager;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.LinearLayout;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class FolderBlurHook {

    private static final String TAG = MainHook.TAG + "/Blur";

    // ★ 配置来源：不再读任何文件，改为跨进程 query 插件 App 的 ContentProvider。
    private static final String CFG_AUTHORITY = "com.phbz.crdroidhome71extension.blurconfig";
    private static final Uri CFG_URI =
            Uri.parse("content://" + CFG_AUTHORITY + "/config");

    private static volatile Object sSurfaceControl = null;
    private static volatile Class<?> sTransactionCls = null;

    // ★ 实时重施：配置变化(滑块/开关)时无需关开文件夹即按新强度刷新
    private static volatile Context sAppCtx = null;
    private static volatile Object sLauncherRef = null;
    private static volatile Object sFolderRef = null;
    private static volatile ContentObserver sObserver = null;
    private static volatile Handler sMainHandler = null;

    private static volatile boolean sBlurEnabled = false;
    private static volatile int sBlurLevel = 60;
    // ★ 新增：壁纸模糊独立开关（受全局总开关 gate；默认 true，老配置无此列时保持原行为）
    private static volatile boolean sWallpaperBlurEnabled = true;

    private static volatile boolean sInnerBlurEnabled = false;   // 内部模糊独立开关（本版=合成器毛玻璃）
    private static volatile int sInnerBlurLevel = 40;

    // 截图层相关字段（原 PixelCopy 版保留，兼容旧清理路径）
    private static volatile boolean sInnerCaptureInFlight = false;
    private static volatile int sInnerGeneration = 0;
    private static final int INNER_DOWNSCALE = 8;
    private static final int INNER_BLUR_ITER = 3;
    private static final float BLUR_RADIUS_FACTOR = 1.0f;

    private static final String FIELD_BG_IMAGEVIEW = "noapp_bg_imageview";
    // ★ 本版新增：合成器毛玻璃层 + 颜色层字段（替换截图层）
    private static final String FIELD_BG_SV = "noapp_bg_surfaceview";
    private static final String FIELD_BG_COLOR = "noapp_bg_colorview";

    // 缓存模糊后的全屏壁纸（原版保留，兜底/兼容）
    private static volatile Bitmap sCachedBlurredWp = null;
    private static volatile boolean sCachedWpNight = false;
    private static volatile int sCachedWallpaperId = -1;

    private static volatile boolean sPreloadStarted = false;

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        try {
            sTransactionCls = XposedHelpers.findClass(
                    "android.view.SurfaceControl$Transaction", lp.classLoader);
        } catch (Throwable t) {}

        // ★ 最早时机：LauncherAppState.getInstance 第一次被调用时预加载
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.LauncherAppState", lp.classLoader, "getInstance",
                    Context.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (sPreloadStarted) return;
                            Context ctx = (Context) p.args[0];
                            if (ctx == null) return;
                            sPreloadStarted = true;
                            reloadConfig(ctx);
                            preloadWallpaperFromCtx(ctx);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook LauncherAppState.getInstance fail " + t);
        }

        // Launcher.onCreate 兜底
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.Launcher", lp.classLoader, "onCreate",
                    Bundle.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            if (sPreloadStarted) return;
                            sPreloadStarted = true;
                            Context ctx = ctxOf(p.thisObject);
                            reloadConfig(ctx);
                            preloadWallpaper(p.thisObject);
                        }
                    });
        } catch (Throwable t) {}

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.Launcher", lp.classLoader, "onResume",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            sSurfaceControl = null;
                            Context ctx = ctxOf(p.thisObject);
                            sAppCtx = ctx;
                            sLauncherRef = p.thisObject;
                            reloadConfig(ctx);
                            tryCaptureFromLauncher(p.thisObject);
                            registerObserverIfNeeded(ctx);

                            if (sCachedBlurredWp != null) {
                                sCachedBlurredWp.recycle();
                                sCachedBlurredWp = null;
                            }
                            sCachedWallpaperId = -1;

                            preloadWallpaper(p.thisObject);
                        }
                    });
        } catch (Throwable t) {}

        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass(
                            "com.android.launcher3.Launcher", lp.classLoader),
                    "bindAllApplications",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            tryCaptureFromLauncher(p.thisObject);
                        }
                    });
        } catch (Throwable t) {}

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.folder.Folder", lp.classLoader,
                    "onAttachedToWindow",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            sSurfaceControl = null;
                            sFolderRef = p.thisObject;
                            reloadConfig(ctxOf(p.thisObject));
                            tryCaptureFromView(p.thisObject, "Folder");
                            applyBlurForFolder();
                        }
                    });
        } catch (Throwable t) {}

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.folder.Folder", lp.classLoader,
                    "closeComplete", boolean.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            applyBlur(0);
                            removeBackgroundImageView(p.thisObject);
                            recycleInnerBlur();
                            sFolderRef = null;
                        }
                    });
        } catch (Throwable t) {}

        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.launcher3.folder.FolderAnimationManager", lp.classLoader,
                    "getAnimator",
                    "android.graphics.drawable.GradientDrawable", String.class,
                    int.class, int.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                int end = (int) p.args[3];
                                int origAlpha = (end >>> 24) & 0xff;
                                if (origAlpha >= 250) {
                                    // 背景完全透明，靠遮罩层遮挡，避免冷启动时看到白色/灰色
                                    // ★ 只由「文件夹模糊」决定：关掉文件夹模糊就恢复文件夹自身背景，
                                    //   不再被壁纸模糊连累成透明（修症状2/3）。壁纸模糊只糊文件夹周边。
                                    int newAlpha = (sBlurEnabled && sInnerBlurEnabled) ? 0 : 180;
                                    int newColor = (newAlpha << 24) | (end & 0x00ffffff);
                                    p.args[3] = newColor;
                                }
                            } catch (Throwable t) { }
                        }
                    });
        } catch (Throwable t) {}

        Class<?> folderCls;
        try {
            folderCls = XposedHelpers.findClass(
                    "com.android.launcher3.folder.Folder", lp.classLoader);
        } catch (Throwable t) {
            return;
        }

        try {
            XposedBridge.hookAllMethods(folderCls, "animateOpen", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        reloadConfig(ctxOf(p.thisObject));
                        // 内部模糊按设计独立于外部系统级模糊，用自身开关 gate
                        if (!sInnerBlurEnabled) return;
                        startInnerCapture(p.thisObject);
                    } catch (Throwable t) { }
                }
            });
        } catch (Throwable t) { }
    }

    /** 从任意 Launcher/View 对象取 Context；取不到返回 null（reloadConfig 会保持上一次内存值）。 */
    private static Context ctxOf(Object obj) {
        try {
            Context ctx = (Context) XposedHelpers.callMethod(obj, "getApplicationContext");
            if (ctx != null) return ctx;
        } catch (Throwable ignored) {}
        try {
            return (Context) XposedHelpers.getObjectField(obj, "mContext");
        } catch (Throwable ignored) {}
        return null;
    }

    private static void reloadConfig(Context ctx) {
        if (ctx == null) {
            XposedBridge.log(TAG + ": reloadConfig skip (no context), keep last values");
            return;
        }
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(CFG_URI, null, null, null, null);
            if (c == null) {
                XposedBridge.log(TAG + ": cfg query returned null, keep last values");
                return;
            }
            if (!c.moveToFirst()) {
                XposedBridge.log(TAG + ": cfg query empty, keep last values");
                return;
            }
            int iEnabled = c.getColumnIndex("enabled");
            int iLevel = c.getColumnIndex("level");
            int iInnerEnabled = c.getColumnIndex("inner_enabled");
            int iInnerLevel = c.getColumnIndex("inner_level");
            int iWallpaperEnabled = c.getColumnIndex("wallpaper_enabled");

            boolean enabled = iEnabled >= 0 && c.getInt(iEnabled) == 1;
            int level = iLevel >= 0 ? c.getInt(iLevel) : 60;
            boolean innerEnabled = iInnerEnabled >= 0 && c.getInt(iInnerEnabled) == 1;
            int innerLevel = iInnerLevel >= 0 ? c.getInt(iInnerLevel) : 40;
            // 旧 provider 无该列时保持开启，行为与锚点一致
            boolean wallpaperEnabled = iWallpaperEnabled < 0 || c.getInt(iWallpaperEnabled) == 1;

            sBlurEnabled = enabled;
            sBlurLevel = Math.max(0, Math.min(100, level));
            sWallpaperBlurEnabled = wallpaperEnabled;
            sInnerBlurEnabled = innerEnabled;
            sInnerBlurLevel = Math.max(0, Math.min(100, innerLevel));

            XposedBridge.log(TAG + ": cfg -> enabled=" + sBlurEnabled
                    + " wallpaper=" + sWallpaperBlurEnabled
                    + " level=" + sBlurLevel
                    + " inner=" + sInnerBlurEnabled
                    + " innerLevel=" + sInnerBlurLevel);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": cfg query FAIL, keep last values -> " + t);
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void preloadWallpaperFromCtx(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext();
        if (appCtx == null) appCtx = ctx;
        final Context fCtx = appCtx;
        final int fW = appCtx.getResources().getDisplayMetrics().widthPixels;
        final int fH = appCtx.getResources().getDisplayMetrics().heightPixels;
        final boolean night = isNightMode(appCtx);

        new Thread(() -> {
            try {
                int currentWpId = -1;
                try {
                    currentWpId = WallpaperManager.getInstance(fCtx).getWallpaperId(1);
                } catch (Throwable t) {}

                if (sCachedBlurredWp != null && sCachedWallpaperId == currentWpId && sCachedWpNight == night) {
                    return;
                }

                WallpaperManager wm = WallpaperManager.getInstance(fCtx);
                Drawable wp = wm.getDrawable();
                if (wp != null) {
                    Bitmap wpBitmap = Bitmap.createBitmap(fW, fH, Bitmap.Config.ARGB_8888);
                    Canvas wpCanvas = new Canvas(wpBitmap);
                    wp.setBounds(0, 0, fW, fH);
                    wp.draw(wpCanvas);

                    Bitmap blurredWp = fastBlur(wpBitmap, sInnerBlurLevel, false);
                    if (sCachedBlurredWp != null) {
                        sCachedBlurredWp.recycle();
                    }
                    sCachedBlurredWp = blurredWp;
                    sCachedWpNight = night;
                    sCachedWallpaperId = currentWpId;
                    wpBitmap.recycle();

                    XposedBridge.log(TAG + ": wallpaper preloaded " + fW + "x" + fH);
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": preload fail " + t);
            }
        }, "FolderInnerBlur-Preload").start();
    }

    private static void preloadWallpaper(Object launcher) {
        Context ctx = ctxOf(launcher);
        preloadWallpaperFromCtx(ctx);
    }

    private static void removeBackgroundImageView(Object folderObj) {
        try {
            View folderView = (View) folderObj;
            // 原截图层 ImageView（兼容旧字段）
            ImageView bgView = (ImageView) XposedHelpers.getAdditionalInstanceField(folderObj, FIELD_BG_IMAGEVIEW);
            if (bgView != null) {
                if (folderView instanceof ViewGroup) {
                    ((ViewGroup) folderView).removeView(bgView);
                }
                bgView.setImageBitmap(null);
                XposedHelpers.removeAdditionalInstanceField(folderObj, FIELD_BG_IMAGEVIEW);
            }
            // ★ 本版合成器毛玻璃层 + 颜色层
            SurfaceView sv = (SurfaceView) XposedHelpers.getAdditionalInstanceField(folderObj, FIELD_BG_SV);
            View colorView = (View) XposedHelpers.getAdditionalInstanceField(folderObj, FIELD_BG_COLOR);
            if (sv != null) {
                applyBlurForSv(sv, 0);
                if (sv.getParent() instanceof ViewGroup) ((ViewGroup) sv.getParent()).removeView(sv);
                XposedHelpers.removeAdditionalInstanceField(folderObj, FIELD_BG_SV);
            }
            if (colorView != null) {
                if (colorView.getParent() instanceof ViewGroup) ((ViewGroup) colorView.getParent()).removeView(colorView);
                XposedHelpers.removeAdditionalInstanceField(folderObj, FIELD_BG_COLOR);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": removeBackgroundImageView error " + t);
        }
    }

    private static int levelToRadius(int level) { return (int) (level * 2.0); }

    private static void applyBlurForFolder() {
        if (!sBlurEnabled || !sWallpaperBlurEnabled) return;
        applyBlur(levelToRadius(sBlurLevel));
    }

    /** 注册一次配置观察器：设置页拖滑块/切开关 -> provider.notifyChange -> 这里实时重施 */
    private static void registerObserverIfNeeded(Context ctx) {
        if (ctx == null || sObserver != null) return;
        try {
            sMainHandler = new Handler(Looper.getMainLooper());
            sObserver = new ContentObserver(sMainHandler) {
                @Override public void onChange(boolean selfChange) {
                    reloadConfig(sAppCtx);
                    // 若文件夹正开着，按新强度即时重施，无需关开
                    if (sFolderRef != null) {
                        try {
                            if (sBlurEnabled && sWallpaperBlurEnabled) {
                                applyBlur(levelToRadius(sBlurLevel));
                            }
                            reapplyFolderBlur(sFolderRef);
                        } catch (Throwable t) { }
                    }
                }
            };
            ctx.getContentResolver().registerContentObserver(CFG_URI, false, sObserver);
            XposedBridge.log(TAG + ": config observer registered");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": registerObserver FAIL " + t);
        }
    }

    /** 文件夹已建SV则按新 innerLevel 重施；未建但已开启则补建 */
    private static void reapplyFolderBlur(Object folder) {
        if (folder == null) return;
        try {
            SurfaceView sv = (SurfaceView) XposedHelpers.getAdditionalInstanceField(folder, FIELD_BG_SV);
            if (sv != null) {
                applyBlurForSvRetry(sv, levelToRadius(sInnerBlurLevel), 8);
            } else if (sInnerBlurEnabled) {
                startInnerCapture(folder);
            }
        } catch (Throwable t) { }
    }

    private static void tryCaptureFromLauncher(Object launcher) {        if (sSurfaceControl != null && isValid(sSurfaceControl)) return;
        try {
            Object window = XposedHelpers.callMethod(launcher, "getWindow");
            Object decorView = XposedHelpers.callMethod(window, "getDecorView");
            tryCaptureFromView(decorView, "DecorView");
        } catch (Throwable t) {}
    }

    private static void tryCaptureFromView(Object view, String tag) {
        if (sSurfaceControl != null && isValid(sSurfaceControl)) return;
        try {
            Object viewRootImpl = XposedHelpers.callMethod(view, "getViewRootImpl");
            if (viewRootImpl == null) return;
            tryExtract(viewRootImpl, tag);
        } catch (Throwable t) {}
    }

    private static void tryExtract(Object viewRootImpl, String tag) {
        try {
            Object sc = XposedHelpers.callMethod(viewRootImpl, "getRenderSurfaceControl");
            if (isValid(sc)) { sSurfaceControl = sc; return; }
        } catch (Throwable ignored) {}
        try {
            Object sc = XposedHelpers.getObjectField(viewRootImpl, "mSurfaceControl");
            if (isValid(sc)) { sSurfaceControl = sc; return; }
        } catch (Throwable ignored) {}
    }

    private static boolean isValid(Object sc) {
        if (sc == null) return false;
        try {
            return XposedHelpers.getLongField(sc, "mNativeObject") != 0;
        } catch (Throwable t) { return false; }
    }

    private static void applyBlur(int radius) {
        if (sSurfaceControl == null || sTransactionCls == null || !isValid(sSurfaceControl)) return;
        try {
            Object t = XposedHelpers.newInstance(sTransactionCls);
            XposedHelpers.callMethod(t, "setOpaque", sSurfaceControl, false);
            XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sSurfaceControl, radius);
            XposedHelpers.callMethod(t, "apply");
            XposedHelpers.callMethod(t, "close");
        } catch (Throwable t) {}
    }

    // ============================================================================
    //  ★ 本版唯一实质改动：截图层(startInnerCapture) → 合成器毛玻璃 + 颜色层
    //    框架（触发时机 / addView 到 folderView index 0 / OnPreDraw 跟帧同步 /
    //    sInnerBlurEnabled gate / closeComplete 清理）与原 PixelCopy 版完全一致，
    //    仅把「ImageView + PixelCopy 抓屏 + fastBlur 静态图」换成
    //       「SurfaceView + setBackgroundBlurRadius 实时毛玻璃 + 纯色色调层」。
    //    代价（已确认接受）：只糊 SurfaceView 之下的壁纸，不糊背景图标。
    // ============================================================================
    private static void startInnerCapture(Object folder) {
        final ViewGroup folderView = (ViewGroup) folder;
        final Context ctx = folderView.getContext();
        final boolean night = isNightMode(ctx);
        final int radius = levelToRadius(sInnerBlurLevel);

        // 已建过则只补一次模糊（surface 就绪后 surfaceCreated 也会补），不重复 addView
        SurfaceView sv = (SurfaceView) XposedHelpers.getAdditionalInstanceField(folder, FIELD_BG_SV);
        if (sv == null) {
            sv = new SurfaceView(ctx);
            sv.setZOrderOnTop(false); // Surface 沉到窗口内容之下 -> 只糊其下壁纸，不糊图标
            sv.getHolder().setFormat(android.graphics.PixelFormat.TRANSPARENT); // ★ Surface 带 alpha，去掉默认黑底
            sv.setClickable(false);
            sv.setFocusable(false);
            sv.setLayoutParams(new LinearLayout.LayoutParams(0, 0));
            folderView.addView(sv, 0);

            // 纯色色调层：在 SurfaceView 之上、图标(mContent)之下
            final ImageView colorView = new ImageView(ctx);
            colorView.setClickable(false);
            colorView.setFocusable(false);
            colorView.setLayoutParams(new LinearLayout.LayoutParams(0, 0));
            colorView.setBackgroundColor(night ? Color.argb(42, 0, 0, 0)
                    : Color.argb(34, 255, 255, 255));
            folderView.addView(colorView, 1);

            XposedHelpers.setAdditionalInstanceField(folder, FIELD_BG_SV, sv);
            XposedHelpers.setAdditionalInstanceField(folder, FIELD_BG_COLOR, colorView);

            // 沿用原版：OnPreDrawListener 跟帧把遮罩层锁到 Folder 尺寸
            final SurfaceView fSv = sv;
            final ImageView fColor = colorView;
            folderView.getViewTreeObserver().addOnPreDrawListener(
                    new ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            int vw = folderView.getWidth();
                            int vh = folderView.getHeight();
                            if (vw > 0 && vh > 0) {
                                fSv.layout(0, 0, vw, vh);
                                fColor.layout(0, 0, vw, vh);
                            }
                            return true;
                        }
                    });

            // surface 就绪后施加毛玻璃（int 半径，此 ROM 已验证签名可通）
            sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder h) {
                    applyBlurForSvRetry(fSv, levelToRadius(sInnerBlurLevel), 8);
                }
                @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
                    applyBlurForSvRetry(fSv, levelToRadius(sInnerBlurLevel), 8);
                }
                @Override public void surfaceDestroyed(SurfaceHolder h) { }
            });

            XposedBridge.log(TAG + ": mask added (radius=" + radius + ", " + (night ? "dark" : "light") + ")");
        } else {
            applyBlurForSvRetry(sv, radius, 8);
        }
    }

    /** 对 SurfaceView 自身的 SurfaceControl 施加/清除合成器背景模糊（int 半径）。
     *  返回是否成功拿到有效 SC 并施加。 */
    private static boolean applyBlurForSv(SurfaceView sv, int radius) {
        if (sv == null || sTransactionCls == null) return false;
        try {
            Object sc = XposedHelpers.callMethod(sv, "getSurfaceControl");
            if (!isValid(sc)) return false; // surface 未就绪，交给重试
            Object t = XposedHelpers.newInstance(sTransactionCls);
            XposedHelpers.callMethod(t, "setOpaque", sc, false); // ★ 允许背后内容透上来，否则糊出来是黑底
            XposedHelpers.callMethod(t, "setBackgroundBlurRadius", sc, radius);
            XposedHelpers.callMethod(t, "apply");
            try { XposedHelpers.callMethod(t, "close"); } catch (Throwable ignored) {}
            if (radius > 0) XposedBridge.log(TAG + ": composer blur applied radius=" + radius + " (SurfaceView sc)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": setBlur FAIL -> " + t);
            return false;
        }
    }

    /** SC 未就绪时重试：surface 常在 addView 后片刻才就绪，这里最多重试若干次直到拿到有效 SC。
     *  radius<=0（清除）不重试。 */
    private static void applyBlurForSvRetry(final SurfaceView sv, final int radius, final int attemptsLeft) {
        if (sv == null) return;
        if (applyBlurForSv(sv, radius)) return;      // 成功即止
        if (radius <= 0 || attemptsLeft <= 0) {
            if (radius > 0) XposedBridge.log(TAG + ": applyBlurForSv give up (sc null after retries)");
            return;
        }
        final int next = attemptsLeft - 1;
        sMainHandler.postDelayed(new Runnable() {
            @Override public void run() { applyBlurForSvRetry(sv, radius, next); }
        }, 60);
    }

    private static void recycleInnerBlur() {
        sInnerGeneration++;
        sInnerCaptureInFlight = false;
    }

    private static Bitmap fastBlur(Bitmap src, int level, boolean blurAlpha) {
        if (level <= 0) return src.copy(Bitmap.Config.ARGB_8888, false);
        int radius = Math.max(1, (int) (level * BLUR_RADIUS_FACTOR));
        int scale = INNER_DOWNSCALE;
        int w = src.getWidth();
        int h = src.getHeight();
        int sw = Math.max(1, w / scale);
        int sh = Math.max(1, h / scale);

        Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
        int n = sw * sw == 0 ? 1 : sw * sh;
        int[] pixels = new int[n];
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh);
        small.recycle();

        int[] aCh = new int[n], rCh = new int[n], gCh = new int[n], bCh = new int[n];
        for (int i = 0; i < n; i++) {
            int p = pixels[i];
            aCh[i] = (p >>> 24) & 0xff;
            rCh[i] = (p >> 16) & 0xff;
            gCh[i] = (p >> 8) & 0xff;
            bCh[i] = p & 0xff;
        }

        int sr = Math.max(1, radius / scale);
        int[] tmp = new int[n];
        for (int iter = 0; iter < INNER_BLUR_ITER; iter++) {
            if (blurAlpha) {
                boxBlurChannel(aCh, tmp, sw, sh, sr); System.arraycopy(tmp, 0, aCh, 0, n);
            }
            boxBlurChannel(rCh, tmp, sw, sh, sr); System.arraycopy(tmp, 0, rCh, 0, n);
            boxBlurChannel(gCh, tmp, sw, sh, sr); System.arraycopy(tmp, 0, gCh, 0, n);
            boxBlurChannel(bCh, tmp, sw, sh, sr); System.arraycopy(tmp, 0, bCh, 0, n);
        }

        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = (aCh[i] << 24) | (rCh[i] << 16) | (gCh[i] << 8) | bCh[i];
        }

        Bitmap smallBlur = Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888);
        Bitmap result = Bitmap.createScaledBitmap(smallBlur, w, h, true);
        smallBlur.recycle();
        return result;
    }

    private static void boxBlurChannel(int[] src, int[] dst, int w, int h, int r) {
        if (r <= 0) { System.arraycopy(src, 0, dst, 0, src.length); return; }
        int div = r + r + 1;
        int[] tmp = new int[src.length];
        for (int y = 0; y < h; y++) {
            int ti = y * w, li = ti, ri = ti + r;
            int fv = src[ti];
            int lv = src[ti + w - 1];
            int val = (r + 1) * fv;
            for (int i = 0; i < r; i++) val += src[ti + i];
            for (int j = 0; j <= r; j++) { val += src[ri++] - fv; tmp[ti++] = val / div; }
            for (int j = r + 1; j < w - r; j++) { val += src[ri++] - src[li++]; tmp[ti++] = val / div; }
            for (int j = h - r; j < w; j++) { val += lv - src[li++]; tmp[ti++] = val / div; }
        }
        for (int x = 0; x < w; x++) {
            int ti = x, li = ti, ri = ti + r * w;
            int fv = tmp[ti];
            int lv = tmp[ti + (h - 1) * w];
            int val = (r + 1) * fv;
            for (int i = 0; i < r; i++) val += tmp[ti + i * w];
            for (int j = 0; j <= r; j++) { val += src[ri] - fv; dst[ti] = val / div; ri += w; ti += w; }
            for (int j = r + 1; j < h - r; j++) { val += tmp[ri] - tmp[li]; dst[ti] = val / div; li += w; ri += w; ti += w; }
            for (int j = h - r; j < h; j++) { val += lv - src[li]; dst[ti] = val / div; li += w; ri += w; }
        }
    }

    private static boolean isNightMode(Context ctx) {
        int uiMode = ctx.getResources().getConfiguration().uiMode;
        return (uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }
}
