package com.ysp.tv;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.util.Locale;

/**
 * 直播源频道的原生播放器：分片下载、解封装都在原生线程，画面直接走电视的硬件解码器。
 *
 * <p>网页里用 hls.js 播同样的流，要在渲染进程的主线程上用 JS 逐字节重新封装，
 * 电视的 CPU 很容易跟不上；另外 Chrome 不支持的 MP2 音频、HEVC 视频，这里多半也能播。
 */
@UnstableApi
final class NativePlayer extends FrameLayout {

    interface Listener {
        /** 首帧画面（或纯音频频道的声音）出来了。 */
        void onStarted();
        /** 流已经连上，正在缓冲。 */
        void onLoading();
        /**
         * 播不了。
         *
         * @param tryWeb true 表示不是网络问题（格式 / 解码），值得换网页播放器再试
         */
        void onFailed(String url, boolean tryWeb);
        /** 画面出来后反复卡顿：线路带宽喂不饱。 */
        void onStalling(String url);
        /** 知道这条线路最高有多少线了（通常在首帧之前）。 */
        void onVideoHeight(String url, int height);
    }

    private static final String TAG = "ysp-native";
    private static final int MAX_RETRY = 2;

    private final SurfaceView surface;
    private final Listener listener;
    private final String userAgent;
    private ExoPlayer player;
    private String url = "";
    private boolean started;
    private boolean asProgressive;
    private int retry;
    private long lastErrorAt;
    /** 上次出错之后恢复播放的时刻。 */
    private long readyAt;
    /** 恢复后稳定播了这么久，之前的重试次数就不算了。 */
    private static final long RETRY_RESET_MS = 60_000L;
    private boolean quick;
    private int rebuffers;
    private long firstRebufferAt;

    /** 单次缓冲超过 5 秒。 */
    private final Runnable longStall = new Runnable() {
        @Override public void run() {
            if (player != null && started && !url.isEmpty()) listener.onStalling(url);
        }
    };

    NativePlayer(Context ctx, String userAgent, Listener listener) {
        super(ctx);
        this.userAgent = userAgent;
        this.listener = listener;
        setBackgroundColor(0xFF000000);
        surface = new SurfaceView(ctx);
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        setVisibility(GONE);
    }

    boolean active() {
        return !url.isEmpty();
    }

    void play(String u) { play(u, false); }

    /** @param quick 还有别的线路可换：出错立即上报，不在这条上反复重试 */
    void play(String u, boolean quick) {
        url = u;
        this.quick = quick;
        retry = 0;
        String path = String.valueOf(Uri.parse(u).getPath()).toLowerCase(Locale.ROOT);
        asProgressive = path.endsWith(".mp4") || path.endsWith(".ts") || path.endsWith(".flv")
                || path.endsWith(".mp3") || path.endsWith(".aac");
        setVisibility(VISIBLE);
        ensurePlayer();
        start();
    }

    /** 停播并让出解码器；换回网页频道、退到后台时调用。 */
    void stop() {
        url = "";
        removeCallbacks(longStall);
        setVisibility(GONE);
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private void start() {
        started = false;
        rebuffers = 0;
        removeCallbacks(longStall);
        MediaItem.Builder item = new MediaItem.Builder().setUri(url);
        // 很多源的地址没有 .m3u8 后缀（302 / php 接口），必须显式告诉播放器按 HLS 解析
        if (!asProgressive) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        player.setMediaItem(item.build());
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void ensurePlayer() {
        if (player != null) return;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(8000)
                .setReadTimeoutMs(12000);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(getContext())
                .setEnableDecoderFallback(true);
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                // 攒 1 秒就起播，换台快；卡过一次后攒够 4 秒再继续，避免一秒一停
                .setBufferDurationsMs(15000, 40000, 1000, 4000)
                .build();
        player = new ExoPlayer.Builder(getContext(), renderers,
                new DefaultMediaSourceFactory(http))
                .setLoadControl(load)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        player.setVideoSurfaceView(surface);
        player.addListener(new Player.Listener() {
            @Override public void onRenderedFirstFrame() {
                markStarted();
            }

            @Override public void onTracksChanged(Tracks tracks) {
                if (!tracks.isEmpty() && !started) listener.onLoading();
            }

            @Override public void onIsPlayingChanged(boolean isPlaying) {
                // 电台等没有画面的频道等不到首帧，出声就算成功
                if (isPlaying && !player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                    markStarted();
                }
            }

            @Override public void onPlaybackStateChanged(int state) {
                removeCallbacks(longStall);
                if (state == Player.STATE_READY && readyAt <= lastErrorAt) {
                    readyAt = android.os.SystemClock.elapsedRealtime();
                }
                if (state != Player.STATE_BUFFERING || !started) return;
                postDelayed(longStall, 5000);
                long now = android.os.SystemClock.elapsedRealtime();
                if (rebuffers == 0 || now - firstRebufferAt > 60000) {
                    rebuffers = 0;
                    firstRebufferAt = now;
                }
                if (++rebuffers >= 3) {      // 一分钟内第三次停下来缓冲
                    rebuffers = 0;
                    listener.onStalling(url);
                }
            }

            @Override public void onVideoSizeChanged(VideoSize size) {
                fit(size);
                if (size.height > 0 && !url.isEmpty()) {
                    listener.onVideoHeight(url, Math.max(size.height, bestHeight()));
                }
            }

            @Override public void onPlayerError(PlaybackException e) {
                handleError(e);
            }
        });
    }

    private void markStarted() {
        if (started) return;
        started = true;
        retry = 0;
        listener.onStarted();
    }

    private void handleError(PlaybackException e) {
        if (player == null || url.isEmpty()) return;
        Log.w(TAG, "error " + e.getErrorCodeName() + " cause=" + e.getCause() + " url=" + url);
        int code = e.errorCode;
        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();   // 卡太久掉出直播窗口，追到最新
            player.prepare();
            return;
        }
        if (quick && !started) {
            listener.onFailed(url, true);
            return;
        }
        boolean parsing = code >= 3000 && code < 4000;
        if (parsing && !asProgressive && !started) {
            asProgressive = true;             // 不是 HLS，按普通流再试一次
            start();
            return;
        }
        // 连看几小时难免偶尔断一下，每次都该有完整的重试机会，不能累计到第三次就放弃
        long now = android.os.SystemClock.elapsedRealtime();
        if (started && readyAt > lastErrorAt && now - readyAt > RETRY_RESET_MS) retry = 0;
        lastErrorAt = now;
        if (++retry <= MAX_RETRY) {
            final String failed = url;
            postDelayed(new Runnable() {
                @Override public void run() {
                    if (player == null || !failed.equals(url)) return;
                    player.seekToDefaultPosition();
                    player.prepare();
                }
            }, 1000L * retry);
            return;
        }
        boolean network = code >= 2000 && code < 3000;
        listener.onFailed(url, !network);
    }

    /** 这条线路最高能到多高：多档位的流会先从低档起播，不能拿当前档位当它的清晰度。 */
    private int bestHeight() {
        int best = 0;
        if (player == null) return best;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                if (g.isTrackSupported(i)) best = Math.max(best, g.getTrackFormat(i).height);
            }
        }
        return best;
    }

    /** 按画面比例留黑边。 */
    private void fit(VideoSize size) {
        int w = getWidth(), h = getHeight();
        if (size.width == 0 || size.height == 0 || w == 0 || h == 0) return;
        float ratio = size.width * size.pixelWidthHeightRatio / size.height;
        LayoutParams lp = (LayoutParams) surface.getLayoutParams();
        // 与屏幕比例差 2% 以内直接铺满，免得留一条细边
        if (Math.abs(ratio - (float) w / h) / ratio < 0.02f) {
            lp.width = lp.height = LayoutParams.MATCH_PARENT;
        } else if (ratio > (float) w / h) {
            lp.width = w;
            lp.height = Math.round(w / ratio);
        } else {
            lp.width = Math.round(h * ratio);
            lp.height = h;
        }
        surface.setLayoutParams(lp);
    }

    /** 排查卡顿用的一行统计。 */
    String stats() {
        if (player == null) return "idle";
        androidx.media3.exoplayer.DecoderCounters c = player.getVideoDecoderCounters();
        VideoSize v = player.getVideoSize();
        return "state=" + player.getPlaybackState() + " pos=" + player.getCurrentPosition()
                + " buf=" + player.getTotalBufferedDuration() + " " + v.width + "x" + v.height
                + (c == null ? "" : " frames=" + c.renderedOutputBufferCount
                        + " drop=" + c.droppedBufferCount);
    }
}
