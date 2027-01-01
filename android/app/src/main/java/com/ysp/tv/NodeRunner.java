package com.ysp.tv;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import com.janeasystems.rn_nodejs_mobile.RNNodeJsMobileModule;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内置 Node.js 运行时 + iptv 服务启动器。
 *
 * <p>assets/iptv.zip 里是 akiralereal/iptv 的完整运行代码（含纯 JS 依赖）。
 * 首次启动解压到 filesDir/iptv；数据目录固定在 filesDir/iptv-data（通过
 * mdataDir 环境变量注入，见 bootstrap.mjs），服务代码更新不会碰用户配置。
 *
 * <p>更新流程（Updater.java）只替换 filesDir/iptv，节点进程内无法热重启，
 * 更新后提示用户重启应用生效。
 */
public final class NodeRunner {

    private static final String TAG = "ysp-node";
    private static final String CODE_DIR = "iptv";
    private static final String DATA_DIR = "iptv-data";
    /** 记录已解压代码对应的 App versionCode，升级 App 后强制重新解压。 */
    private static final String MARKER = ".installed-version";

    private static final AtomicBoolean started = new AtomicBoolean(false);

    private NodeRunner() {}

    public static File codeDir(Context ctx) {
        return new File(ctx.getFilesDir(), CODE_DIR);
    }

    public static File dataDir(Context ctx) {
        return new File(ctx.getFilesDir(), DATA_DIR);
    }

    static void bootLog(Context ctx, String msg) {
        try {
            FileOutputStream o = new FileOutputStream(
                    new File(ctx.getFilesDir(), "node.log"), true);
            o.write(("[boot] " + msg + "\n").getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignored) {}
    }

    /**
     * 同步执行整条启动链（供独立进程的 {@link IptvNodeService} 调用）。
     * 返回 null = 成功（Node 已在起跑，就绪要靠 HTTP 轮询）；否则为错误描述。
     */
    public static String startSync(Context ctx) {
        final Context app = ctx.getApplicationContext();
        bootLog(app, "startSync pid=" + android.os.Process.myPid());
        if (started.getAndSet(true)) { bootLog(app, "already started"); return null; }
        try {
            bootLog(app, "extractIfNeeded begin");
            extractIfNeeded(app);
            installBootstrap(app);
            bootLog(app, "extractIfNeeded done, launchNode");
            launchNode(app);
            bootLog(app, "launchNode returned");
            return null;
        } catch (Throwable t) {
            bootLog(app, "startSync failed: " + t);
            Log.e(TAG, "node start failed", t);
            started.set(false);
            return String.valueOf(t);
        }
    }

    // ===================== 解压 =====================

    /**
     * 磁盘上的服务代码是否属于当前安装的 App（含随后在线更新过的）。
     * App 刚升级、新代码还没解压时为 false，这时磁盘上的版本号是旧的，不能拿来用。
     */
    static boolean codeCurrent(Context ctx) {
        try {
            File marker = new File(codeDir(ctx), MARKER);
            // 服务自己更新过的带 -upd 后缀
            return marker.exists() && Io.text(marker).startsWith("app" + versionCode(ctx) + "-node");
        } catch (IOException e) {
            return false;
        }
    }

    private static void extractIfNeeded(Context ctx) throws Exception {
        if (codeCurrent(ctx)) return;
        File dst = codeDir(ctx);

        // 清掉旧代码目录（数据目录不动）
        Io.deleteTree(dst);
        dst.mkdirs();
        Io.unzip(ctx.getAssets().open("iptv.zip"), dst, name -> false);
        Io.write(new File(dst, MARKER), "app" + versionCode(ctx) + "-node");
        Log.i(TAG, "iptv extracted to " + dst);
    }

    /**
     * 启动脚本随 APK 走，每次启动覆盖写入代码目录。上游源码包里没有它，
     * 服务代码一更新 Node 就会找不到入口文件。
     */
    private static void installBootstrap(Context ctx) throws IOException {
        Io.write(new File(codeDir(ctx), "bootstrap.mjs"), Io.text(ctx.getAssets().open("iptv-bootstrap.mjs")));
    }

    /** 服务端代码更新（Updater 下载新版本）后调用：下次启动不要用内置 zip 覆盖它。 */
    static void markUpdatedCode(Context ctx) {
        try {
            Io.write(new File(codeDir(ctx), MARKER), "app" + versionCode(ctx) + "-node-upd");
        } catch (IOException ignored) {}
    }

    private static int versionCode(Context ctx) {
        try {
            PackageInfo p = ctx.getPackageManager().getPackageInfo(
                    ctx.getPackageName(), 0);
            return p.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    // ===================== 启动 Node =====================

    private static void launchNode(Context ctx) {
        final Context app = ctx.getApplicationContext();
        File code = codeDir(app);
        File data = dataDir(app);
        data.mkdirs();

        final RNNodeJsMobileModule mod = new RNNodeJsMobileModule();
        try {
            mod.registerNodeDataDirPath(data.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "registerNodeDataDirPath failed", t);
        }

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // bootstrap.mjs 先设 mdataDir/process.chdir，再动态 import app.js
                    String[] args = {
                            "node",
                            // 电视盒子内存有限，给服务端进程设个堆上限
                            "--max-old-space-size=384",
                            new File(code, "bootstrap.mjs").getAbsolutePath(),
                            "--data-dir", data.getAbsolutePath(),
                    };
                    String modulesPath = new File(code, "node_modules").getAbsolutePath();
                    try {
                        android.system.Os.setenv("YSP_NODE_LOG",
                                new File(app.getFilesDir(), "node.log").getAbsolutePath(), true);
                    } catch (Throwable ignored) {}
                    bootLog(app, "calling startNodeWithArguments");
                    // 启动后要抓一两分钟频道，别跟正在起播的画面抢 CPU；Node 自己开的线程会继承这个优先级
                    try {
                        android.os.Process.setThreadPriority(
                                android.os.Process.THREAD_PRIORITY_BACKGROUND
                                        + android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE);
                    } catch (Throwable ignored) {}
                    int rc = mod.startNodeWithArguments(args, modulesPath, true);
                    bootLog(app, "node exited rc=" + rc);
                    Log.w(TAG, "node exited with " + rc);
                } catch (Throwable t) {
                    bootLog(app, "node crash: " + t);
                    Log.e(TAG, "node crash", t);
                }
                // Node 在一个进程里只能起一次。它自己退了就把进程也结束掉，主进程才知道要重启，
                // 否则界面会一直停在「等待服务监听」
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, "ysp-node-main").start();
    }
}
