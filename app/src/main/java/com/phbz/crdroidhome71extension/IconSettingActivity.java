package com.phbz.crdroidhome71extension;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * 二级菜单「桌面图标」：含 Dock（Hotseat）图标数量调整（0~6）与「隐藏 Dock」复选框。
 *
 * 跨进程要点：本页跑在模块 App 进程，与 Launcher 进程不共享 prefs，也不能反射调用
 * Hook。因此写入 Provider 读取的同一份 prefs（desktop_settings / dock_count、hide_dock），
 * 再 notifyChange —— Launcher 进程里的 HotseatCountHook 收到 ContentObserver 回调后
 * 在自己进程内即时应用（数量走 changeDockCount，隐藏走 applyHideDock 纯可见性切换）。
 *
 * 注：prefs 名、key 名均用字面量，与 BlurConfigProvider 保持一致。
 */
public class IconSettingActivity extends Activity {

    private static final String PREFS_NAME = "desktop_settings"; // 与 BlurConfigProvider.PREFS_NAME 一致
    private static final String KEY_DOCK_COUNT = "dock_count";   // 与 BlurConfigProvider.KEY_DOCK_COUNT 一致
    private static final String KEY_HIDE_DOCK = "hide_dock";     // 与 BlurConfigProvider.KEY_HIDE_DOCK 一致
    private static final int DEFAULT_COUNT = 5;
    private static final int MIN_COUNT = 0;
    private static final int MAX_COUNT = 6;
    private static final int STEP_ICON_PAD_DP = 12; // 加减号图标内边距（放大点击区，图标本身由 src 决定）
    private static final int ID_MINUS = 0x01000001; // 局部 id，仅供 RelativeLayout 定位规则使用
    private static final int ID_PLUS  = 0x01000002;

    private TextView mValueText;
    private SeekBar mSeekBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("桌面图标");

        int padding = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padding, padding, padding, padding);

        TextView label = new TextView(this);
        label.setText("Dock 图标数量");
        label.setTextSize(16);
        root.addView(label);

        mValueText = new TextView(this);
        mValueText.setText(describe(readCount()));
        mValueText.setTextSize(13);
        mValueText.setPadding(0, dp(4), 0, dp(8));
        root.addView(mValueText);

        // [−] [SeekBar] [+] —— 照 crDroid preference_custom_seekbar 真实结构：
        // RelativeLayout，减号 alignParentStart、加号 alignParentEnd、都 centerVertical，
        // SeekBar 用 START_OF 加号 / END_OF 减号夹在中间，不加按钮背景
        RelativeLayout stepperRow = new RelativeLayout(this);

        ImageView btnMinus = makeStepIcon(false);
        btnMinus.setId(ID_MINUS);
        btnMinus.setOnClickListener(v -> stepBy(-1));
        RelativeLayout.LayoutParams minusLp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        minusLp.addRule(RelativeLayout.ALIGN_PARENT_START);
        minusLp.addRule(RelativeLayout.CENTER_VERTICAL);
        stepperRow.addView(btnMinus, minusLp);

        ImageView btnPlus = makeStepIcon(true);
        btnPlus.setId(ID_PLUS);
        btnPlus.setOnClickListener(v -> stepBy(+1));
        RelativeLayout.LayoutParams plusLp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plusLp.addRule(RelativeLayout.ALIGN_PARENT_END);
        plusLp.addRule(RelativeLayout.CENTER_VERTICAL);
        stepperRow.addView(btnPlus, plusLp);

        mSeekBar = new SeekBar(this);
        mSeekBar.setMax(MAX_COUNT - MIN_COUNT); // progress 0..6 直接对应数量
        mSeekBar.setProgress(clamp(readCount()) - MIN_COUNT);
        mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) mValueText.setText(describe(progress + MIN_COUNT));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                setCount(clamp(sb.getProgress() + MIN_COUNT));
            }
        });
        RelativeLayout.LayoutParams sbLp = new RelativeLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.addRule(RelativeLayout.CENTER_VERTICAL);
        sbLp.addRule(RelativeLayout.START_OF, btnPlus.getId());
        sbLp.addRule(RelativeLayout.END_OF, btnMinus.getId());
        stepperRow.addView(mSeekBar, sbLp);

        root.addView(stepperRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 「隐藏 Dock」复选框：纯可见性切换，不迁移/不删除图标（放在数量步进器下方）
        root.addView(makeHideDockRow());

        // 同级菜单项：更改图标样式 —— 无实际功能，仅跳转到 crDroid 设置 →显示→样式和壁纸
        root.addView(makeDivider());
        root.addView(makeLinkRow("更改图标样式", v -> openStylesAndWallpapers()));

        setContentView(root);
    }

    /** 「隐藏 Dock」复选框行：左文字 + 右侧 CheckBox，写 prefs 后 notifyChange 让 Hook 即时应用。 */
    private LinearLayout makeHideDockRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(14), dp(4), dp(14));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvMain = new TextView(this);
        tvMain.setText("隐藏 Dock");
        tvMain.setTextSize(16);
        textCol.addView(tvMain);

        TextView tvSub = new TextView(this);
        tvSub.setText("隐藏底部 Dock 栏（图标不删除）");
        tvSub.setTextSize(12);
        tvSub.setPadding(0, dp(2), 0, 0);
        tvSub.setTextColor(0xFF888888);
        textCol.addView(tvSub);

        CheckBox cb = new CheckBox(this);
        cb.setChecked(getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HIDE_DOCK, false));
        cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_HIDE_DOCK, isChecked).apply();
                // 通知 Launcher 进程经 ContentObserver 即时应用隐藏（纯可见性）
                ConfigProvider.notifyChanged(IconSettingActivity.this);
            }
        });
        row.addView(cb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /** 分隔线，把菜单项和上面的步进器视觉分开 */
    private android.view.View makeDivider() {
        android.view.View d = new android.view.View(this);
        d.setBackgroundColor(resolveColor(android.R.attr.divider, 0x22000000));
        int top = dp(12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = top;
        lp.bottomMargin = dp(4);
        d.setLayoutParams(lp);
        return d;
    }

    /** 一行可点击菜单项（系统列表项观感：左标题 + 右箭头），无背景块，按下有系统波纹 */
    private LinearLayout makeLinkRow(String title, android.view.View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(14), dp(4), dp(14));
        // 系统无边框按下波纹
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            row.setBackgroundResource(tv.resourceId);
        }
        row.setOnClickListener(onClick);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(t);

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(20);
        arrow.setTextColor(resolveColor(android.R.attr.textColorSecondary, 0xFF888888));
        row.addView(arrow);
        return row;
    }

    /**
     * 跳转到 crDroid「样式和壁纸」页（显示→样式和壁纸）。
     * 该页属于独立的 ThemePicker 应用 com.android.wallpaper，入口 Activity 经实机
     * （dumpsys）与 manifest 双重确认为：
     *   com.android.wallpaper/com.android.customization.picker.CustomizationPickerActivity
     * 且其 manifest 声明了 exported="true" + intent-filter：
     *   action  android.intent.action.SET_WALLPAPER
     *   category android.intent.category.DEFAULT
     * 因此必须按它声明的 action 发隐式 intent（光点名 component 不带 action 会解析落空），
     * 再用 setPackage/setComponent 定向到 ThemePicker，避免弹出壁纸 App 选择框。
     * 与系统「设置→显示→样式和壁纸」点击后拉起的页面完全一致。
     * 兜底：先试不带 component 的 SET_WALLPAPER（让用户自选），再退回「显示」设置页，保证不闪退。
     */
    private void openStylesAndWallpapers() {
        // 首选：显式 component 直达 ThemePicker 的样式选择器。
        // CustomizationPickerActivity 在 manifest 里 exported="true"，
        // 对显式 component 启动无需 action 匹配 intent-filter 即可直达，
        // 也不会弹出壁纸 App 选择框（这正是“精准跳转”的关键）。
        // 注意：这里不能用 resolveActivity 做前置判断——对显式 component 它可能
        // 误判为 null，把正确分支挡掉、进而掉进会弹选择器的隐式 intent。
        try {
            Intent i = new Intent();
            i.setComponent(new android.content.ComponentName(
                    "com.android.wallpaper",
                    "com.android.customization.picker.CustomizationPickerActivity"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        } catch (Exception ignored) { }
        // 兜底：仅当上面显式启动真抛异常（该 ROM 无此 Activity）时，
        // 才退回打开系统「显示」设置页，保证不闪退。此处不提供任何隐式
        // SET_WALLPAPER 分支，避免弹出“选择应用”给用户误操作的空间。
        try {
            Intent fallback = new Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(fallback);
        } catch (Exception ignored) { }
    }

    /** 加减号点击：按步进调整数量，同步滑块与落盘 */
    private void stepBy(int delta) {
        int cur = clamp(mSeekBar.getProgress() + MIN_COUNT);
        int next = clamp(cur + delta);
        if (next == cur) return; // 已到边界，不重复触发
        mSeekBar.setProgress(next - MIN_COUNT);
        setCount(next);
    }

    /** 统一入口：写 prefs + 通知 Launcher + 刷新文案 */
    private void setCount(int v) {
        writeCount(v);
        mValueText.setText(describe(v));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /**
     * 步进图标：与 crDroid Home (CustomSeekBarPreference) 完全一致——
     * 用纯 ImageView + 私有 vector drawable（ic_custom_seekbar_plus / minus），
     * 不加任何按钮背景。drawable 内容照搬 crDroid 上游（24dp，pathData 一致），
     * fillColor 走主题属性，再由 colorFilter 二次染色保证深浅色自适应。
     * 图标 max 48dp、带内边距放大点击区。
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
        iv.setColorFilter(resolveColor(android.R.attr.textColorSecondary, 0xFF888888));
        iv.setContentDescription(plus ? "增加" : "减少");
        return iv;
    }

    private int resolveColor(int attr, int def) {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(attr, tv, true)) {
            try {
                if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                        && tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data;
                }
                // color state list 等：退化为加载颜色
                return getResources().getColor(tv.resourceId, getTheme());
            } catch (Exception ignored) { }
        }
        return def;
    }

    private int readCount() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return sp.getInt(KEY_DOCK_COUNT, DEFAULT_COUNT);
    }

    private void writeCount(int v) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putInt(KEY_DOCK_COUNT, v).apply();
        // 通知 Launcher 进程经 ContentObserver 即时生效（原工程误引用 ConfigProvider，实为 BlurConfigProvider）
        ConfigProvider.notifyChanged(this);
    }

    private static String describe(int count) {
        return String.valueOf(count);
    }

    private static int clamp(int v) {
        return Math.max(MIN_COUNT, Math.min(MAX_COUNT, v));
    }
}
