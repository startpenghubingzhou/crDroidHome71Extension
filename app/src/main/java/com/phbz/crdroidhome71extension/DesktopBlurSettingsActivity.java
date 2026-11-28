package com.phbz.crdroidhome71extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;

/**
 * 二级菜单：桌面模糊设置。
 * 三个复选按钮：
 *  1) 全局毛玻璃（总开关，写 KernelSU 模块 system.prop：ro.sf.blurs_are_expensive=0，需 root + 重启）
 *     —— 未勾选时，下面两个子开关置灰不可用
 *  2) 壁纸模糊（子开关 + 强度滑块，FolderBlurHook 里 gate 壁纸模糊路径）
 *  3) 文件夹模糊（子开关 + 强度滑块，FolderBlurHook 里 gate 文件夹内毛玻璃）
 * 配置只写本 App SharedPreferences，由 ConfigProvider 经 ContentProvider 提供给 Launcher。
 */
public class DesktopBlurSettingsActivity extends Activity {

    private static final String TAG = "DesktopSettings";

    static final String PREFS_NAME = ConfigProvider.PREFS_NAME;
    static final String KEY_BLUR_ENABLED = ConfigProvider.KEY_BLUR_ENABLED;
    static final String KEY_BLUR_LEVEL = ConfigProvider.KEY_BLUR_LEVEL;
    static final String KEY_WALLPAPER_BLUR_ENABLED = ConfigProvider.KEY_WALLPAPER_BLUR_ENABLED;
    static final String KEY_INNER_BLUR_ENABLED = ConfigProvider.KEY_INNER_BLUR_ENABLED;
    static final String KEY_INNER_BLUR_LEVEL = ConfigProvider.KEY_INNER_BLUR_LEVEL;

    private static final String HELPER_DIR = "/data/adb/modules/crdroidhome71extension_blur";
    private static final String BAK_SUFFIX = ".system_prop.crdroidhome71extension.bak";
    private static final String MARKER = ".system_prop_created_by_crdroidhome71extension";
    private static final int LEVEL_STEP = 5; // 加减号每步 5%
    private static final int STEP_ICON_PAD_DP = 12; // 加减号图标内边距（图标本身由 src 决定）
    private static final int ID_MINUS = 0x01000001; // 局部 id，仅供 RelativeLayout 定位规则使用
    private static final int ID_PLUS  = 0x01000002;

    private SharedPreferences prefs;

    private CheckBox cbGlobal;
    private CheckBox cbWallpaper;
    private CheckBox cbFolder;
    private SeekBar sbLevel;
    private TextView tvLevelValue;
    private Button btnReboot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        // 首次进入把当前配置同步一次；之后每次改配置即时 notify
        notifyBlurChanged();
        buildUI();
        applyChildrenEnabled(prefs.getBoolean(KEY_BLUR_ENABLED, false));
    }

    private void notifyBlurChanged() {
        ConfigProvider.notifyChanged(this);
    }

    private void buildUI() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(32));

        TextView title = new TextView(this);
        title.setText("桌面模糊");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, dp(16));
        root.addView(title);

        TextView tvRisk = new TextView(this);
        tvRisk.setTextSize(13);
        tvRisk.setPadding(0, 0, 0, dp(16));
        tvRisk.setTextColor(0xFFD32F2F);
        tvRisk.setText("⚠ 说明\n\n"
                + "• 「启用透明效果」是总开关：需要 root，通过 KernelSU 模块写入 "
                + "system.prop（ro.sf.blurs_are_expensive=0），放开 SurfaceFlinger 模糊渲染限制；"
                + "开启/关闭需重启生效。\n"
                + "• 总开关关闭时，「壁纸模糊」「文件夹毛玻璃」不可用。\n"
                + "• 「壁纸模糊」是基础层；关闭时「文件夹毛玻璃」不可开启。\n"
                + "• 模糊强度对壁纸层、文件夹层同时生效，拖动即时生效、无需重启。\n"
                + "• 副作用：GPU 负载上升，可能发热、掉帧、耗电加快（如 Adreno 512 更明显）。");
        root.addView(tvRisk);

        // ---------- 1. 全局总开关 ----------
        cbGlobal = new CheckBox(this);
        cbGlobal.setText("启用透明效果（总开关）");
        cbGlobal.setTextSize(16);
        cbGlobal.setChecked(prefs.getBoolean(KEY_BLUR_ENABLED, false));
        cbGlobal.setOnClickListener(v -> onToggleGlobal(cbGlobal.isChecked()));
        root.addView(cbGlobal);

        // ---------- 2. 壁纸模糊（基础层） ----------
        cbWallpaper = new CheckBox(this);
        cbWallpaper.setText("壁纸模糊（基础层）");
        cbWallpaper.setTextSize(16);
        cbWallpaper.setPadding(dp(24), dp(8), 0, 0);
        cbWallpaper.setChecked(prefs.getBoolean(KEY_WALLPAPER_BLUR_ENABLED, true));
        cbWallpaper.setOnClickListener(v -> onToggleWallpaper(cbWallpaper.isChecked()));
        root.addView(cbWallpaper);

        // ---------- 3. 文件夹毛玻璃（依赖壁纸模糊） ----------
        cbFolder = new CheckBox(this);
        cbFolder.setText("文件夹毛玻璃（内部模糊，需开启壁纸模糊）");
        cbFolder.setTextSize(16);
        cbFolder.setPadding(dp(24), dp(12), 0, 0);
        // 壁纸未开启时文件夹不可开启：强制落盘为关
        boolean wpInit = prefs.getBoolean(KEY_WALLPAPER_BLUR_ENABLED, true);
        boolean folderInit = prefs.getBoolean(KEY_INNER_BLUR_ENABLED, false) && wpInit;
        if (folderInit != prefs.getBoolean(KEY_INNER_BLUR_ENABLED, false)) {
            prefs.edit().putBoolean(KEY_INNER_BLUR_ENABLED, folderInit).apply();
        }
        cbFolder.setChecked(folderInit);
        cbFolder.setOnClickListener(v -> onToggleFolder(cbFolder.isChecked()));
        root.addView(cbFolder);

        // ---------- 单一模糊强度滑块（壁纸层 + 文件夹层共用同一值） ----------
        LinearLayout levelRow = new LinearLayout(this);
        levelRow.setOrientation(LinearLayout.HORIZONTAL);
        levelRow.setPadding(dp(24), dp(12), 0, dp(8));
        TextView tvLevelLabel = new TextView(this);
        tvLevelLabel.setText("模糊强度");
        tvLevelLabel.setTextSize(15);
        levelRow.addView(tvLevelLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        tvLevelValue = new TextView(this);
        tvLevelValue.setTextSize(15);
        tvLevelValue.setGravity(Gravity.END);
        levelRow.addView(tvLevelValue);
        root.addView(levelRow);

        // [−] [SeekBar] [+] —— 照 crDroid preference_custom_seekbar 真实结构（步进 5%）：
        // RelativeLayout，减号 alignParentStart、加号 alignParentEnd、都 centerVertical，SeekBar 夹中间
        RelativeLayout levelStepper = new RelativeLayout(this);
        levelStepper.setPadding(dp(24), 0, dp(24), dp(8));

        ImageView btnMinus = makeStepIcon(false);
        btnMinus.setId(ID_MINUS);
        btnMinus.setOnClickListener(v -> stepLevelBy(-LEVEL_STEP));
        RelativeLayout.LayoutParams minusLp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        minusLp.addRule(RelativeLayout.ALIGN_PARENT_START);
        minusLp.addRule(RelativeLayout.CENTER_VERTICAL);
        levelStepper.addView(btnMinus, minusLp);

        ImageView btnPlus = makeStepIcon(true);
        btnPlus.setId(ID_PLUS);
        btnPlus.setOnClickListener(v -> stepLevelBy(+LEVEL_STEP));
        RelativeLayout.LayoutParams plusLp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plusLp.addRule(RelativeLayout.ALIGN_PARENT_END);
        plusLp.addRule(RelativeLayout.CENTER_VERTICAL);
        levelStepper.addView(btnPlus, plusLp);

        sbLevel = new SeekBar(this);
        sbLevel.setMax(100);
        // 壁纸层与文件夹层共用同一强度，取壁纸层值作为唯一来源
        sbLevel.setProgress(prefs.getInt(KEY_BLUR_LEVEL, 60));
        sbLevel.setOnSeekBarChangeListener(levelListener());
        RelativeLayout.LayoutParams sbLp = new RelativeLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.addRule(RelativeLayout.CENTER_VERTICAL);
        sbLp.addRule(RelativeLayout.START_OF, btnPlus.getId());
        sbLp.addRule(RelativeLayout.END_OF, btnMinus.getId());
        levelStepper.addView(sbLevel, sbLp);

        root.addView(levelStepper, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateLevelLabel(sbLevel.getProgress());

        TextView tvHint = new TextView(this);
        tvHint.setTextSize(13);
        tvHint.setPadding(0, dp(24), 0, 0);
        tvHint.setTextColor(0xFF666666);
        tvHint.setText("说明：\n"
                + "• 壁纸模糊：文件夹打开时，背景壁纸显示毛玻璃模糊版（基础层）。\n"
                + "• 文件夹毛玻璃：文件夹打开时，文件夹内部叠加毛玻璃；依赖壁纸模糊，壁纸模糊关闭时不可用。\n"
                + "• 模糊强度对两层同时生效，背景色跟随系统深浅色模式（深色：黑，浅色：白）。\n"
                + "• 只调滑块/开关不重启；仅总开关的开启/关闭需要重启。");
        root.addView(tvHint);

        btnReboot = new Button(this);
        btnReboot.setText("应用并重启系统");
        btnReboot.setVisibility(View.GONE);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(24);
        root.addView(btnReboot, btnLp);
        btnReboot.setOnClickListener(v -> confirmReboot());

        scroll.addView(root);
        setContentView(scroll);
    }

    /** 单一滑块监听：拖动自动勾选壁纸模糊（基础层），并把同一强度同时写入壁纸层与文件夹层 */
    private SeekBar.OnSeekBarChangeListener levelListener() {
        return new SeekBar.OnSeekBarChangeListener() {
            private Runnable pendingNotify;
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (tvLevelValue != null) updateLevelLabel(progress);
                if (fromUser) {
                    if (!prefs.getBoolean(KEY_BLUR_ENABLED, false)) return;
                    // 拖动滑块即视为要开壁纸模糊（基础层）；文件夹毛玻璃不主动改，依赖用户勾选
                    if (!cbWallpaper.isChecked()) cbWallpaper.setChecked(true);
                    prefs.edit()
                            .putInt(KEY_BLUR_LEVEL, progress)      // 壁纸层
                            .putInt(KEY_INNER_BLUR_LEVEL, progress) // 文件夹层共用同一值
                            .apply();
                    if (pendingNotify != null) seekBar.removeCallbacks(pendingNotify);
                    pendingNotify = DesktopBlurSettingsActivity.this::notifyBlurChanged;
                    seekBar.postDelayed(pendingNotify, 300);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (prefs.getBoolean(KEY_BLUR_ENABLED, false)) notifyBlurChanged();
            }
        };
    }

    private void updateLevelLabel(int progress) {
        tvLevelValue.setText(progress + "% (" + descOf(progress) + ")");
    }

    /** 加减号点击：按步进调整强度，同步滑块、文案并落盘通知（滑动自动开壁纸模糊） */
    private void stepLevelBy(int delta) {
        if (!prefs.getBoolean(KEY_BLUR_ENABLED, false)) return; // 总开关关时不可用，与滑块一致
        int cur = sbLevel.getProgress();
        int next = Math.max(0, Math.min(100, cur + delta));
        if (next == cur) return;
        if (!cbWallpaper.isChecked()) cbWallpaper.setChecked(true); // 调强度即视作开壁纸模糊
        sbLevel.setProgress(next);
        applyLevel(next);
    }

    /** 统一写入：壁纸层+文件夹层共用强度、刷新文案、即时通知 Launcher */
    private void applyLevel(int progress) {
        updateLevelLabel(progress);
        prefs.edit()
                .putInt(KEY_BLUR_LEVEL, progress)
                .putInt(KEY_INNER_BLUR_LEVEL, progress)
                .apply();
        notifyBlurChanged();
    }

    private static String descOf(int p) {
        if (p == 0) return "无模糊";
        if (p < 30) return "轻微";
        if (p < 60) return "中等";
        if (p < 85) return "明显";
        return "强烈";
    }

    /** 总开关关闭 → 两个子开关 + 滑块全部置灰；壁纸关闭 → 文件夹开关与滑块置灰 */
    private void applyChildrenEnabled(boolean global) {
        boolean wp = prefs.getBoolean(KEY_WALLPAPER_BLUR_ENABLED, true);
        cbWallpaper.setEnabled(global);
        cbFolder.setEnabled(global && wp);
        sbLevel.setEnabled(global && wp);
    }

    private void onToggleWallpaper(boolean enable) {
        prefs.edit().putBoolean(KEY_WALLPAPER_BLUR_ENABLED, enable).apply();
        // 壁纸关 → 文件夹毛玻璃强制关（不可独立开启）
        if (!enable && cbFolder.isChecked()) {
            cbFolder.setChecked(false);
            prefs.edit().putBoolean(KEY_INNER_BLUR_ENABLED, false).apply();
        }
        applyChildrenEnabled(prefs.getBoolean(KEY_BLUR_ENABLED, false));
        notifyBlurChanged();
    }

    private void onToggleFolder(boolean enable) {
        // 壁纸未开时不允许开启文件夹毛玻璃
        if (enable && !prefs.getBoolean(KEY_WALLPAPER_BLUR_ENABLED, true)) {
            cbFolder.setChecked(false);
            return;
        }
        prefs.edit().putBoolean(KEY_INNER_BLUR_ENABLED, enable).apply();
        notifyBlurChanged();
    }

    private void onToggleGlobal(boolean enable) {
        if (enable) {
            new AlertDialog.Builder(this)
                    .setTitle("确认开启全局毛玻璃？")
                    .setMessage("需要 root 权限写入 KernelSU 模块 system.prop。\n\n"
                            + "副作用：GPU 负载上升、发热、耗电加快。\n\n"
                            + "开启后需要重启设备才能生效，是否继续？")
                    .setPositiveButton("确认开启", (d, w) -> doEnableBlur())
                    .setNegativeButton("取消", (d, w) -> {
                        cbGlobal.setChecked(false);
                        applyChildrenEnabled(false);
                    })
                    .setCancelable(false)
                    .show();
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("确认关闭全局毛玻璃？")
                    .setMessage("将精确恢复写入前的 system.prop 状态并清除毛玻璃配置。\n"
                            + "需要重启设备才能完全恢复系统默认行为。")
                    .setPositiveButton("确认关闭", (d, w) -> doDisableBlur())
                    .setNegativeButton("取消", (d, w) -> {
                        cbGlobal.setChecked(true);
                        applyChildrenEnabled(true);
                    })
                    .setCancelable(false)
                    .show();
        }
    }

    private void doEnableBlur() {
        new Thread(() -> {
            if (!checkRoot()) {
                showToastAndReset("root 不可用，请检查 KernelSU/Magisk 授权", true);
                return;
            }
            String enableScript =
                    "HELPER=" + HELPER_DIR + "; " +
                            "MOD_DIR=$(for d in /data/adb/modules/*/; do " +
                            "[ \"$d\" = \"$HELPER/\" ] && continue; " +
                            "grep -qE 'crdroidhome71extension|phbz|com\\.phbz' \"$d/module.prop\" 2>/dev/null " +
                            "&& echo \"$d\" && break; " +
                            "done); " +
                            "if [ -z \"$MOD_DIR\" ]; then " +
                            "MOD_DIR=$HELPER; " +
                            "mkdir -p \"$MOD_DIR\"; " +
                            "printf 'id=crdroidhome71extension_blur\\nname=crdroidhome71extension Blur Helper\\n" +
                            "version=1.0\\nversionCode=1\\nauthor=phbz\\n" +
                            "description=Persist ro.sf.blurs_are_expensive=0 for Launcher blur\\n' " +
                            "> \"$MOD_DIR/module.prop\"; " +
                            "touch \"$MOD_DIR/skip_mount\"; " +
                            "fi; " +
                            "PROP=\"$MOD_DIR/system.prop\"; " +
                            "if [ -f \"$PROP\" ] && ! grep -q '" + MARKER + "' \"$PROP\"; then " +
                            "cp \"$PROP\" \"$PROP" + BAK_SUFFIX + "\"; " +
                            "fi; " +
                            "touch \"$PROP\"; " +
                            "grep -q '" + MARKER + "' \"$PROP\" || printf '# " + MARKER + "\\n' >> \"$PROP\"; " +
                            "sed -i '/^ro.sf.blurs_are_expensive=/d' \"$PROP\"; " +
                            "printf 'ro.sf.blurs_are_expensive=0\\n' >> \"$PROP\"; " +
                            "echo OK";
            boolean ok = runRootCommands(enableScript);
            if (ok) {
                prefs.edit().putBoolean(KEY_BLUR_ENABLED, true).apply();
                notifyBlurChanged();
                runOnUiThread(() -> {
                    cbGlobal.setChecked(true);
                    applyChildrenEnabled(true);
                    btnReboot.setVisibility(View.VISIBLE);
                    Toast.makeText(this, "已写入，重启后生效", Toast.LENGTH_SHORT).show();
                });
            } else {
                showToastAndReset("写入 system.prop 失败", true);
            }
        }).start();
    }

    private void doDisableBlur() {
        new Thread(() -> {
            if (!checkRoot()) {
                showToastAndReset("root 不可用，请检查 KernelSU/Magisk 授权", false);
                return;
            }
            String disableScript =
                    "for d in /data/adb/modules/*/; do " +
                            "PROP=\"$d/system.prop\"; " +
                            "[ -f \"$PROP\" ] || continue; " +
                            "grep -q '" + MARKER + "' \"$PROP\" || continue; " +
                            "sed -i '/^ro.sf.blurs_are_expensive=/d' \"$PROP\"; " +
                            "BAK=\"$PROP" + BAK_SUFFIX + "\"; " +
                            "if [ -f \"$BAK\" ]; then cat \"$BAK\" >> \"$PROP\"; rm -f \"$BAK\"; fi; " +
                            "if [ ! -s \"$PROP\" ] || ! grep -qv '^#' \"$PROP\"; then " +
                            "rm -f \"$PROP\"; " +
                            "fi; " +
                            "done; " +
                            "echo OK";
            boolean ok = runRootCommands(disableScript);
            // 无论脚本成败，配置层先把总开关关掉，避免卡死
            prefs.edit().putBoolean(KEY_BLUR_ENABLED, false).apply();
            notifyBlurChanged();
            runOnUiThread(() -> {
                cbGlobal.setChecked(false);
                applyChildrenEnabled(false);
                if (ok) btnReboot.setVisibility(View.VISIBLE);
                Toast.makeText(this, ok ? "已恢复，重启后完全生效" : "恢复脚本异常，配置已关闭",
                        Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void showToastAndReset(String msg, boolean globalChecked) {
        runOnUiThread(() -> {
            cbGlobal.setChecked(globalChecked);
            applyChildrenEnabled(globalChecked);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        });
    }

    private boolean checkRoot() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", "echo OK"});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            p.waitFor();
            return "OK".equals(line);
        } catch (Throwable t) {
            Log.w(TAG, "checkRoot fail", t);
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private boolean runRootCommands(String script) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su"});
            DataOutputStream os = new DataOutputStream(p.getOutputStream());
            os.writeBytes(script + "\n");
            os.writeBytes("exit\n");
            os.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) out.append(line);
            int code = p.waitFor();
            Log.i(TAG, "runRootCommands exit=" + code + " out=" + out);
            return code == 0;
        } catch (Throwable t) {
            Log.w(TAG, "runRootCommands fail", t);
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("重启系统？")
                .setMessage("重启后毛玻璃设置生效。")
                .setPositiveButton("重启", (d, w) -> runRootCommands("reboot"))
                .setNegativeButton("稍后", null)
                .show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /**
     * 步进图标：与 crDroid Home (CustomSeekBarPreference) 完全一致——
     * 用纯 ImageView + 私有 vector drawable（ic_custom_seekbar_plus / minus），
     * 不加任何按钮背景。drawable 内容照搬 crDroid 上游（24dp，pathData 一致），
     * fillColor 走主题属性，再由 colorFilter 二次染色保证深浅色自适应。
     */
    private ImageView makeStepIcon(boolean plus) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setMaxWidth(dp(48));
        iv.setMaxHeight(dp(48));
        int pad = dp(STEP_ICON_PAD_DP);
        iv.setPadding(pad, pad, pad, pad);
        iv.setImageResource(plus
                ? R.drawable.ic_custom_seekbar_plus
                : R.drawable.ic_custom_seekbar_minus);
        iv.setColorFilter(resolveColor(android.R.attr.textColorSecondary, 0xFF000000));
        iv.setContentDescription(plus ? "增加" : "减少");
        return iv;
    }

    private int resolveColor(int attr, int def) {
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(attr, tv, true)) {
            try { return tv.data; } catch (Exception ignored) { }
        }
        return def;
    }
}
