package com.phbz.crdroidhome71extension;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;

import android.app.AlertDialog;

/**
 * 「关于」对话框：显示应用名称、版本号、作者，并声明 MIT 许可证及链接。
 * 应用名与版本号从 PackageManager 动态读取，无需手写，升级后自动同步。
 */
public final class AboutDialog {

    // MIT 许可证全文链接（MIT License 官方文本由 OSI 维护）
    private static final String MIT_LICENSE_URL = "https://opensource.org/license/mit/";

    private AboutDialog() { /* 工具类，不实例化 */ }

    public static void show(Context context) {
        if (context == null) return;

        final String appName;
        final String versionName;
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(context.getPackageName(), 0);
            appName = String.valueOf(pm.getApplicationLabel(pi.applicationInfo));
            versionName = pi.versionName == null ? "?" : pi.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            // 理论上拿不到自身包名不可能发生，兜底即可
            new AlertDialog.Builder(context)
                    .setTitle(R.string.about_title)
                    .setMessage(R.string.about_unavailable)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }

        View view = LayoutInflater.from(context).inflate(R.layout.dialog_about, null);

        TextView tvAppName = view.findViewById(R.id.tv_about_app_name);
        TextView tvVersion = view.findViewById(R.id.tv_about_version);
        TextView tvAuthor = view.findViewById(R.id.tv_about_author);
        TextView tvLicense = view.findViewById(R.id.tv_about_license);

        tvAppName.setText(appName);
        tvVersion.setText(context.getString(R.string.about_version_format, versionName));
        tvAuthor.setText(context.getString(R.string.about_author_format,
                context.getString(R.string.about_author_name)));

        // 许可证说明带可点击链接：让 TextView 中的 <a> 标签生效
        tvLicense.setText(Html.fromHtml(
                context.getString(R.string.about_license_html, MIT_LICENSE_URL),
                Html.FROM_HTML_MODE_LEGACY));
        tvLicense.setMovementMethod(LinkMovementMethod.getInstance());
        // 点击整段也直接打开浏览器（兜底，防止用户没点到链接文字上）
        tvLicense.setOnClickListener(v -> openUrl(context, MIT_LICENSE_URL));

        new AlertDialog.Builder(context)
                .setTitle(R.string.about_title)
                .setView(view)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static void openUrl(Context context, String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception ignored) {
            // 无浏览器等极端情况静默失败，不崩
        }
    }
}
