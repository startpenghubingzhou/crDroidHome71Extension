package com.phbz.crdroidhome71extension;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 一级菜单：扩展设置。
 * 含「桌面模糊」→ {@link DesktopBlurSettingsActivity}、
 *     「桌面图标」→ {@link IconSettingActivity}（Dock 数量 + 隐藏 Dock 复选框）、
 *     「关于」→ {@link AboutDialog} 三个二级入口。
 * 隐藏 Dock 已移入「桌面图标」页，本页不再放置。
 */
public class DesktopSettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUI();
    }

    private void buildUI() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(32), dp(24), dp(32));

        TextView title = new TextView(this);
        title.setText("扩展设置");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, dp(24));
        root.addView(title);

        root.addView(menuItem("桌面模糊", "全局毛玻璃 / 壁纸模糊 / 文件夹模糊",
                v -> startActivity(new Intent(this, DesktopBlurSettingsActivity.class))));

        root.addView(menuItem("桌面图标", "Dock 图标数量 / 隐藏 Dock",
                v -> startActivity(new Intent(this, IconSettingActivity.class))));

        root.addView(menuItem("关于", "应用信息 / 开源许可",
                v -> AboutDialog.show(this)));

        scroll.addView(root);
        setContentView(scroll);
    }

    private View menuItem(String main, String sub, View.OnClickListener click) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setClickable(true);
        item.setFocusable(true);
        item.setOnClickListener(click);
        item.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView tvMain = new TextView(this);
        tvMain.setText(main);
        tvMain.setTextSize(17);
        item.addView(tvMain,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tvSub = new TextView(this);
        tvSub.setText(sub);
        tvSub.setTextSize(12);
        tvSub.setGravity(Gravity.START);
        tvSub.setPadding(0, dp(2), 0, dp(8));
        tvSub.setTextColor(0xFF888888);
        item.addView(tvSub);

        return item;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
