package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
    private static final String PREFS = "ysp_tv_prefs";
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

    private static final ExecutorService pool = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean busy = new AtomicBoolean(false);

    private Updater() {}

    // ===================== 检查 =====================

    /** 静默检查（限频 24h，跳过用户点过「忽略」的版本）。 */
    public static void checkSilently(final Activity act, final Listener l) {
        final Context ctx = act.getApplicationContext();
        // 用户在升级弹窗点过「取消」后不再自动检查弹出，后续手动检查
        if (prefs(ctx).getBoolean(KEY_AUTO_DISABLED, false)) return;
        long last = prefs(ctx).getLong(KEY_LAST_CHECK, 0);
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return;
        checkNow(act, l, true);
    }

    /** 手动检查（设置里点「检查更新」）。 */
    public static void checkNow(final Activity act, final Listener l, final boolean silent) {
        if (!busy.compareAndSet(false, true)) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                String latest = null, notes = null, err = null;
                try {
                    String json = httpGet(RELEASE_API, TIMEOUT_MS);
                    latest = jsonTag(json);
                    notes = jsonNotes(json);
                } catch (Throwable t) {
                    Log.w(TAG, "release api failed", t);
                }
                if (latest == null) {
                    try {
                        String pkg = httpGet(RAW_VERSION, TIMEOUT_MS);
                        latest = pkgVersion(pkg);
                    } catch (Throwable t2) {
                        Log.w(TAG, "raw fallback failed", t2);
                    }
                }
                // 查成功才记时间，否则一次断网就会让自动检查停一整天
                if (latest != null) {
                    prefs(act.getApplicationContext())
                            .edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
                }
                final String fLatest = latest;
                final String fNotes = notes;
                final String fErr = err != null ? err : (latest == null ? "网络不通" : null);
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy.set(false);
                        if (l == null) return;
                        if (fLatest == null) {
                            if (!silent) l.onUpdateDone(false, fErr);
                            return;
                        }
                        String cur = currentVersion(act.getApplicationContext());
                        if (isSame(fLatest, cur)
                                || !isNewer(fLatest, cur)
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
                    rmdir(new File(dir, "iptv-update"));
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
            downloadTo(ZIP_PRIMARY + tag + ".zip", zipFile);
        } catch (Throwable primary) {
            Log.w(TAG, "primary download failed, fallback", primary);
            downloadTo(ZIP_FALLBACK + tag, zipFile);
        }

        // 2. 解压到临时目录（源码 zip 顶层带 iptv-<版本>/ 前缀，剥掉）
        rmdir(tmpDir);
        tmpDir.mkdirs();
        InputStream in = new FileInputStream(zipFile);
        try {
            unzip(in, tmpDir);
        } finally {
            in.close();
        }
        File src = stripTopDir(tmpDir);
        if (src == null || !new File(src, "app.js").exists()) {
            throw new Exception("包内没有 app.js，源不完整");
        }

        // 3. 源码包不带 node_modules，沿用现有的；新版若多了依赖就不能只换代码
        String missing = missingDependency(src, new File(codeDir, "node_modules"));
        if (missing != null) {
            rmdir(tmpDir);
            zipFile.delete();
            throw new Exception("新版本需要额外依赖 " + missing + "，请等待应用整包更新");
        }

        // 4. 换目录；任何一步失败都退回旧代码
        File oldDir = new File(ctx.getFilesDir(), "iptv-old");
        rmdir(oldDir);
        if (!codeDir.renameTo(oldDir)) throw new Exception("旧代码目录改名失败");
        if (!src.renameTo(codeDir)) {
            oldDir.renameTo(codeDir);
            throw new Exception("新代码目录就位失败");
        }
        if (!new File(oldDir, "node_modules").renameTo(new File(codeDir, "node_modules"))) {
            rmdir(codeDir);
            oldDir.renameTo(codeDir);
            throw new Exception("node_modules 迁移失败");
        }
        rmdir(oldDir);
        rmdir(tmpDir);
        zipFile.delete();

        NodeRunner.markUpdatedCode(ctx, "-upd");
        return "已更新到 " + tag + "，重启应用生效";
    }

    /** 新版 package.json 里声明、但本机 node_modules 没有的第一个依赖；都有则返回 null。 */
    private static String missingDependency(File src, File nodeModules) throws Exception {
        FileInputStream in = new FileInputStream(new File(src, "package.json"));
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            int k;
            while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
        } finally {
            in.close();
        }
        org.json.JSONObject deps = new org.json.JSONObject(
                new String(bo.toByteArray(), StandardCharsets.UTF_8)).optJSONObject("dependencies");
        if (deps == null) return null;
        java.util.Iterator<String> it = deps.keys();
        while (it.hasNext()) {
            String name = it.next();
            if (!new File(nodeModules, name).isDirectory()) return name;
        }
        return null;
    }

    // ===================== 版本工具 =====================

    /** 本地服务代码的版本（读 codeDir/package.json）。 */
    public static String currentVersion(Context ctx) {
        try {
            File f = new File(NodeRunner.codeDir(ctx), "package.json");
            if (!f.exists()) return "";
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int k;
            while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
            in.close();
            return pkgVersion(new String(bo.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return "";
        }
    }

    private static String pkgVersion(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"version\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String jsonTag(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"tag_name\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String jsonNotes(String json) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"name\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(json);
        return m.find() ? m.group(1) : "";
    }

    /** x.y.z 比较：a 是否新于 b。容忍 "v" 前缀与不足三段的版本。 */
    private static boolean isNewer(String a, String b) {
        if (b == null || b.isEmpty()) return true;
        int[] va = parts(a), vb = parts(b);
        for (int i = 0; i < 3; i++) {
            if (va[i] != vb[i]) return va[i] > vb[i];
        }
        return false;
    }

    private static boolean isSame(String a, String b) {
        if (b == null || b.isEmpty()) return false;
        int[] va = parts(a), vb = parts(b);
        return va[0] == vb[0] && va[1] == vb[1] && va[2] == vb[2];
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
        prefs(ctx).edit().putString(KEY_SKIP_VERSION, version).apply();
    }

    private static boolean isSkipped(Context ctx, String version) {
        return version.equals(prefs(ctx).getString(KEY_SKIP_VERSION, ""));
    }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ===================== HTTP / 文件 =====================

    private static String httpGet(String url, int timeout) throws Exception {
        return new String(download(url), StandardCharsets.UTF_8);
    }

    private static byte[] download(String url) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        copyUrl(url, bo);
        return bo.toByteArray();
    }

    private static void downloadTo(String url, File file) throws Exception {
        FileOutputStream fo = new FileOutputStream(file);
        try {
            copyUrl(url, fo);
        } finally {
            fo.close();
        }
    }

    private static void copyUrl(String url, java.io.OutputStream out) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS * 6);
        c.setInstanceFollowRedirects(true);
        // GitHub API 必须带 UA
        c.setRequestProperty("User-Agent", "ysp-tv-app/1.3 (Android; +https://github.com/akiralereal/iptv)");
        c.setRequestProperty("Accept", "*/*");
        int code = c.getResponseCode();
        if (code == 301 || code == 302) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            copyUrl(loc, out); // 手动跟进跨协议重定向
            return;
        }
        if (code != 200) throw new Exception("HTTP " + code + " " + url);
        InputStream in = c.getInputStream();
        byte[] buf = new byte[65536];
        int k;
        while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
        in.close();
        c.disconnect();
    }

    private static void unzip(InputStream in, File dst) throws Exception {
        ZipInputStream z = new ZipInputStream(in);
        byte[] buf = new byte[65536];
        ZipEntry e;
        while ((e = z.getNextEntry()) != null) {
            String name = e.getName().replace('\\', '/');
            while (name.contains("..")) name = name.replace("..", "_");
            File out = new File(dst, name);
            if (e.isDirectory()) { out.mkdirs(); continue; }
            File parent = out.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new Exception("mkdirs failed: " + parent);
            }
            FileOutputStream o = new FileOutputStream(out);
            int k;
            while ((k = z.read(buf)) > 0) o.write(buf, 0, k);
            o.close();
            z.closeEntry();
        }
        z.close();
    }

    /** 源码 zip 顶层是 iptv-<版本>/，剥掉返回内层目录。 */
    private static File stripTopDir(File root) {
        File[] cs = root.listFiles();
        if (cs == null) return null;
        for (File c : cs) {
            if (c.isDirectory() && new File(c, "package.json").exists()) return c;
        }
        return cs.length == 1 && cs[0].isDirectory() ? cs[0] : null;
    }

    private static void rmdir(File f) {
        if (f == null || !f.exists()) return;
        File[] cs = f.listFiles();
        if (cs != null) for (File c : cs) rmdir(c);
        f.delete();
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
                        toast(act, "正在下载更新，完成后会提示重启…");
                        applyUpdate(act, latest, new Listener() {
                            @Override public void onUpdateAvailable(String c, String lt, String n) {}

                            @Override public void onUpdateDone(boolean ok, String message) {
                                if (ok) {
                                    confirmRestart(act, message);
                                } else {
                                    toast(act, "更新失败：" + message);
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
                        prefs(act.getApplicationContext()).edit()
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

    private static void toast(final Activity act, final String msg) {
        if (act.isFinishing()) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }
}
