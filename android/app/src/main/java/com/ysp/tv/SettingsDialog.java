package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.InputType;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * 直播源设置：内置服务开关 / 服务器地址 / 清晰度 / 更新 / 日志。
 *
 * <p>注意不要用 {@code setMessage + setItems} 的组合——部分 ROM 上
 * AlertDialog 会只渲染 message、把条目列表挤掉，用户就只能看到
 * 「当前地址」一行字却找不到任何可点的东西（v1.4.1 之前的实际踩坑）。
 * 这里用自定义 View，保证每一项都可见、可点。
 */
final class SettingsDialog {

    /** 设置改动后要界面配合做的事。 */
    interface Host {
        void onServiceToggled(boolean on);
        /** 直播源地址改了，重新拉列表。 */
        void onServerChanged();
        void onQualityChanged();
        void checkServiceUpdate();
        void checkAppUpdate();
    }

    private static final int LINK = 0xFF7CD4FF, GREY = 0xFF8890A0;

    private final Activity act;
    private final Host host;
    private final float d;
    private LinearLayout box;
    private AlertDialog dialog;

    private SettingsDialog(Activity act, Host host) {
        this.act = act;
        this.host = host;
        d = act.getResources().getDisplayMetrics().density;
    }

    static void show(Activity act, Host host) {
        new SettingsDialog(act, host).build();
    }

    private void build() {
        final boolean on = BuiltinService.enabled(act);
        final boolean compat = BuiltinService.runtimeCompatible();
        int pad = (int) (22 * d);
        box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        label(BuiltinService.deviceReport(act)
                + "\n当前地址：" + IptvSource.server(act)
                + "\n前台服务：" + status("node-fg.txt")
                + "\n服务心跳：" + heartbeatAge(), 13, GREY);

        TextView toggle = row("内置直播源服务：" + (on ? "已开启（点此关闭）" : "已关闭（点此开启）")
                + (compat ? "" : "　⚠ 本机不支持"), this::toggleService);
        if (!compat) toggle.setTextColor(0xFFFFB74D);
        toggle.setPadding(0, (int) (16 * d), 0, (int) (16 * d));

        row("修改直播源地址（可指向 NAS / 局域网服务器）", () -> {
            dialog.dismiss();
            editServer();
        });

        final TextView[] quality = new TextView[1];
        quality[0] = row("央视频网页频道清晰度：" + WebQuality.label(act), () -> {
            WebQuality.next(act);
            quality[0].setText("央视频网页频道清晰度：" + WebQuality.label(act) + "（换台后生效）");
            host.onQualityChanged();
        });

        row("打开内置服务管理后台", () -> {
            dialog.dismiss();
            openAdmin();
        });
        row("检查内置服务更新", () -> {
            dialog.dismiss();
            Ui.toastLong(act, "正在检查更新…（直连 GitHub 可能较慢，最长约 40 秒）");
            host.checkServiceUpdate();
        });
        row("检查应用更新（下载新 APK）", () -> {
            dialog.dismiss();
            Ui.toastLong(act, "正在检查应用更新…");
            host.checkAppUpdate();
        });
        row("查看内置服务日志", this::showLog);
        row("重看开源说明", () -> StartupDialogs.reviewNotice(act));

        // 管理后台 + 局域网订阅（服务开启时才有意义）
        final String ip = on ? lanIp() : null;
        if (ip != null) {
            final String base = "http://" + ip + ":" + IptvSource.LOCAL_PORT;
            final String urls = "管理后台：" + base + "/admin\n局域网订阅：" + base + "/interface.m3u";
            TextView lan = label(urls + "\n（点此复制，同一 WiFi 的设备填入即可看）", 14, 0xFF9DB2D6);
            lan.setPadding(0, (int) (6 * d), 0, (int) (12 * d));
            lan.setOnClickListener(v -> {
                Ui.copy(act, urls);
                Ui.toast(act, "已复制管理后台与订阅地址");
            });
        } else {
            label("开启内置服务后，这里会显示管理后台地址\n与局域网订阅地址，供同一 WiFi 下的设备使用", 14, 0xFF9DB2D6)
                    .setPadding(0, (int) (6 * d), 0, (int) (12 * d));
        }

        label("内置服务在本机跑 Node.js 聚合直播源：首次开启要先解压约 20MB 代码，"
                + "随后频道会分批出现在「内置源」页签；以后启动会先显示上次的列表。\n\n"
                + "若本机不支持，可在 NAS 等局域网设备上跑同一服务，"
                + "然后在这里把地址改成它即可。", 13, GREY);

        // 手机横屏高度小，设置内容必须能滚动，否则下半截被截断且滑不动
        ScrollView scroll = new ScrollView(act);
        scroll.setFillViewport(true);
        scroll.addView(box);
        dialog = new AlertDialog.Builder(act)
                .setTitle("直播源设置")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(WindowManager.LayoutParams.WRAP_CONTENT,
                    (int) (act.getResources().getDisplayMetrics().heightPixels * 0.92f));
        }
        toggle.requestFocus();
    }

    private TextView label(String text, int sp, int color) {
        TextView t = new TextView(act);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        box.addView(t, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    /** 操作行：遥控器可聚焦 + 焦点高亮（盒子上无触屏，靠方向键 + OK）。 */
    private TextView row(String text, Runnable onClick) {
        final TextView t = label(text, 16, LINK);
        t.setPadding(0, 0, 0, (int) (16 * d));
        t.setFocusable(true);
        t.setOnClickListener(v -> onClick.run());
        t.setOnFocusChangeListener((v, focused) -> {
            GradientDrawable g = null;
            if (focused) {
                g = new GradientDrawable();
                g.setColor(0xFF1A6FE8);
                g.setCornerRadius(8f);
            }
            t.setBackground(g);
        });
        return t;
    }

    private void toggleService() {
        if (!BuiltinService.runtimeCompatible()) {
            Ui.toastLong(act, BuiltinService.incompatibleReason() + "，无法启用");
            return;
        }
        boolean on = !BuiltinService.enabled(act);
        BuiltinService.setEnabled(act, on);
        dialog.dismiss();
        host.onServiceToggled(on);
    }

    // ===================== 服务器地址 =====================

    /** 手动指定 iptv 服务器地址（局域网 NAS / 其它设备）。 */
    private void editServer() {
        final EditText input = new EditText(act);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        input.setHint(IptvSource.LOCAL_SERVER + "（内置）");
        input.setText(IptvSource.server(act));
        input.setTextSize(16);
        new AlertDialog.Builder(act)
                .setTitle("直播源地址")
                .setMessage("留空或填 " + IptvSource.LOCAL_SERVER + " 表示用内置服务；\n"
                        + "也可填局域网其它机器的地址，例如：\n"
                        + "http://192.168.31.3:1905（群晖 NAS 上已部署的同款服务）\n\n"
                        + "保存后会立即拉取该地址的 /interface.m3u 播放列表。")
                .setView(input)
                .setPositiveButton("保存并刷新", (dlg, w) -> {
                    IptvSource.setServer(act, input.getText().toString());
                    Ui.toast(act, "正在拉取直播源…");
                    host.onServerChanged();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 用系统浏览器打开服务的管理后台。不复用主 WebView：它正在播放。
     * 先探一下端口，连不上就提示，别让用户对着浏览器空白页发呆。
     */
    private void openAdmin() {
        final String base = IptvSource.server(act).replaceAll("/+$", "");
        final boolean local = IptvSource.isLocal(act);
        new Thread(() -> {
            boolean up = false;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/").openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                c.getResponseCode();
                c.disconnect();
                up = true;
            } catch (Throwable ignored) {
            }
            final boolean reachable = up;
            act.runOnUiThread(() -> {
                if (act.isFinishing()) return;
                if (!reachable && local) {
                    Ui.toastLong(act, "内置直播源服务尚未就绪，请先开启服务并等待加载完成");
                    return;
                }
                try {
                    act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(base + "/admin"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable t) {
                    Ui.toastLong(act, "没有可用的浏览器，无法打开管理后台");
                }
            });
        }, "ysp-admin").start();
    }

    /** 取本机在局域网里的 IP（如 192.168.x.x），取不到返回 null。 */
    private static String lanIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ===================== 服务状态与日志 =====================

    /** 服务进程写在私有目录里的状态文件。 */
    private String status(String name) {
        File f = new File(act.getFilesDir(), name);
        if (!f.exists()) return "（无记录）";
        try {
            String s = Io.text(f).trim();
            return s.isEmpty() ? "（空）" : s;
        } catch (Throwable t) {
            return "（读取失败）";
        }
    }

    private String heartbeatAge() {
        try {
            long age = (System.currentTimeMillis() - Long.parseLong(status("node-heartbeat.txt"))) / 1000;
            return age + " 秒前" + (age > 15 ? "（进程可能被冻结/已死）" : "（进程活着）");
        } catch (NumberFormatException e) {
            return "（无）";
        }
    }

    private void showLog() {
        String text;
        File f = new File(act.getFilesDir(), "node.log");
        if (f.length() == 0) {
            text = "暂无日志。开启内置服务后，Node 的输出会记录在这里。";
        } else {
            try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                byte[] buf = new byte[(int) Math.min(r.length(), 60000)];   // 只看结尾
                r.seek(r.length() - buf.length);
                r.readFully(buf);
                text = new String(buf, StandardCharsets.UTF_8);
            } catch (Throwable t) {
                text = "读取日志失败：" + t;
            }
        }
        final String log = text + "\n\n===== 系统退出记录 =====\n" + CrashGuard.lastExitInfo(act);
        TextView tv = new TextView(act);
        tv.setText(log);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextIsSelectable(true);
        int pad = (int) (16 * d);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView sv = new ScrollView(act);
        sv.addView(tv);
        new AlertDialog.Builder(act)
                .setTitle("内置服务日志")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制", (dlg, w) -> Ui.copy(act, log))
                .show();
    }
}
