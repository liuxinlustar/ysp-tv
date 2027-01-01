package com.ysp.tv;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 主进程这一侧对内置直播源服务（独立 :iptv 进程，见 {@link IptvNodeService}）的管理：
 * 拉起、等它开始监听、进程意外退出后的重启。什么时候该启动、就绪后拉列表由界面决定。
 *
 * <p>除探端口的短线程外都在主线程。
 */
final class ServiceLink {

    interface Host {
        void onProgress(int pct, String stage);

        /** 端口已在监听，可以拉播放列表了。 */
        void onReady();

        /** 服务进程没了，原来的拉取都作废；之后要么 onRestart，要么 onFailed。 */
        void onLost();

        /** 该重新启动了（界面可能在后台，由它决定现在还是稍后）。 */
        void onRestart();

        /** @param disable 本机跑不了，应当关掉开关 */
        void onFailed(String msg, boolean disable);
    }

    private static final String TAG = "ysp-tv";
    private static final int RESULT_TRIES = 1200;    // 0.5 秒一次，最长 10 分钟（慢设备首次解压）
    private static final int READY_TRIES = 300;      // 1 秒一次，最长 5 分钟

    private final Activity act;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ServiceConnection conn;
    /** 启动轮次：重开 / 关闭后，上一轮遗留的轮询据此作废。 */
    private int gen;
    private boolean ready;
    private long readyAt;
    private int crashes;
    private long lastCrashAt;

    ServiceLink(Activity act, Host host) {
        this.act = act;
        this.host = host;
    }

    boolean ready() { return ready; }

    /** 就绪了多少毫秒。 */
    long readyFor() { return SystemClock.uptimeMillis() - readyAt; }

    /** 启动服务并等它就绪。系统不许启动（应用在后台）时返回 false。 */
    boolean start() {
        final int g = ++gen;
        ready = false;
        IptvNodeService.resultFile(act).delete();
        Intent service = new Intent(act, IptvNodeService.class);
        try {
            act.startService(service);
        } catch (IllegalStateException e) {
            Log.w(TAG, "start iptv service refused: " + e);
            return false;
        }
        unbind();
        conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder b) { }
            @Override public void onServiceDisconnected(ComponentName n) {
                if (g == gen) onDied();
            }
        };
        act.bindService(service, conn, Context.BIND_AUTO_CREATE);
        waitResult(g, 0);
        return true;
    }

    /** 停掉服务。必须先解绑，仍有绑定时 stopService 不会真正停止服务。 */
    void stop() {
        release();
        act.stopService(new Intent(act, IptvNodeService.class));
    }

    /** 界面销毁：只断开，服务留着。 */
    void release() {
        gen++;
        ready = false;
        ui.removeCallbacksAndMessages(null);
        unbind();
    }

    /** 用户手动重新开启，以前的退出次数不算了。 */
    void forgiveCrashes() { crashes = 0; }

    private void unbind() {
        if (conn == null) return;
        try { act.unbindService(conn); } catch (Throwable ignored) {}
        conn = null;
    }

    /**
     * :iptv 进程意外退出。电视内存紧张时系统回收它很常见，先自动拉起；
     * 短时间内连续死掉才认定本机跑不了。
     */
    private void onDied() {
        release();   // 不解绑的话系统会重建一个没有 Node 的空进程
        if (act.isFinishing()) return;
        host.onLost();
        long now = SystemClock.elapsedRealtime();
        crashes = now - lastCrashAt > 10 * 60 * 1000L ? 1 : crashes + 1;
        lastCrashAt = now;
        if (crashes < 3) {
            final int g = gen;
            ui.postDelayed(() -> { if (g == gen) host.onRestart(); }, 3000);
        } else {
            host.onFailed("内置直播源服务在本机无法运行（服务进程反复退出），开关已自动关闭。"
                    + "可在「直播源设置 → 修改直播源地址」填局域网服务器的地址", true);
        }
    }

    /** 轮询子进程写入的启动结果。 */
    private void waitResult(final int g, final int n) {
        ui.postDelayed(() -> {
            if (act.isFinishing() || g != gen) return;
            String text = "";
            File f = IptvNodeService.resultFile(act);
            try { if (f.exists()) text = Io.text(f); } catch (Exception ignored) {}
            if ("ok".equals(text)) {
                host.onProgress(40, "Node 已启动，等待服务监听…");
                waitPort(g, 0);
            } else if (text.startsWith("error")) {
                host.onFailed("内置直播源服务启动失败：" + text + "。可在设置里改用局域网服务器地址", true);
            } else if (n < RESULT_TRIES) {
                waitResult(g, n + 1);
            } else {
                host.onFailed("内置直播源服务迟迟未完成启动，请到设置里重新开启", false);
            }
        }, 500);
    }

    /** 等本机服务开始监听。只探端口，不请求播放列表：那会让服务每次都重新生成一遍。 */
    private void waitPort(final int g, final int n) {
        Thread t = new Thread(() -> {
            boolean up = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", IptvSource.LOCAL_PORT), 1000);
                up = true;
            } catch (Exception ignored) {
            }
            final boolean fup = up;
            ui.post(() -> {
                if (act.isFinishing() || g != gen) return;
                if (fup) {
                    ready = true;
                    readyAt = SystemClock.uptimeMillis();
                    host.onReady();
                } else if (n < READY_TRIES) {
                    ui.postDelayed(() -> waitPort(g, n + 1), 1000);
                } else {
                    host.onFailed("内置直播源服务未就绪，可在设置里查看服务日志", false);
                }
            });
        }, "ysp-ready");
        t.setDaemon(true);
        t.start();
    }
}
