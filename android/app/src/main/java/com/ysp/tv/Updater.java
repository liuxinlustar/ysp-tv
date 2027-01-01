package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内置 iptv 服务自动更新。
 *
 * <p>更新对象是 App 私有目录里的服务代码（filesDir/iptv），不是 APK 本身：
 * <ul>
 *   <li>检查：GitHub API 拉最新 release 的 tag（v4.73.0），与本地 package.json 版本比对；
 *       API 不通时回落 raw.githubusercontent.com 上的 package.json；每天最多查一次。</li>
 *   <li>提示：有新版弹窗（TV 遥控器 / 手机触屏都能点），展示版本号和更新说明。</li>
 *   <li>更新：下载 tag 的源码 zip → 解压到临时目录 → 换目录（保留 node_modules 与
 *       台标缓存）→ 标记待重启。Node 运行时无法在同进程热重启，重启应用后生效。</li>
 * </ul>
 */
public final class Updater {

    public interface Listener {
        /** 发现新版本（主线程）。 */
        void onUpdateAvailable(String current, String latest, String notes);

        /** 更新结果（主线程）。ok=true 已替换完成，需重启应用。 */
        void onUpdateDone(boolean ok, String message);
    }

    private static final String TAG = "ysp-upd";
    private static final String KEY_LAST_CHECK = "iptv_upd_last";
    private static final String KEY_SKIP_VERSION = "iptv_upd_skip";
    private static final String KEY_AUTO_DISABLED = "iptv_upd_auto_disabled";

    private static final String RELEASE_API =
            "https://api.github.com/repos/akiralereal/iptv/releases/latest";
    private static final String RAW_VERSION =
            "https://raw.githubusercontent.com/akiralereal/iptv/main/package.json";
    private static final String ZIP_PRIMARY =
            "https://github.com/akiralereal/iptv/archive/refs/tags/";
    private static final String ZIP_FALLBACK =
            "https://codeload.github.com/akiralereal/iptv/zip/refs/tags/";

    private static final long CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L;
    private static final int TIMEOUT_MS = 20_000;
    private static final String USER_AGENT = "ysp-tv-app";

    private static final ExecutorService pool = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean busy = new AtomicBoolean(false);

    private Updater() {}

    // ===================== 检查 =====================

    /** 静默检查（限频 24h，跳过用户点过「忽略」的版本）。 */
    public static void checkSilently(final Activity act, final Listener l) {
        final Context ctx = act.getApplicationContext();
        // 没在用内置服务、或当前 App 自带的代码还没解压时，提示更新毫无意义
        if (!BuiltinService.enabled(ctx) || !IptvSource.isLocal(ctx) || !NodeRunner.codeCurrent(ctx)) return;
        // 用户在升级弹窗点过「取消」后不再自动检查弹出，后续手动检查
        if (Ui.prefs(ctx).getBoolean(KEY_AUTO_DISABLED, false)) return;
        long last = Ui.prefs(ctx).getLong(KEY_LAST_CHECK, 0);
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return;
        checkNow(act, l, true);
    }

    /** 手动检查（设置里点「检查更新」）。 */
    public static void checkNow(final Activity act, final Listener l, final boolean silent) {
        if (!NodeRunner.codeCurrent(act)) {
            if (!silent && l != null) l.onUpdateDone(false, "内置服务还没解压，开启并等它启动后再试");
            return;
        }
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                String latest = null, notes = null;
                try {
                    JSONObject rel = new JSONObject(Io.getText(RELEASE_API, USER_AGENT, TIMEOUT_MS));
                    latest = rel.getString("tag_name");
                    notes = rel.optString("name");
                } catch (Throwable t) {
                    Log.w(TAG, "release api failed", t);
                }
                if (latest == null) {
                    try {
                        // 下载按 tag 拼地址，tag 带 v
                        latest = "v" + new JSONObject(Io.getText(RAW_VERSION, USER_AGENT, TIMEOUT_MS))
                                .getString("version");
                    } catch (Throwable t2) {
                        Log.w(TAG, "raw fallback failed", t2);
                    }
                }
                // 查成功才记时间，否则一次断网就会让自动检查停一整天
                if (latest != null) {
                    Ui.prefs(act.getApplicationContext())
                            .edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
                }
                final String fLatest = latest;
                final String fNotes = notes;
                
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l == null) return;
                        if (fLatest == null) {
                            if (!silent) l.onUpdateDone(false, "网络不通");
                            return;
                        }
                        String cur = currentVersion(act.getApplicationContext());
                        if (!isNewer(fLatest, cur)
                                || (silent && isSkipped(act.getApplicationContext(), fLatest))) {
                            if (!silent) l.onUpdateDone(true, "已是最新版本 " + cur);
                            return;
                        }
                        l.onUpdateAvailable(cur, fLatest, fNotes);
                    }
                });
            }
        });
    }

    // ===================== 下载更新 =====================

    /** 下载并替换服务代码。只允许一个并发更新。 */
    public static void applyUpdate(final Activity act, final String tag, final Listener l) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String msg;
                try {
                    msg = doUpdate(act.getApplicationContext(), tag);
                    ok = true;
                } catch (Throwable t) {
                    Log.e(TAG, "update failed", t);
                    msg = String.valueOf(t.getMessage());
                } finally {
                    // 半途失败也要收拾，几十 MB 的包和解压目录不能一直占着存储
                    File dir = act.getApplicationContext().getFilesDir();
                    Io.deleteTree(new File(dir, "iptv-update"));
                    new File(dir, "iptv-update.zip").delete();
                }
                final boolean fok = ok;
                final String fmsg = msg;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l != null) l.onUpdateDone(fok, fmsg);
                    }
                });
            }
        });
    }

    private static String doUpdate(Context ctx, String tag) throws Exception {
        File codeDir = NodeRunner.codeDir(ctx);
        if (!codeDir.exists()) {
            throw new Exception("内置服务代码尚未安装（从未成功解压过），"
                    + "请先在设置里开启内置服务，等「直播源」页签能拉到频道后再检查更新");
        }
        File tmpDir = new File(ctx.getFilesDir(), "iptv-update");
        File zipFile = new File(ctx.getFilesDir(), "iptv-update.zip");

        // 1. 下载（github.com 直链失败走 codeload）
        //    直接写文件：几十 MB 的包整个放内存里，电视盒子容易 OOM
        try {
            Io.download(ZIP_PRIMARY + tag + ".zip", USER_AGENT, TIMEOUT_MS, TIMEOUT_MS * 6, zipFile);
        } catch (Throwable primary) {
            Log.w(TAG, "primary download failed, fallback", primary);
            Io.download(ZIP_FALLBACK + tag, USER_AGENT, TIMEOUT_MS, TIMEOUT_MS * 6, zipFile);
        }

        // 2. 解压到临时目录（源码 zip 顶层带 iptv-<版本>/ 前缀，剥掉）
        Io.deleteTree(tmpDir);
        tmpDir.mkdirs();
        Io.unzip(new FileInputStream(zipFile), tmpDir, Updater::unused);
        File src = stripTopDir(tmpDir);
        if (src == null || !new File(src, "app.js").exists()) {
            throw new Exception("包内没有 app.js，源不完整");
        }

        // 3. 源码包不带 node_modules，沿用现有的；新版若多了依赖就不能只换代码
        String missing = missingDependency(src, new File(codeDir, "node_modules"));
        if (missing != null) {
            throw new Exception("新版本需要额外依赖 " + missing + "，请等待应用整包更新");
        }

        // 4. 换目录；任何一步失败都退回旧代码
        File oldDir = new File(ctx.getFilesDir(), "iptv-old");
        Io.deleteTree(oldDir);
        if (!codeDir.renameTo(oldDir)) throw new Exception("旧代码目录改名失败");
        if (!src.renameTo(codeDir)) {
            oldDir.renameTo(codeDir);
            throw new Exception("新代码目录就位失败");
        }
        if (!new File(oldDir, "node_modules").renameTo(new File(codeDir, "node_modules"))) {
            Io.deleteTree(codeDir);
            oldDir.renameTo(codeDir);
            throw new Exception("node_modules 迁移失败");
        }
        Io.deleteTree(oldDir);

        NodeRunner.markUpdatedCode(ctx);
        return "已更新到 " + tag + "，重启应用生效";
    }

    /** 新版 package.json 里声明、但本机 node_modules 没有的第一个依赖；都有则返回 null。 */
    private static String missingDependency(File src, File nodeModules) throws Exception {
        JSONObject deps = new JSONObject(Io.text(new File(src, "package.json"))).optJSONObject("dependencies");
        if (deps == null) return null;
        java.util.Iterator<String> it = deps.keys();
        while (it.hasNext()) {
            String name = it.next();
            if (!new File(nodeModules, name).isDirectory()) return name;
        }
        return null;
    }

    // ===================== 版本工具 =====================

    /** 本地服务代码的版本（读 codeDir/package.json），没装过返回空串。 */
    public static String currentVersion(Context ctx) {
        try {
            return new JSONObject(Io.text(new File(NodeRunner.codeDir(ctx), "package.json")))
                    .optString("version");
        } catch (Exception e) {
            return "";
        }
    }

    /** 仓库里的截图和给别的播放器准备的图标，几十兆，装到电视上没用。 */
    private static boolean unused(String name) {
        return name.contains("/Resources/") || name.contains("/logo-remote/");
    }

    /** x.y.z 比较：a 是否新于 b。容忍 "v" 前缀与不足三段的版本。 */
    static boolean isNewer(String a, String b) {
        if (b == null || b.isEmpty()) return true;
        int[] va = parts(a), vb = parts(b);
        for (int i = 0; i < 3; i++) {
            if (va[i] != vb[i]) return va[i] > vb[i];
        }
        return false;
    }

    private static int[] parts(String v) {
        int[] out = new int[3];
        String s = v == null ? "" : v.trim().replaceFirst("^v", "");
        String[] ps = s.split("[.\\-]");
        for (int i = 0; i < 3 && i < ps.length; i++) {
            try { out[i] = Integer.parseInt(ps[i].trim()); } catch (Throwable ignored) {}
        }
        return out;
    }

    // ===================== 忽略版本 =====================

    public static void skipVersion(Context ctx, String version) {
        Ui.prefs(ctx).edit().putString(KEY_SKIP_VERSION, version).apply();
    }

    private static boolean isSkipped(Context ctx, String version) {
        return version.equals(Ui.prefs(ctx).getString(KEY_SKIP_VERSION, ""));
    }

    // ===================== 目录 =====================

    /** 源码 zip 顶层是 iptv-<版本>/，剥掉返回内层目录。 */
    private static File stripTopDir(File root) {
        File[] cs = root.listFiles();
        if (cs == null) return null;
        for (File c : cs) {
            if (c.isDirectory() && new File(c, "package.json").exists()) return c;
        }
        return cs.length == 1 && cs[0].isDirectory() ? cs[0] : null;
    }

    // ===================== 弹窗与重启 =====================

    /** 标准更新弹窗：更新 / 忽略此版本 / 取消。 */
    public static void showUpdateDialog(final Activity act, final String latest, final String notes) {
        String cur = currentVersion(act.getApplicationContext());
        StringBuilder sb = new StringBuilder();
        sb.append("内置直播源服务有新版本\n\n")
          .append("当前：v").append(cur.isEmpty() ? "?" : cur).append('\n')
          .append("最新：").append(latest).append('\n');
        if (notes != null && !notes.isEmpty()
                && !notes.equals(latest)) {
            sb.append('\n').append(notes).append('\n');
        }
        sb.append("\n更新完成后需重启应用生效，用户配置不会丢失。");
        sb.append("\n\n提示：点「取消」后将不再自动检查弹出更新，后续可在直播源设置里手动检查更新。");

        new AlertDialog.Builder(act)
                .setTitle("直播源服务更新")
                .setMessage(sb.toString())
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        Ui.toastLong(act, "正在下载更新，完成后会提示重启…");
                        applyUpdate(act, latest, new Listener() {
                            @Override public void onUpdateAvailable(String c, String lt, String n) {}

                            @Override public void onUpdateDone(boolean ok, String message) {
                                if (ok) {
                                    confirmRestart(act, message);
                                } else {
                                    if (!act.isFinishing()) Ui.toastLong(act, "更新失败：" + message);
                                }
                            }
                        });
                    }
                })
                .setNeutralButton("忽略此版本", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        skipVersion(act.getApplicationContext(), latest);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        Ui.prefs(act.getApplicationContext()).edit()
                                .putBoolean(KEY_AUTO_DISABLED, true).apply();
                    }
                })
                .show();
    }

    private static void confirmRestart(final Activity act, String message) {
        new AlertDialog.Builder(act)
                .setTitle("更新完成")
                .setMessage(message + "\n现在重启应用吗？")
                .setPositiveButton("重启", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        restartApp(act);
                    }
                })
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 杀掉进程并在 500ms 后由系统重建任务栈（Node 运行时必须整进程重启）。 */
    public static void restartApp(final Activity act) {
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                act.getApplicationContext(), 1001,
                new android.content.Intent(act.getApplicationContext(), MainActivity.class)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_ONE_SHOT
                        | (android.os.Build.VERSION.SDK_INT >= 31
                           ? android.app.PendingIntent.FLAG_IMMUTABLE : 0));
        android.app.AlarmManager am =
                (android.app.AlarmManager) act.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.set(android.app.AlarmManager.RTC,
                    System.currentTimeMillis() + 500, pi);
        }
        // Node 跑在独立进程里，只重启主进程的话旧代码会一直跑下去
        act.stopService(new android.content.Intent(act, IptvNodeService.class));
        act.finishAffinity();
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, "ysp-restart").start();
    }

}
