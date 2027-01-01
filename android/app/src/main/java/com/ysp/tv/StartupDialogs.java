package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 启动阶段的各种弹窗：开源说明、迁移提示、启动失败、上次异常、网页内核过旧。 */
final class StartupDialogs {

    private static final String TAG = "ysp-tv";
    private static final String KEY_HIDDEN = "startup_notice_hidden";
    private static final String KEY_YOUSHI = "youshi_notice_2_1_1_shown";
    private static final String YOUSHI_URL = "https://mp.weixin.qq.com/s/InCBFlkR8FR9M4VLbGHFHw";

    private StartupDialogs() {}

    /** 启动时的说明弹窗，没有要弹的就直接执行 after。 */
    static void notice(Activity act, Runnable after) {
        // 仅 2.1.1 首次启动强制显示一次优视直播迁移提示；后续版本恢复原弹窗。
        if (youshiPending(act)) showNotice(act, true, after);
        else if (Ui.prefs(act).getBoolean(KEY_HIDDEN, false)) after.run();
        else showNotice(act, false, after);
    }

    /** 设置里重看开源说明（忽略不再提示）。 */
    static void reviewNotice(Activity act) {
        showNotice(act, false, () -> {});
    }

    private static boolean youshiPending(Activity act) {
        try {
            return act.getPackageManager().getPackageInfo(act.getPackageName(), 0)
                    .versionName.startsWith("2.1.1") && !Ui.prefs(act).getBoolean(KEY_YOUSHI, false);
        } catch (Throwable t) {
            return false;
        }
    }

    private static TextView text(Activity act, String s, float sp) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    /** 横屏（电视）左文案右二维码，竖屏（手机）上下排；按返回键也能关。 */
    private static void showNotice(final Activity act, final boolean youshi, final Runnable after) {
        try {
            android.util.DisplayMetrics dm = act.getResources().getDisplayMetrics();
            float density = dm.density;
            int pad = (int) (20 * density);
            int wrap = ViewGroup.LayoutParams.WRAP_CONTENT, match = ViewGroup.LayoutParams.MATCH_PARENT;
            boolean landscape = dm.widthPixels > dm.heightPixels;
            // 字号/二维码按屏幕自适应：手机(小屏)小字，电视(大屏)大字
            float swDp = Math.min(dm.widthPixels, dm.heightPixels) / density;
            float scale = swDp >= 720 ? 1.0f : (swDp >= 600 ? 0.85f : 0.68f);

            LinearLayout layout = new LinearLayout(act);
            layout.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            layout.setPadding(pad, pad, pad, pad);

            TextView body = text(act, youshi
                    ? "「电视直播」的后续版本「优视直播」已发布。手机可安装本地源服务器版，为电视、盒子提供直播源；电视和盒子建议安装电视版，更轻、更好装、开箱即用。\n\n"
                            + "建议切换到优视直播使用；不想切换也可继续使用本应用。本次升级仅弹窗提示，不影响原有功能。\n\n"
                            + "公众号文章：《开源播放器「优视直播」：手机变源服务器 + 电视四级菜单，看电视安装即用》\n" + YOUSHI_URL
                            + "\n点下方「获取优视直播」打开文章，通过文章获取下载链接；也可扫码关注公众号。"
                    : "本软件为开源软件，免费使用，禁止商用倒卖。\n\n"
                            + "基于开源项目二次开发，遵循原项目开源协议。\n\n"
                            + "所有资源均来源于网络收集，仅供学习交流使用。\n\n"
                            + "资源版权归原作者所有，如有侵权请联系删除。\n\n"
                            + "关注作者公众号获取更新与反馈。",
                    (landscape ? 18 : 16) * scale);
            body.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams bodyLp = landscape
                    ? new LinearLayout.LayoutParams(0, wrap, 1f)
                    : new LinearLayout.LayoutParams(match, wrap);
            if (landscape) bodyLp.rightMargin = pad;
            else bodyLp.bottomMargin = pad;
            layout.addView(body, bodyLp);

            LinearLayout qrCol = new LinearLayout(act);
            qrCol.setOrientation(LinearLayout.VERTICAL);
            qrCol.setGravity(Gravity.CENTER_HORIZONTAL);
            int qrSize = (int) ((landscape ? 250 : 220) * scale * density);
            ImageView qr = new ImageView(act);
            qr.setImageResource(R.drawable.wechat_qr);
            qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qr.setAdjustViewBounds(true);
            qr.setBackgroundColor(0xFFFFFFFF);
            int qrPad = (int) (8 * density);
            qr.setPadding(qrPad, qrPad, qrPad, qrPad);
            qr.setContentDescription("公众号二维码");
            qrCol.addView(qr, new LinearLayout.LayoutParams(qrSize, qrSize));

            TextView caption = text(act, "微信扫码关注公众号「折腾开源笔记」", (landscape ? 16 : 14) * scale);
            caption.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(wrap, wrap);
            capLp.topMargin = (int) (10 * density);
            qrCol.addView(caption, capLp);

            if (!youshi) {
                CheckBox noMore = new CheckBox(act);
                noMore.setText("不再提示");
                noMore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16 * scale);
                noMore.setChecked(Ui.prefs(act).getBoolean(KEY_HIDDEN, false));
                // 勾选即落盘，不能等点「知道了」：用户可能直接按返回或 HOME
                noMore.setOnCheckedChangeListener((b, checked) ->
                        Ui.prefs(act).edit().putBoolean(KEY_HIDDEN, checked).commit());
                qrCol.addView(noMore);
            }
            layout.addView(qrCol, new LinearLayout.LayoutParams(landscape ? wrap : match, wrap));

            ScrollView scroll = new ScrollView(act);
            scroll.addView(layout);

            AlertDialog.Builder builder = new AlertDialog.Builder(act)
                    .setTitle(youshi ? "优视直播已上线" : "开源说明")
                    .setView(scroll)
                    .setPositiveButton(youshi ? "继续使用" : "知道了", null)
                    .setOnDismissListener(d -> {
                        if (youshi) Ui.prefs(act).edit().putBoolean(KEY_YOUSHI, true).commit();
                        after.run();
                    });
            if (youshi) builder.setNegativeButton("获取优视直播", (d, w) -> {
                try {
                    act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(YOUSHI_URL)));
                } catch (Throwable t) {
                    Ui.toastLong(act, "请扫码关注公众号「折腾开源笔记」，在公众号文章中获取下载链接");
                }
            });
            AlertDialog dialog = builder.show();
            // 遥控器默认焦点落在正按钮（迁移提示为「继续使用」），OK 即可关闭
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok != null) ok.requestFocus();
        } catch (Throwable t) {
            Log.w(TAG, "startup notice failed", t);
            after.run();
        }
    }

    /** 启动阶段就崩了：给一个原生对话框（不依赖 WebView），把原因说清楚。 */
    static void startupError(final Activity act, Throwable t) {
        try {
            new AlertDialog.Builder(act)
                    .setTitle("启动失败")
                    .setMessage("启动时发生错误，应用无法继续运行。\n\n"
                            + "错误类型：" + t.getClass().getSimpleName() + "\n"
                            + "信息：" + t.getMessage() + "\n\n"
                            + "详细信息已保存，可反馈给开发者。")
                    .setCancelable(false)
                    .setPositiveButton("退出", (d, w) -> act.finish())
                    .show();
        } catch (Throwable ignored) {
            act.finish();
        }
    }

    /**
     * 上一次启动没有正常走完（多半是原生库加载时被系统杀掉）。
     * 把系统记录的退出原因（ApplicationExitInfo，native 崩溃也能查到）
     * 和当前设备信息一起摆出来，避免用户继续对着黑屏猜。
     */
    static void lastBootFailed(final Activity act) {
        final String crash = CrashGuard.lastCrash(act);
        final String exit = CrashGuard.lastExitInfo(act);
        final String device = BuiltinService.deviceReport(act);
        StringBuilder sb = new StringBuilder();
        sb.append("上一次启动没有正常完成。\n\n");
        sb.append("系统记录的退出原因：\n").append(exit).append('\n');
        if (crash.length() > 0) {
            sb.append("\n应用内捕获的异常：\n")
              .append(crash.length() > 1200 ? crash.substring(0, 1200) + "\n…" : crash);
        }
        sb.append("\n————\n").append(device)
          .append("\n\n诊断日志位置：/sdcard/Android/data/com.ysp.tv/files/");

        new AlertDialog.Builder(act)
                .setTitle("上次启动异常")
                .setMessage(sb.toString())
                .setPositiveButton("知道了", (d, w) -> CrashGuard.clearCrash(act))
                .setNeutralButton("复制诊断信息", (d, w) -> {
                    Ui.copy(act, device + "\n\n退出原因：\n" + exit + "\n\n" + crash);
                    Ui.toast(act, "已复制");
                })
                .setNegativeButton(BuiltinService.enabled(act) ? "关闭内置服务" : null, (d, w) -> {
                    BuiltinService.setEnabled(act, false);
                    CrashGuard.clearCrash(act);
                    Ui.toastLong(act, "已关闭内置直播源服务，重启应用后生效");
                })
                .show();
    }

    /** 网页内核太旧：直接告诉用户，别让他对着黑屏等。major = 0 表示连版本号都没报出来。 */
    static void oldWebView(final Activity act, String version, int major, int need, final Runnable go) {
        new AlertDialog.Builder(act)
                .setTitle("网页内核版本过旧")
                .setMessage("检测到本机网页内核版本：" + (version.isEmpty() ? "未知" : version)
                        + "（Android System WebView / Chrome）\n\n"
                        + (major == 0
                                ? "系统没能报出 Chrome 版本号，说明网页内核非常旧。\n\n"
                                : "央视频的直播播放器需要内核主版本 ≥ " + need + "，当前 " + major
                                        + " 很可能黑屏或一直转圈。\n\n")
                        + "建议到电视的应用商店（或「设置 → 应用 → Android System WebView」）"
                        + "把系统 WebView / Chrome 更新到最新版，再回到本应用。\n\n"
                        + "仍要继续吗？（不推荐）")
                .setCancelable(false)
                .setPositiveButton("仍然继续", (d, w) -> go.run())
                .setNegativeButton("退出", (d, w) -> act.finish())
                .show();
    }
}
