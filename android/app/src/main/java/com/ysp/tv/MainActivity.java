package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final String TAG = "ysp-tv";

    /** 低于这个主版本号的内核会被直接提示——央视频的播放器用到了较新的媒体能力。 */
    private static final int MIN_CHROME_MAJOR = 80;

    /** 出画面超时：20 秒没画面就切备用源。 */
    private static final long SWITCH_TIMEOUT_MS = 20_000L;
    /** 网页从零加载时的换台超时。 */
    private static final long COLD_TIMEOUT_MS = 45_000L;
    /** 放替身时有现成的原线路可退，不用等那么久。 */
    private static final long TWIN_TIMEOUT_MS = 12_000L;

    /** 播放器确实在加载（已挂片源/在缓冲）时，额外宽限的时间。 */
    private static final long EXTRA_WAIT_MS = 10_000L;

    /** 长按 ▲▼ 连换台的最小间隔，避免一路飞过去。 */
    private static final long ZAP_THROTTLE_MS = 380L;

    /** 刚发出换台指令后的一小段时间内，忽略「正在播放」上报（那还可能是上一个台的画面）。 */
    private static final long PLAYING_GUARD_MS = 1100L;

    /** 连按两次返回键退出的时间窗口。 */
    private static final long BACK_EXIT_MS = 2200L;

    private FrameLayout root;
    private TextView clockView;
    private WebView web;
    private SwitchOverlay overlay;
    private ChannelPanel panel;
    private DigitInput digits;
    private final BootProgress progress = new BootProgress(this);

    private List<Channel> channels;
    private EpgManager epg;
    private IptvSource iptv;
    /** 直播源频道的原生播放器，盖在 WebView 上面。 */
    private NativePlayer nativePlayer;
    /** 原生播不了、改由网页播放器接手的地址；只对当前这一次换台有效。 */
    private String webOnlyUrl = "";
    /** 首轮抓源期间频道会分批出现，要密集刷新直到列表稳定。 */
    private boolean settling = false;
    private int settleRounds = 0;
    private int unchangedRounds = 0;
    /** 退到后台时停掉了播放，回来要重新起播。 */
    private boolean stoppedPlayback = false;
    /** 播放器页（assets/player.html）待播放的 m3u8 地址。 */
    private String pendingPlayUrl = null;
    /** 当前 WebView 是否在播放器页（而不是央视频网页）。 */
    private boolean onPlayerPage = false;

    private String desktopUa = "";
    private String chromeVersion = "";

    private int currentIndex = 0;
    /**
     * 替身：用户选的是直播源里的某个台，但那条线路不到 1080P，实际改放同名的内置频道。
     * currentIndex 仍指着用户选的那个，上下键、列表光标、收藏才不会跳到别处去。
     */
    private Channel twin = null;
    private long lastBackAt = 0L;
    /** 0 = 主源（央视频），1 = 备用源（央视网）。 */
    private int attempt = 0;
    /** 正在等画面。 */
    private boolean waiting = false;
    /** 主源 + 备用源都没出画面，停下来等用户按 OK 重试。 */
    private boolean stuck = false;
    private boolean jsReady = false;
    private long ignorePlayingUntil = 0L;
    /** 换台指令还没被网页执行：此时收到的「在播」说的是上一个台。 */
    private boolean webPending = false;
    private int webToken = 0;
    private long lastZapAt = 0L;
    private String domProgram = "";
    /** 网页上报的播放器加载进度，用来区分「在缓冲」和「彻底没动静」。 */
    private int lastReadyState = -1;
    private boolean lastHasSrc = false;
    /** 本次换台是否已经给过一次额外宽限。 */
    private boolean grantedExtra = false;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private Runnable watchdog;
    private Runnable epgTick;
    private String injectJs = "";

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);
        final boolean lastBootFailed = CrashGuard.beginBoot(this);
        try {
            initUi();
        } catch (Throwable t) {
            // 走到这里说明是 Java 层崩溃：把堆栈落盘并直接告诉用户，别再静默闪退
            Log.e(TAG, "onCreate failed", t);
            CrashGuard.recordFatal(this, t);
            StartupDialogs.startupError(this, t);
            return;
        }
        // 网页进程崩溃后界面会自动重建，这时该直接接着播，不是用户重新打开
        if (savedInstanceState != null) return;
        // 有迁移提示就等它关掉再报上次启动异常，避免两个弹窗叠在一起。
        final boolean needReport =
                lastBootFailed || CrashGuard.lastCrash(this).length() > 0;
        StartupDialogs.notice(this, () -> {
            if (needReport) ui.postDelayed(() -> {
                if (!isFinishing()) StartupDialogs.lastBootFailed(this);
            }, 1200);
        });
    }

    /** 原来 onCreate 的主体；外面包了一层兜底。 */
    private void initUi() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        goFullscreen();

        channels = new ArrayList<>(Channel.all());
        iptv = new IptvSource(this);
        IptvSource.server(this); // 载入已保存的服务器地址
        injectJs = readAsset("inject.js");
        buildUserAgent();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        nativePlayer = new NativePlayer(this, desktopUa, new NativePlayer.Listener() {
            @Override public void onStarted() {
                ui.removeCallbacks(lineTimeout);
                Channel ch = playing();
                if (!ch.isExternal()) Lines.markGood(MainActivity.this, ch, pendingPlayUrl);
                onPictureReady();
                // 网页还没加载过：等画面稳了在后台备好，之后换到网页频道才快
                if (!webWarm) ui.postDelayed(warmWeb, 4000);
            }

            @Override public void onStalling(String url) {
                if (!url.equals(pendingPlayUrl)) return;
                if (!playing().isExternal()) lineFailed("stalling");
            }

            @Override public void onVideoHeight(final String url, final int height) {
                // 不在播放器自己的回调里拆播放器
                ui.post(new Runnable() {
                    @Override public void run() { lineTooLow(url, height); }
                });
            }

            @Override public void onLoading() {
                lastHasSrc = true;
                lastReadyState = 1;
            }

            @Override public void onFailed(String url, boolean tryWeb) {
                if (!url.equals(pendingPlayUrl)) return;
                if (!playing().isExternal()) {
                    lineFailed("error");
                } else if (tryWeb) {
                    webOnlyUrl = url;
                    nativePlayer.stop();
                    navigateExternal(playing());
                } else {
                    onExternalFatal(url);
                }
            }
        });
        root.addView(nativePlayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 盖在 WebView 之上；遥控器按键照常走 dispatchKeyEvent
        TouchLayer touch = new TouchLayer(this, new TouchLayer.Host() {
            @Override public void onTap() {
                if (panel.isOpen()) panel.close();
                else panel.open(currentIndex);
            }

            @Override public void onDoubleTap() {
                if (!stuck) toggleFavorite();
            }

            @Override public void onSwipe(int delta) { zap(delta); }

            @Override public boolean blocked() { return panel.isOpen(); }
        });
        root.addView(touch, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new SwitchOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        digits = new DigitInput(this, new DigitInput.Host() {
            @Override public void onTyping(int no) {
                // 列表开着就留着，光标先跟到这个台，停顿一下或按 OK 再换过去
                if (panel.isOpen()) panel.locate(indexOfNo(no));
            }

            @Override public void onCommit(int no) {
                int at = indexOfNo(no);
                if (at < 0) {
                    Ui.toast(MainActivity.this, "没有 " + no + " 号频道");
                    return;
                }
                if (panel.isOpen()) panel.close();
                switchTo(at);
            }
        });
        float k = Ui.scale(this);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        dlp.topMargin = (int) (96 * k);     // 让开右上角的时钟
        dlp.rightMargin = (int) (40 * k);
        root.addView(digits.view, dlp);

        clockView = buildClock();
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        clp.topMargin = (int) (24 * k);
        clp.rightMargin = (int) (36 * k);
        root.addView(clockView, clp);
        startClock();

        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(touch.osd, alp);

        TextView replayBtn = new TextView(this);
        replayBtn.setText("↩ 回看");
        replayBtn.setTextColor(0xE6FFFFFF);
        replayBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * k);
        replayBtn.setBackgroundColor(0x66000000);
        replayBtn.setPadding((int)(22*k),(int)(12*k),(int)(22*k),(int)(12*k));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        rlp.bottomMargin = (int) (36 * k);
        rlp.rightMargin = (int) (36 * k);
        replayBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showReplay(); }
        });
        root.addView(replayBtn, rlp);

        panel = new ChannelPanel(this, channels);
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        setupWebView();
        setupPanel();

        epg = new EpgManager(desktopUa);
        epg.setListener(new EpgManager.Listener() {
            @Override public void onEpgUpdated() {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (panel.isOpen()) panel.refreshPrograms();
                        if (overlay.isShowing()) {
                            overlay.updateProgram(epg.nowPlaying(playing().pid));
                        }
                    }
                });
            }
        });

        checkWebViewVersion();
    }

    /** 内核版本检查：太旧就直接告诉用户，别让他对着黑屏等。 */
    private void checkWebViewVersion() {
        int major = 0;
        try {
            major = Integer.parseInt(chromeVersion.split("\\.")[0]);
        } catch (NumberFormatException ignored) {
        }
        if (major >= MIN_CHROME_MAJOR) start();
        else StartupDialogs.oldWebView(this, chromeVersion, major, MIN_CHROME_MAJOR, this::start);
    }

    /** 正式启动：拉节目单 + 恢复上次频道。 */
    private void start() {
        // 48 个台的节目单等首台出画面后再拉（一直没画面就半分钟后拉），免得和起播抢 CPU、抢网络；
        // 随后每 10 分钟刷新
        ui.postDelayed(firstEpg, 30_000L);
        epgTick = new Runnable() {
            @Override public void run() {
                ui.removeCallbacks(this);
                epg.refreshAll(channels);
                // 每 10 分钟随节目单一并重拉播放列表（本机服务内容也会变化）
                if (!settling) iptv.refresh(iptvListener);
                ui.postDelayed(this, 10 * 60 * 1000L);
            }
        };
        ui.postDelayed(epgTick, 10 * 60 * 1000L);

        // 上次看的频道：按 pid 恢复（外部源刷新后下标会变，pid 稳定）
        // 直播源的台要等缓存列表读出来才找得到，先读缓存再决定播哪个。
        final String lastPid = Favorites.lastPid(this);
        final boolean lastExternal = lastPid.startsWith("iptv:");
        if (!lastExternal) switchTo(Math.max(0, indexOfPid(lastPid)));
        if (externalAvailable()) {
            iptv.loadCache(new IptvSource.Listener() {
                @Override public void onLoaded(boolean ok, boolean changed,
                                               List<Channel> list, String message) {
                    if (isFinishing()) return;
                    if (!list.isEmpty()) applyExternal(list);
                    if (lastExternal) switchTo(Math.max(0, indexOfPid(lastPid)));
                    bootIptvWhenQuiet();
                }
            });
        } else {
            if (lastExternal) switchTo(0);
            bootIptvWhenQuiet();
        }

        // 静默检查服务更新（24h 限频；有新版弹窗提示）
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                Updater.checkSilently(MainActivity.this, updListener);
            }
        }, 8000);

        // 静默检查 App 整包更新（12h 限频；有新版弹窗提示）
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                AppUpdater.checkSilently(MainActivity.this, appUpdListener);
            }
        }, 15_000);
    }

    private int indexOfPid(String pid) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).pid.equals(pid)) return i;
        }
        return -1;
    }

    /** 直播源是否可用：指向外部服务器，或内置服务已开启。 */
    private boolean externalAvailable() {
        return !IptvSource.isLocal(this) || BuiltinService.enabled(this);
    }

    /** 用新的直播源列表替换旧的，正在看的台和列表里选中的台都保持不变。 */
    private void applyExternal(List<Channel> list) {
        Channel cur = channels.get(currentIndex);
        String selected = panel.selectedPid();
        channels.clear();
        channels.addAll(Channel.all());
        channels.addAll(list);
        int at = indexOfPid(cur.pid);
        if (at < 0) {
            // 新列表里没有正在看的台：留着它，别让下标指到别的台上
            channels.add(cur);
            at = channels.size() - 1;
        }
        currentIndex = at;
        panel.reloadChannels(selected);
    }

    /** App 整包自更新检查结果。 */
    private final AppUpdater.Listener appUpdListener = new AppUpdater.Listener() {
        @Override public void onUpdateAvailable(String current, String latest, String body, String apkName) {
            if (isFinishing()) return;
            AppUpdater.showUpdateDialog(MainActivity.this, current, latest, body, apkName);
        }

        @Override public void onDone(boolean ok, String message) {
            if (isFinishing()) return;
            Ui.toast(MainActivity.this, ok ? message : "检查应用更新失败：" + message);
        }
    };

    /**
     * 内置服务启动和抓频道要占一两分钟 CPU，和网页首台抢在一起两边都慢。
     * 首台走网页时，等画面出来再启动它；首台本身要靠它的，立即启动。
     */
    private void bootIptvWhenQuiet() {
        Channel cur = playing();
        if (!waiting || cur.lineOnly() || needsLocalNode(cur)
                || !IptvSource.isLocal(this) || !BuiltinService.enabled(this)) {
            bootIptvService();
            return;
        }
        bootPending = true;
        ui.postDelayed(bootIptvNow, 40_000L);       // 一直没画面也不能不启动
    }

    /** 正在加载启动页和它的脚本，这段直接用缓存。在 WebView 的后台线程里读写。 */
    private volatile boolean staticPhase = false;
    /** 本次启动之前，网页连续几次没出画面；-1 表示这次已经出过画面。 */
    private int webFails = -1;
    /** 本次启动联网核对过网页版本。 */
    private boolean freshStart = false;

    private boolean epgPending = true;
    private final Runnable firstEpg = new Runnable() {
        @Override public void run() {
            if (!epgPending || isFinishing()) return;
            epgPending = false;
            epg.refreshAll(channels);
        }
    };

    private boolean bootPending = false;
    private final Runnable bootIptvNow = new Runnable() {
        @Override public void run() {
            if (!bootPending || isFinishing()) return;
            bootPending = false;
            bootIptvService();
        }
    };

    /** 推迟中的内置服务改到 delay 毫秒后启动。 */
    private void hurryIptv(long delay) {
        if (!bootPending) return;
        ui.removeCallbacks(bootIptvNow);
        ui.postDelayed(bootIptvNow, delay);
    }

    /** 启动内置 Node 服务（独立 :iptv 进程）并等就绪后拉播放列表。 */
    private void bootIptvService() {
        bootPending = false;
        if (stoppedPlayback) {       // 在后台不许启动服务，回到前台再说
            bootPending = true;
            return;
        }
        if (!IptvSource.isLocal(this)) {
            iptv.refresh(iptvListener);
            return;
        }
        // 默认不启动内置服务。内置 48 个央视频道不依赖它，需要时在设置里手动开。
        if (!BuiltinService.enabled(this)) {
            ui.postDelayed(() -> {
                if (isFinishing() || panel.isOpen()) return;
                Ui.toastLong(this, "内置直播源服务未开启，「直播源」页签为空属正常（设置里可打开）");
            }, 4500);
            return;
        }
        if (!BuiltinService.runtimeCompatible()) {
            Ui.toastLong(this, BuiltinService.incompatibleReason() + "，已跳过加载");
            return;
        }
        if (!service.start()) bootPending = true;
    }

    private final ServiceLink service = new ServiceLink(this, new ServiceLink.Host() {
        @Override public void onProgress(int pct, String stage) { progress.update(pct, stage); }

        @Override public void onReady() { onLocalReady(); }

        @Override public void onLost() { settling = false; }

        @Override public void onRestart() { bootIptvService(); }

        @Override public void onFailed(String msg, boolean disable) { localBootFailed(msg, disable); }
    });

    /** 内置服务没起来：收起进度框、提示原因，正等着它的频道也别再干等。 */
    private void localBootFailed(String msg, boolean disable) {
        if (disable) {
            BuiltinService.setEnabled(this, false);
            stopNode();
        }
        progress.hide();
        if (!stoppedPlayback) Ui.toastLong(this, msg);
        if (waiting && (needsLocalNode(playing()) || playing().lineOnly())) {
            fail("内置直播源服务未运行，按 OK 选其它频道");
        }
    }

    private void stopNode() {
        bootPending = false;
        settling = false;
        service.stop();
    }

    /** 该频道的播放地址由本机内置服务提供。 */
    private boolean needsLocalNode(Channel ch) {
        return ch.isExternal() && ch.extUrl.startsWith(IptvSource.LOCAL_SERVER);
    }

    private void onLocalReady() {
        settling = true;
        settleRounds = 0;
        unchangedRounds = 0;
        progress.update(70, "服务已就绪，正在抓取频道…");
        iptv.refresh(iptvListener);
        Lines.probe(this);
        // 开机恢复的是直播源频道：之前在等服务，现在可以真正起播了
        Channel cur = playing();
        if (waiting && (needsLocalNode(cur) || cur.lineOnly())) switchTo(currentIndex);
    }

    /** 服务更新检查结果。 */
    private final Updater.Listener updListener = new Updater.Listener() {
        @Override public void onUpdateAvailable(String current, String latest, String notes) {
            if (isFinishing()) return;
            Updater.showUpdateDialog(MainActivity.this, latest, notes);
        }

        @Override public void onUpdateDone(boolean ok, String message) {
            if (isFinishing()) return;
            Ui.toast(MainActivity.this, ok ? message : "检查服务更新失败：" + message);
        }
    };

    /** 外部直播源加载完成：合并进频道清单并重建列表。 */
    private final IptvSource.Listener iptvListener = new IptvSource.Listener() {
        @Override public void onLoaded(boolean ok, boolean changed,
                                       List<Channel> list, String message) {
            if (isFinishing()) return;
            // 内置服务没开时本机端口当然连不上；刚关掉时晚到的结果也不要
            if (!externalAvailable()) return;

            boolean gotNew = ok && changed && !list.isEmpty();
            if (gotNew) {
                applyExternal(list);
                progress.update(100, "已加载 " + list.size() + " 个频道");
            }
            if (settling) {
                settle(gotNew);
                return;
            }
            if (stoppedPlayback) return;       // 别把提示弹到别的应用上
            if (!ok) {
                Ui.toast(MainActivity.this, "直播源刷新失败：" + message);
            } else if (gotNew) {
                Ui.toast(MainActivity.this, "直播源已加载：" + list.size() + " 个频道");
            }
        }
    };

    /**
     * 首轮抓源期间持续刷新：服务每抓到一批就更新一次列表。
     * 还没有频道时 3 秒一次；有了之后 8 秒一次，连续约 2 分钟没变化就停。
     */
    private void settle(boolean gotNew) {
        int external = channels.size() - Channel.all().size();
        settleRounds++;
        unchangedRounds = gotNew ? 0 : unchangedRounds + 1;
        if ((external > 0 && unchangedRounds >= 15) || settleRounds >= 200) {
            settling = false;
            progress.hide();
            if (!stoppedPlayback) Ui.toastLong(this, external > 0
                    ? "直播源已加载：" + external + " 个频道"
                    : "直播源暂时没有抓到频道，可在设置里查看服务日志");
            return;
        }
        ui.removeCallbacks(settleTick);
        ui.postDelayed(settleTick, external > 0 ? 8000 : 3000);
    }

    private final Runnable settleTick = new Runnable() {
        @Override public void run() {
            if (settling) iptv.refresh(iptvListener);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        goFullscreen();
        if (web != null) {
            web.onResume();
            web.resumeTimers();
            if (stoppedPlayback) {
                stoppedPlayback = false;
                switchTo(currentIndex);   // 直播要追到当前进度，重新起播
                if (epgTick != null) ui.postDelayed(epgTick, 30_000L);
                // 在后台时没启动成的内置服务，现在补上（出画面后会提前）
                if (bootPending) {
                    ui.removeCallbacks(bootIptvNow);
                    ui.postDelayed(bootIptvNow, 40_000L);
                }
            }
        }
        lastPlayAt = SystemClock.uptimeMillis();
        ui.removeCallbacks(rescue);
        ui.postDelayed(rescue, 5000);
        // 界面稳定存活一段时间后，才算这次启动成功（用于「上次启动异常」检测）
        ui.removeCallbacks(markBootOk);
        ui.postDelayed(markBootOk, BuiltinService.enabled(this) ? 90_000L : 20_000L);
    }

    /** 退到后台（按 HOME、电视待机）就停播，否则声音和流量会一直继续。 */
    @Override
    protected void onStop() {
        super.onStop();
        // 能正常退到后台说明启动没问题，之后被系统回收不算「上次启动异常」
        CrashGuard.endBoot(this);
        if (web == null || isFinishing() || channels == null) return;
        stoppedPlayback = true;
        waiting = false;
        cancelWatchdog();
        nativePlayer.stop();
        if (epgTick != null) ui.removeCallbacks(epgTick);
        final WebView w = web;
        // 网页停播待命而不是只暂停：放掉解码器，回来时按换台处理，不用整页重新加载
        w.evaluateJavascript("(function(){try{if(window.YSPPLAY)window.YSPPLAY.stop();"
                + "if(window.__YSPTV&&window.__YSPTV.park)window.__YSPTV.park();"
                + "var v=document.querySelectorAll('video');"
                + "for(var i=0;i<v.length;i++)v[i].pause();}catch(e){}})()", value -> {
            // 停掉页面定时器，免得注入脚本又把视频点播起来；期间已回到前台则不能停
            if (stoppedPlayback && w == web) {
                w.onPause();
                w.pauseTimers();
            }
        });
    }

    /** 启动成功标记：清除 boot-pending，下次启动就不会再报「上次异常」。 */
    private final Runnable markBootOk = new Runnable() {
        @Override public void run() {
            CrashGuard.endBoot(MainActivity.this);
        }
    };

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goFullscreen();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        goFullscreen();
    }

    @Override
    protected void onDestroy() {
        // 时钟、节目单、各种轮询都挂在 ui 上，不清掉会一直持有已销毁的 Activity
        ui.removeCallbacksAndMessages(null);
        progress.hide();
        // 正常退出（走到 onDestroy）说明应用本身没出问题，别让下次启动误报「上次启动异常」。
        // 真正的崩溃/被系统杀掉不会走到这里，boot-pending 会留着，下次启动就能发现。
        CrashGuard.endBoot(this);
        if (nativePlayer != null) nativePlayer.stop();
        service.release();
        if (epg != null) epg.shutdown();
        if (iptv != null) iptv.shutdown();
        if (web != null) {
            try {
                web.resumeTimers();   // pauseTimers 对整个进程生效，不恢复会冻住下一个界面
                root.removeView(web);
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }

    private void goFullscreen() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ============================================================
    // User-Agent：伪装成电脑浏览器，但版本号取设备真实内核
    // ============================================================

    private void buildUserAgent() {
        String def = null;
        try {
            def = WebSettings.getDefaultUserAgent(this);
        } catch (Throwable t) {
            Log.w(TAG, "getDefaultUserAgent failed", t);
        }

        // 从系统默认 UA 里抠出真实的 Chrome/<version>
        // 例：Mozilla/5.0 (Linux; Android 12; ...) AppleWebKit/537.36 (KHTML, like Gecko)
        //     Version/4.0 Chrome/113.0.5672.162 Mobile Safari/537.36
        if (def != null) {
            Matcher m = Pattern.compile("Chrome/([0-9]+(?:\\.[0-9]+)*)").matcher(def);
            if (m.find()) chromeVersion = m.group(1);
        }
        if (chromeVersion.isEmpty()) {
            // Android 4.x 时代的内核 UA 里只有 Version/4.0，没有 Chrome/x.y.z
            chromeVersion = "";
        }

        // 关键点：
        // 1) 不能出现 Android / Mobile —— 央视频首页的 isMobile() 命中这两个词就会把人
        //    踢到「下载 App」页；
        // 2) Chrome 版本号必须是设备真实内核版本，写死版本号会被判定成伪造 UA。
        StringBuilder ua = new StringBuilder();
        ua.append("Mozilla/5.0 (Windows NT 10.0; Win64; x64) ")
          .append("AppleWebKit/537.36 (KHTML, like Gecko) Chrome/");
        if (chromeVersion.isEmpty()) {
            // 兜底：实在取不到就退回到一个保守的版本，同时 checkWebViewVersion() 会拦住用户
            ua.append("80.0.0.0");
        } else {
            ua.append(chromeVersion);
        }
        ua.append(" Safari/537.36");
        desktopUa = ua.toString();

        Log.i(TAG, "device webview chrome=" + (chromeVersion.isEmpty() ? "n/a" : chromeVersion)
                + "  ua=" + desktopUa);
    }

    // ============================================================
    // WebView
    // ============================================================

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 外部直播源播放页（file:///android_asset/player.html）需要跨域拉 m3u8；
        // android_asset 不受下面 setAllowFileAccess(false) 限制
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        // 直播是自动起播的，不能要求用户先点一下
        s.setMediaPlaybackRequiresUserGesture(false);
        // 允许 https 页面里混用 http 资源（部分 CDN 回源是明文）
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // 桌面版布局
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // 网页图片全被画面盖住；近百张台标一起请求会把校时、鉴权接口堵在后面两秒多
        s.setBlockNetworkImage(true);
        // 上次启动顺利：启动页和脚本直接用缓存。上次没出画面：正常联网核对。
        // 连着两次没出画面：可能网站换了版本、缓存里的旧网页引用的脚本已经下线，整个重新下载。
        final WebSettings settings = s;
        SharedPreferences sp = getSharedPreferences("ysp_tv_web", MODE_PRIVATE);
        webFails = sp.getInt("fails", 1);
        boolean recent = Math.abs(System.currentTimeMillis() - sp.getLong("fresh_at", 0L))
                < 3 * 86_400_000L;
        int mode = webFails >= 2 ? WebSettings.LOAD_NO_CACHE
                : webFails == 0 && recent ? WebSettings.LOAD_CACHE_ELSE_NETWORK
                : WebSettings.LOAD_DEFAULT;
        freshStart = mode != WebSettings.LOAD_CACHE_ELSE_NETWORK;
        staticPhase = mode != WebSettings.LOAD_DEFAULT;
        sp.edit().putInt("fails", webFails + 1).apply();
        s.setCacheMode(mode);
        s.setUserAgentString(desktopUa);

        web.setBackgroundColor(0xFF000000);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "AndroidTV");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                return handleNavigation(req.getUrl() == null ? null : req.getUrl().toString());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return handleNavigation(url);
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap favicon) {
                jsReady = false;
                webWarm = false;
                webPending = false;
                onPlayerPage = url != null && url.contains("player.html");
                if (!onPlayerPage) inject();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (onPlayerPage) {
                    jsReady = true;
                    if (nativePlayer.active()) return;
                    playExternal(pendingPlayUrl);
                } else {
                    inject();
                    webWarm = url != null && url.contains("www.yangshipin.cn/tv");
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                if (staticPhase && WebTrim.endsStaticPhase(req)) {
                    staticPhase = false;
                    settings.setCacheMode(WebSettings.LOAD_DEFAULT);
                }
                return WebTrim.intercept(req);
            }

            /** 网页渲染进程被杀（电视内存紧张时常见）。不处理的话整个应用会跟着崩溃。 */
            @Override
            @android.annotation.TargetApi(26)
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                Log.w(TAG, "web renderer gone, didCrash=" + d.didCrash());
                if (stoppedPlayback) finish();      // 在后台被回收：下次打开再加载
                else if (!isFinishing()) recreate();
                return true;
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    Log.w(TAG, "main frame error: " + err.getDescription());
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.d(TAG, "js: " + cm.message());
                return true;
            }
        });
    }

    /** 只放行央视频/央视网自身；应用下载跳转、intent:// 一律拦掉。 */
    private boolean handleNavigation(String url) {
        if (url == null) return true;
        String u = url.toLowerCase(Locale.ROOT);
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return true; // intent:// market:// tg:// ... 别跳出应用
        }
        // 「下载客户端」横幅、App 引导页 —— 拦下，否则会把播放页顶掉
        if (u.contains("download") || u.contains("dowload")) return true;
        if (u.contains("m.yangshipin.cn/static/m")) return true;
        if (u.contains("app.yangshipin.cn")) return true;
        return false;
    }

    private void inject() {
        if (injectJs.isEmpty()) return;
        web.evaluateJavascript("window.__YSPTV_DEFN='" + WebQuality.get(this) + "';"
                + "window.__YSPTV_DEFN0='" + WebQuality.first() + "';"
                + "window.__YSPTV_PARK=" + nativePlayer.active() + ";" + injectJs, null);
        jsReady = true;
        // 注入后同步一次当前频道，避免硬跳转（如备用源）之后两边状态不一致
        web.evaluateJavascript("window.__YSPTV&&window.__YSPTV.setChannel(" + currentIndex
                + ",'" + playing().pid + "')", null);
    }

    private String readAsset(String name) {
        try {
            return Io.text(getAssets().open(name));
        } catch (Throwable t) {
            Log.e(TAG, "read asset failed: " + name, t);
            return "";
        }
    }

    // ============================================================
    // 与网页的桥
    // ============================================================

    private final class Bridge {
        @JavascriptInterface
        public void onState(final String json) {
            ui.post(new Runnable() {
                @Override public void run() {
                    handleState(json);
                }
            });
        }

        @JavascriptInterface
        public void log(String msg) {
            Log.d(TAG, "page: " + msg);
        }
    }

    private void handleState(String json) {
        // 原生播放时网页已清空，晚到的状态不能算到当前频道头上
        if (json == null || nativePlayer.active()) return;
        try {
            JSONObject o = new JSONObject(json);

            String phase = o.optString("phase", "");
            if ("no_audio".equals(phase) || "no_compatible_level".equals(phase)
                    || "audio_only".equals(phase)) {
                String ac = o.optString("audioCodec", "");
                String msg = "audio_only".equals(phase)
                        ? "该频道只有声音没有画面（视频编码本机可能不支持）"
                        : "该频道没有声音" + (ac.isEmpty() ? "" : "（音频编码 " + ac + " 本机可能不支持）");
                Ui.toastLong(this, msg);
            }

            if ("fatal".equals(phase)) {
                onExternalFatal(o.optString("url", ""));
                return;
            }

            String now = o.optString("now", "");
            // 换台途中报上来的还是上一个台的节目，不采信
            if (!waiting && now.length() > 0 && !now.equals(domProgram)) {
                domProgram = now;
                panel.refreshPrograms();
            }

            boolean playing = o.optBoolean("playing", false);
            boolean switching = o.optBoolean("switching", false);

            // 只在「播放器已经为新频道重新加载」之后才采信加载进度
            if (!switching) {
                lastReadyState = o.optInt("readyState", -1);
                lastHasSrc = o.optBoolean("hasSrc", false);
            }

            if (!playing || switching) return;
            lastPlayAt = SystemClock.uptimeMillis();
            if (SystemClock.uptimeMillis() < ignorePlayingUntil) return;
            if (!waiting || webPending) return;

            onPictureReady();
        } catch (Throwable t) {
            // 网页状态解析失败不影响播放
        }
    }

    /** 画面出来了 —— 立刻撤掉黑幕。 */
    private void onPictureReady() {
        if (!waiting) return;
        Log.i(TAG, "picture after " + (SystemClock.uptimeMillis() - switchedAt) + "ms via "
                + (nativePlayer.active() ? "native " + pendingPlayUrl : "web")
                + " ch=" + playing().name + (twin == null ? "" : " (twin)"));
        waiting = false;
        stuck = false;
        attempt = 0;
        lostPicture = false;
        lastPlayAt = SystemClock.uptimeMillis();
        cancelWatchdog();
        overlay.hide();
        if (epgPending) {
            ui.removeCallbacks(firstEpg);
            ui.postDelayed(firstEpg, 2500);
        }
        hurryIptv(6000);
        SharedPreferences.Editor e = getSharedPreferences("ysp_tv_web", MODE_PRIVATE).edit();
        if (nativePlayer.active() || onPlayerPage) {
            if (webFails >= 0) e.putInt("fails", webFails);     // 首台没用到央视频网页，不算它的成败
        } else {
            webFails = -1;
            e.putInt("fails", 0);
            if (freshStart) e.putLong("fresh_at", System.currentTimeMillis());
            freshStart = false;
        }
        e.apply();
    }

    /** 实际在放的频道；用户选的那个始终是 channels.get(currentIndex)。 */
    private Channel playing() {
        return twin != null ? twin : channels.get(currentIndex);
    }

    /** 换台时刻，用来统计出画面耗时。 */
    private long switchedAt = 0L;
    /** 央视频网页已加载好，可以站内换台。 */
    private boolean webWarm = false;
    /** 当前频道还没试过的原生线路。 */
    private List<String> lineQueue = new ArrayList<>();
    private static final long LINE_TIMEOUT_MS = 3500;
    /** 网页已经放不了这个台，清晰度不够的线路也接受。 */
    private boolean lowLinesOk = false;

    private final Runnable lineTimeout = new Runnable() {
        @Override public void run() { lineFailed("timeout"); }
    };

    private final Runnable warmWeb = new Runnable() {
        @Override public void run() {
            if (webWarm || !nativePlayer.active() || isFinishing()) return;
            wakeWeb();
            web.loadUrl(Channel.all().get(0).primaryUrl());   // 注入时会带上「待命」标记，不会出声
        }
    };

    /** 内置频道：有原生线路就先走原生。返回 false 表示没有可用线路。 */
    private boolean playNextLine() {
        ui.removeCallbacks(lineTimeout);
        if (lineQueue.isEmpty()) return false;
        pendingPlayUrl = lineQueue.remove(0);
        parkWeb();
        nativePlayer.play(pendingPlayUrl, true);
        Channel ch = playing();
        ui.postDelayed(lineTimeout, ch.lineOnly() ? 12_000L
                : Lines.proven(this, ch, pendingPlayUrl) ? LINE_TIMEOUT_MS : 3000L);
        return true;
    }

    /** 线路不到 1080P，而网页有：记下来，改走网页。 */
    private void lineTooLow(String url, int height) {
        Channel ch = playing();
        if (height >= Lines.minHeight(this) || lowLinesOk || !url.equals(pendingPlayUrl)
                || ch.lineOnly() || !nativePlayer.active()) return;
        Channel better = ch.isExternal() ? Lines.twin(this, ch) : ch;
        if (better == null) return;
        ui.removeCallbacks(lineTimeout);
        Log.i(TAG, "line only " + height + "p: " + url);
        Lines.markLow(this, ch, url);    // 线路本身是通的，不能记成坏线路，网页放不了时还要靠它
        if (better != ch) useTwin(better);
        else leaveLine(ch);
    }

    /** 用户选的直播源线路不合用，改放同名的内置频道。 */
    private void useTwin(Channel t) {
        twin = t;
        lineQueue = Lines.of(this, t, service.ready(), false);
        leaveLine(t);
    }

    /** 替身放不出来：回到用户选的那条线路，清晰度低也认了。 */
    private void dropTwin() {
        Log.i(TAG, "twin failed: " + twin.name);
        if (online()) Lines.markTwinBad(this, twin);    // 断网不能算替身的错
        twin = null;
        lowLinesOk = true;
        lineQueue = new ArrayList<>();
        attempt = 0;
        grantedExtra = false;
        lastReadyState = -1;
        lastHasSrc = false;
        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
        overlay.setStatus("高清线路没出画面，换回原来的线路…");
        Channel ch = channels.get(currentIndex);
        startWatchdog(ch);
        navigate(ch);
    }

    private void lineFailed(String why) {
        ui.removeCallbacks(lineTimeout);
        Channel ch = playing();
        if (ch.isExternal() || !nativePlayer.active()) return;
        Log.i(TAG, "line " + why + ": " + pendingPlayUrl);
        // 内置服务刚启动时还在抓频道，头一次取线路本来就慢，这时的失败不算数
        boolean settlingIn = service.readyFor() < LINE_SETTLE_MS;
        if (!waiting || settlingIn || !online()) Lines.restBriefly(pendingPlayUrl);
        else Lines.markBad(this, ch, pendingPlayUrl);
        leaveLine(ch);
    }

    /** 已经在播的重新盖上黑幕，当作一次换台。 */
    private void coverForSwitch(Channel ch) {
        if (waiting) return;
        waiting = true;
        switchedAt = SystemClock.uptimeMillis();
        overlay.show(channels.get(currentIndex), epg == null ? "" : epg.nowPlaying(ch.pid));
    }

    /** 放弃当前线路，换下一条；没有了就走网页。 */
    private void leaveLine(Channel ch) {
        coverForSwitch(ch);
        overlay.setStatus("正在换一条线路…");
        attempt = 0;
        startWatchdog(ch);
        if (!playNextLine()) navigateWeb(ch);
    }

    /** 原生播放期间让网页停播待命：不占 CPU 和解码器，但页面留着，换回网页频道时不用重新加载。 */
    private void parkWeb() {
        ui.removeCallbacks(warmWeb);
        web.evaluateJavascript("(function(){window.__YSPTV_PARK=true;"
                + "if(window.__YSPTV&&window.__YSPTV.park)window.__YSPTV.park();"
                + "if(window.YSPPLAY)window.YSPPLAY.stop();})()", null);
    }

    private void wakeWeb() {
        ui.removeCallbacks(warmWeb);
        web.onResume();
        web.resumeTimers();
    }

    /** 播放页重试多次后仍失败：起播阶段直接报失败，播着播着断流则重新起播一次。 */
    private void onExternalFatal(String url) {
        Channel ch = playing();
        if (!ch.isExternal() || !url.equals(pendingPlayUrl) || stuck) return;
        // lowLinesOk：刚从替身退回来的，别再绕回去
        Channel t = waiting && !lowLinesOk ? Lines.twin(this, ch) : null;
        if (t != null) {
            Log.i(TAG, "line dead, use twin: " + url);
            if (online()) Lines.markLow(this, ch, url);    // 下次直接放替身，不再白等重试
            useTwin(t);
        } else if (waiting) fail("这个频道暂时播不了，按 OK 换台");
        else switchTo(currentIndex);
    }

    // ============================================================
    // 换台
    // ============================================================

    private void switchTo(int index) {
        if (index < 0 || index >= channels.size()) return;
        currentIndex = index;
        Channel picked = channels.get(index);
        // 已知这条线路不够清晰：直接放替身，不用先闪一下低清画面
        twin = picked.isExternal() && Lines.lowRes(this, picked.extUrl) ? Lines.twin(this, picked) : null;
        Channel ch = playing();

        attempt = 0;
        stuck = false;
        waiting = true;
        lostPicture = false;
        lowLinesOk = false;
        domProgram = "";
        webOnlyUrl = "";
        switchedAt = SystemClock.uptimeMillis();
        lineQueue = ch.isExternal() ? new ArrayList<String>() : Lines.of(this, ch, service.ready(), false);
        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;

        String prog = epg == null ? "" : epg.nowPlaying(ch.pid);
        overlay.show(picked, prog);

        lastReadyState = -1;
        lastHasSrc = false;
        grantedExtra = false;
        Favorites.saveLastChannel(this, index, channels);
        startWatchdog(ch);
        navigate(ch);
    }

    /** 网页上次报告画面在动的时刻。 */
    private long lastPlayAt = 0L;
    /** 画面是断掉的（不是这个台本来就放不了），网络好了要自己接着播。 */
    private boolean lostPicture = false;
    private long lastRescueAt = 0L;
    private static final long FREEZE_MS = 25_000L;
    private static final long RESCUE_GAP_MS = 30_000L;

    private boolean online() {
        try {
            android.net.NetworkInfo n = ((android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo();
            return n != null && n.isConnected();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 断网时网页会把播放器整个拆掉，网络恢复也不重建；这里兜底，重新打开当前台。 */
    private final Runnable rescue = new Runnable() {
        @Override public void run() {
            ui.removeCallbacks(this);
            if (stoppedPlayback || isFinishing() || web == null) return;
            ui.postDelayed(this, 5000);
            long now = SystemClock.uptimeMillis();
            boolean up = online();
            if (!up && (waiting || stuck)) lostPicture = true;
            boolean frozen = !waiting && !stuck && !nativePlayer.active()
                    && !playing().isExternal()
                    && lastPlayAt > 0 && now - lastPlayAt > FREEZE_MS;
            if (frozen) lostPicture = true;
            if (!up || !(frozen || stuck && lostPicture) || panel.isOpen()
                    || now - lastRescueAt < RESCUE_GAP_MS) return;
            lastRescueAt = now;
            Log.i(TAG, "picture lost, reopen " + channels.get(currentIndex).name);
            jsReady = false;             // 页面状态不可信，整页重开
            webWarm = false;
            switchTo(currentIndex);
            lostPicture = true;
        }
    };

    private void zap(int delta) {
        int n = channels.size();
        switchTo(((currentIndex + delta) % n + n) % n);
    }

    private void cancelWatchdog() {
        if (watchdog != null) {
            ui.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    private void startWatchdog(final Channel ch) {
        cancelWatchdog();
        watchdog = new Runnable() {
            @Override public void run() {
                if (!waiting) return;

                // 超时了。但如果播放器明明在正常加载（片源已挂上、正在缓冲），
                // 说明是「慢」不是「死」，多给一次宽限，别把能播的台切走。
                boolean loading = lastHasSrc || lastReadyState >= 1;
                if (attempt == 0 && loading && !grantedExtra) {
                    grantedExtra = true;
                    overlay.setStatus("画面还在加载，再等一会儿…");
                    ui.postDelayed(this, EXTRA_WAIT_MS);
                    return;
                }

                if (twin != null) {
                    dropTwin();
                    return;
                }

                if (attempt == 0) {
                    String fb = ch.fallbackUrl();
                    if (fb != null) {
                        // 20 秒没画面 → 自动切央视网备用源（黑幕一直盖着，用户看不到跳转过程）
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("一直没出画面，已切换央视网备用源…");
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        web.loadUrl(fb);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else if (!fbAttempted) {
                        // 卫视在央视网没有对应源，原样重试一次
                        fbAttempted = true;
                        attempt = 1;
                        grantedExtra = false;
                        lastReadyState = -1;
                        lastHasSrc = false;
                        overlay.setStatus("一直没出画面，正在重试…");
                        lowLinesOk = true;       // 网页放不了，画质差点也比没有强
                        lineQueue = Lines.of(MainActivity.this, ch, service.ready(), true);
                        ignorePlayingUntil = SystemClock.uptimeMillis() + PLAYING_GUARD_MS;
                        navigate(ch);
                        ui.postDelayed(this, SWITCH_TIMEOUT_MS);
                    } else {
                        fail("这个频道暂时出不来画面，按 OK 打开列表重选");
                    }
                } else {
                    fail(ch.fallbackUrl() != null
                            ? "主源和备用源都没出画面，按 OK 打开列表重选"
                            : "这个频道暂时出不来画面，按 OK 打开列表重选");
                }
            }
        };
        fbAttempted = false;
        // 网页还没加载完时，老电视光启动就要二十来秒，太早切到更重的备用页只会更慢
        ui.postDelayed(watchdog, !webWarm ? COLD_TIMEOUT_MS
                : twin != null ? TWIN_TIMEOUT_MS : SWITCH_TIMEOUT_MS);
    }

    /** 当前这次换台是否已经重试过（卫视没有央视网备用源时用）。 */
    private boolean fbAttempted = false;

    private void fail(String msg) {
        waiting = false;
        stuck = true;
        cancelWatchdog();
        overlay.setFailed(msg);
    }

    /**
     * 让「播放器组件」自己重新加载，页面本身不动。
     *
     * <p>注入脚本会先尝试点站点自带的频道项（站内正常换台路径，文档不刷新），
     * 失败才退回整页跳转；整页跳转时原生黑幕盖满全屏，用户看不到网页原貌闪一下。
     */
    private void navigate(final Channel ch) {
        if (ch.isExternal()) {
            navigateExternal(ch);
            return;
        }
        if (playNextLine()) return;
        navigateWeb(ch);
    }

    /** 内置服务刚就绪的这段时间还在抓频道，线路可能要过一会儿才通。 */
    private static final long LINE_SETTLE_MS = 90_000L;

    private final Runnable retryLine = new Runnable() {
        @Override public void run() {
            if (!waiting || stoppedPlayback || nativePlayer.active() || isFinishing()) return;
            Channel ch = playing();
            if (!ch.lineOnly()) return;
            lineQueue = Lines.of(MainActivity.this, ch, service.ready(), false);
            navigate(ch);
        }
    };

    private void navigateWeb(final Channel ch) {
        ui.removeCallbacks(lineTimeout);
        nativePlayer.stop();
        if (ch.lineOnly()) {
            parkWeb();
            if (BuiltinService.enabled(this) && IptvSource.isLocal(this) && !service.ready()) {
                hurryIptv(0);
                cancelWatchdog();        // onLocalReady 会重新起播
                overlay.setStatus("内置直播源服务启动中，就绪后自动播放…");
            } else if (service.ready()
                    && service.readyFor() < LINE_SETTLE_MS) {
                cancelWatchdog();        // 重试有自己的超时和截止时间
                overlay.setStatus("内置直播源服务正在准备线路，稍后自动播放…");
                ui.removeCallbacks(retryLine);
                ui.postDelayed(retryLine, 3000);
            } else {
                fail(service.ready() ? "这个频道的线路暂时不通，按 OK 选其它频道"
                        : "这个频道要先在设置里打开「内置直播源服务」");
            }
            return;
        }
        wakeWeb();
        final String url = ch.primaryUrl();
        webPending = true;
        if (!jsReady) {
            web.loadUrl(url);
            return;
        }
        final int token = ++webToken;
        StringBuilder labels = new StringBuilder("[");
        String[] ls = ch.pageLabels();
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) labels.append(',');
            labels.append(JSONObject.quote(ls[i]));
        }
        labels.append(']');

        String expr = "(function(){try{return window.__YSPTV?window.__YSPTV.go("
                + JSONObject.quote(url) + "," + labels + "):'NOJS';}catch(e){return 'ERR';}})()";
        try {
            web.evaluateJavascript(expr, value -> {
                if (token == webToken) webPending = false;
                if (value == null) return;
                String v = value.replace("\"", "");
                if (v.contains("NOJS") || v.contains("ERR")) {
                    web.loadUrl(url);
                }
            });
        } catch (Throwable t) {
            web.loadUrl(url);
        }
    }

    /** 外部直播源频道：优先原生硬解，格式不支持时退回内置 hls.js 播放页（assets/player.html）。 */
    private void navigateExternal(final Channel ch) {
        pendingPlayUrl = ch.extUrl;
        webPending = false;
        if (IptvSource.isLocal(this) && !service.ready() && needsLocalNode(ch)) {
            // 播放地址由本机服务提供，它还没起来；onLocalReady 会重新起播
            hurryIptv(0);
            cancelWatchdog();
            overlay.setStatus("内置直播源服务启动中，就绪后自动播放…");
            return;
        }
        if (!pendingPlayUrl.equals(webOnlyUrl)) {
            ui.removeCallbacks(lineTimeout);
            parkWeb();
            nativePlayer.play(pendingPlayUrl);
            return;
        }
        wakeWeb();
        String cur = null;
        try { cur = web.getUrl(); } catch (Throwable ignored) {}
        if (jsReady && cur != null && cur.contains("player.html")) {
            // 播放页已在：只让播放器换流，页面不动
            playExternal(pendingPlayUrl);
        } else {
            web.loadUrl("file:///android_asset/player.html");
        }
    }

    private void playExternal(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            web.evaluateJavascript("(function(){try{window.YSPPLAY&&window.YSPPLAY.play("
                    + JSONObject.quote(url) + ");}catch(e){}})()", null);
            web.evaluateJavascript("(function(){try{var v=document.getElementById('v');"
                    + "if(v){v.muted=false;v.volume=1;if(v.paused)v.play().catch(function(){});}}catch(e){}})()", null);
        } catch (Throwable ignored) {}
    }

    // ============================================================
    // 频道列表
    // ============================================================

    private void setupPanel() {
        panel.setProgramProvider(new ChannelPanel.ProgramProvider() {
            @Override public String programOf(int index) {
                Channel c = channels.get(index);
                String name = epg == null ? "" : epg.nowPlaying(c.pid);
                // 节目单按时间戳算，最准；没取到时才用网页上读来的
                return name.isEmpty() && index == currentIndex ? domProgram : name;
            }

            @Override public String nextProgramOf(int index) {
                Channel c = channels.get(index);
                return epg == null ? "" : epg.nextPlaying(c.pid);
            }
        });
        panel.setCallback(new ChannelPanel.Callback() {
            @Override public void onConfirm(int index) {
                digits.cancel();
                switchTo(index);
            }

            @Override public void onOpenSettings() {
                SettingsDialog.show(MainActivity.this, settingsHost);
            }
        });
        panel.setFavorites(Favorites.all(this));
    }

    // ============================================================
    // 设置、时钟、回看
    // ============================================================

    /** 设置界面里的改动落到播放和服务上。 */
    private final SettingsDialog.Host settingsHost = new SettingsDialog.Host() {
        @Override public void onServiceToggled(boolean on) {
            if (on) {
                progress.begin("正在解压并启动服务…");
                service.forgiveCrashes();
                Ui.toastLong(MainActivity.this, "已开启：正在后台解压并启动内置服务，"
                        + "频道会分批出现在「内置源」页签，期间不影响正常看内置 48 台");
                bootIptvService();
                return;
            }
            // 独立进程：直接停掉服务即关即生效，不用重启应用
            stopNode();
            progress.hide();
            iptv.forgetDelivered();
            if (channels.get(currentIndex).isExternal()) switchTo(0);
            applyExternal(new ArrayList<Channel>());
            Ui.toast(MainActivity.this, "已关闭内置直播源服务");
        }

        @Override public void onServerChanged() {
            // 改用别的服务器后，本机这份不用再占着内存
            if (!IptvSource.isLocal(MainActivity.this)) stopNode();
            bootIptvService();
        }

        @Override public void onQualityChanged() {
            Lines.forgetLow(MainActivity.this);
            web.evaluateJavascript("window.__YSPTV_DEFN='"
                    + WebQuality.get(MainActivity.this) + "'", null);
        }

        @Override public void checkServiceUpdate() {
            Updater.checkNow(MainActivity.this, updListener, false);
        }

        @Override public void checkAppUpdate() {
            AppUpdater.check(MainActivity.this, appUpdListener, false);
        }
    };

    private TextView buildClock() {
        TextView t = new TextView(this);
        t.setTextColor(0xE6FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 40 * Ui.scale(this));
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setShadowLayer(6f, 0f, 2f, 0xAA000000);
        return t;
    }

    private void startClock() {
        final java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA);
        ui.post(new Runnable() {
            @Override public void run() {
                String now = fmt.format(new java.util.Date());
                // 文字没变就别动它，否则每秒都要整屏重画一次
                if (clockView != null && !now.contentEquals(clockView.getText()))
                    clockView.setText(now);
                ui.postDelayed(this, 1000);
            }
        });
    }

    /** 回看：弹出当天节目单，选已播/正在播节目即回看（央视频 48 台）。 */
    private void showReplay() {
        Channel ch = playing();
        if (ch.isExternal()) {
            Ui.toast(this, "内置源暂不支持回看，请切到央视频频道");
            return;
        }
        java.util.List<EpgManager.Program> ps = epg == null
                ? java.util.Collections.<EpgManager.Program>emptyList()
                : epg.programs(ch.pid);
        long now = System.currentTimeMillis() / 1000L;
        final java.util.List<EpgManager.Program> past = new java.util.ArrayList<>();
        for (EpgManager.Program pr : ps) {
            if (pr.st == 0 || pr.st <= now) past.add(pr);
        }
        if (past.isEmpty()) {
            Ui.toast(this, "节目单还没加载出来，稍后再试");
            return;
        }
        String[] items = new String[past.size()];
        int sel = past.size() - 1;
        for (int i = 0; i < past.size(); i++) {
            EpgManager.Program pr = past.get(i);
            boolean live = pr.st > 0 && pr.et > now;
            items[i] = pr.startText + "  " + pr.name + (live ? "  （直播中）" : "");
            if (live) sel = i;
        }
        final int fsel = sel;
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(ch.name + " · 回看（当天节目单）")
                .setSingleChoiceItems(items, sel, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        EpgManager.Program pr = past.get(which);
                        if (which == fsel && pr.et > System.currentTimeMillis()/1000L) {
                            switchTo(currentIndex);
                            return;
                        }
                        // 走原生线路时网页停在别的台上，点不到这个节目
                        if (nativePlayer.active()) Ui.toastLong(MainActivity.this, "这个频道正在走直播线路，不支持回看");
                        else replayInPage(pr);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
        if (dlg.getListView() != null) dlg.getListView().setSelection(sel);
    }

    /** 在网页节目单里点这个节目。点中不等于能回看：网页真的换了片源才算数。 */
    private void replayInPage(final EpgManager.Program pr) {
        String expr = "window.__YSPTV?window.__YSPTV.replay("
                + JSONObject.quote(pr.name) + "," + JSONObject.quote(pr.startText) + "):'NOJS'";
        web.evaluateJavascript(expr, new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                if (v == null || !v.contains("CLICK")) {
                    Ui.toastLong(MainActivity.this, NO_REPLAY);
                    return;
                }
                final int at = currentIndex;
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (at != currentIndex || waiting || stoppedPlayback || web == null) return;
                        web.evaluateJavascript("!!(window.__YSPTV&&window.__YSPTV.replayed())",
                                new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String ok) {
                                Ui.toastLong(MainActivity.this, "true".equals(ok)
                                        ? "正在回看：" + pr.name : NO_REPLAY);
                            }
                        });
                    }
                }, 2500);
            }
        });
    }

    private static final String NO_REPLAY = "央视频网页版没有提供这个节目的回看";

    /** 收藏 / 取消收藏当前台，并同步到频道列表。 */
    private void toggleFavorite() {
        Channel ch = channels.get(currentIndex);
        boolean fav = Favorites.toggle(this, ch.pid);
        panel.setFavorites(Favorites.all(this));
        Ui.toast(this, (fav ? "已收藏 " : "已取消收藏 ") + ch.name);
    }

    /** 台号对应的下标，没有则为 -1。 */
    private int indexOfNo(int no) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).no == no) return i;
        }
        return -1;
    }

    // ============================================================
    // 遥控器
    // ============================================================

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (e.getAction() == KeyEvent.ACTION_DOWN && onKeyPressed(code, e.getRepeatCount())) return true;
        // 自己处理的键，松开也不再往下传（返回键除外，系统只认按下）
        if (e.getAction() == KeyEvent.ACTION_UP && code != KeyEvent.KEYCODE_BACK && ownKey(code)) return true;
        return super.dispatchKeyEvent(e);
    }

    private static boolean ownKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_MENU:
                return true;
            default:
                return Keys.zap(code) != 0 || Keys.isOk(code) || Keys.digit(code) >= 0;
        }
    }

    /** 返回 true 表示这个键已处理。 */
    private boolean onKeyPressed(int code, int repeat) {
        if (Keys.zap(code) != 0) {
            onZapKey(code, repeat);
            return true;
        }
        if (Keys.isOk(code)) {
            onOkKey(repeat);
            return true;
        }
        if (Keys.digit(code) >= 0) {
            digits.push(Keys.digit(code));
            return true;
        }
        switch (code) {
            case KeyEvent.KEYCODE_SETTINGS:
                // 必须由应用消费，否则会被盒子系统接管，直接跳到系统设置
                if (panel.isOpen()) panel.close();
                SettingsDialog.show(this, settingsHost);
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (panel.isOpen()) {
                    panel.close();
                    SettingsDialog.show(this, settingsHost);
                } else {
                    showReplay();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (!panel.isOpen()) showReplay();
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (repeat == 0) onBackKey();      // 长按不算「连按两次」
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                // 列表打开时 ◀▶ 切换分组页签（收藏/央视/卫视/全部）
                if (panel.isOpen()) panel.cycleMode(code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                return true;
            default:
                return false;
        }
    }

    private void onZapKey(int code, int repeat) {
        long now = SystemClock.uptimeMillis();
        if (repeat > 0 && now - lastZapAt < ZAP_THROTTLE_MS) return;
        lastZapAt = now;
        digits.cancel();
        int d = Keys.zap(code);
        if (!panel.isOpen()) {
            zap(d);
            return;
        }
        // 列表里台号从上往下排，▲▼ 只管光标往哪边走
        boolean arrow = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;
        panel.move(arrow ? -d : d);
    }

    private void onOkKey(int repeat) {
        if (repeat > 0) {
            // 长按（第一次重复）= 收藏 / 取消收藏当前台
            if (repeat == 1 && !panel.isOpen() && !stuck) toggleFavorite();
        } else if (digits.active()) {
            digits.commit();                       // 输完台号按 OK：不等了，马上跳
        } else if (panel.isOpen()) {
            panel.confirm();
        } else if (stuck || !overlay.isShowing()) {
            panel.open(currentIndex);              // 从左侧滑出频道列表
        }
    }

    private void onBackKey() {
        if (digits.active()) {
            digits.cancel();
            return;
        }
        if (panel.isOpen()) {
            panel.close();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastBackAt >= BACK_EXIT_MS) {
            lastBackAt = now;
            Ui.toast(this, "再按一次退出");
        } else if (!moveTaskToBack(true)) {
            // 退到后台而不销毁：老电视从零加载网页要二十来秒，留着就能几秒打开
            finish();
        }
    }
}
