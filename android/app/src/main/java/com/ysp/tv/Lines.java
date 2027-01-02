package com.ysp.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 内置卫视频道的原生备选线路。
 *
 * <p>央视频网页的分片要在网页里用 JS 解密，电视 CPU 吃力；同一个卫视在直播源列表里
 * 往往还有省台官方线路，不加密、能直接硬解，起播和流畅度都好得多，所以优先用它。
 */
final class Lines {

    private static final String PREFS = "ysp_tv_lines";
    /** 实际播放失败的线路多久内不再试；存盘，重启后也不用再白等一次超时。 */
    private static final long BAD_MS = 3 * 24 * 60 * 60 * 1000L;
    private static final String BAD_KEY = "bad:";
    /** 清晰度不够的线路：网页能放 1080P，宁可慢两三秒也走网页。隔一阵再看它有没有变清楚。 */
    private static final long LOW_MS = 30 * 24 * 60 * 60 * 1000L;
    private static final String LOW_KEY = "low:";
    /** 低于这个高度算不够清晰（1080P 有的源是 1072 之类的高度，留点余量）；手动选了低档就按那一档算。 */
    static int minHeight(Context ctx) {
        String q = WebQuality.get(ctx);
        return "shd".equals(q) ? 700 : "hd".equals(q) ? 520 : 1000;
    }

    /** 清晰度设置变了：以前按旧标准判的「不够清晰」作废。 */
    static void forgetLow(Context ctx) {
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        for (String k : p.getAll().keySet()) if (k.startsWith(LOW_KEY)) e.remove(k);
        e.apply();
    }

    /** 台名 → 线路，由列表解析线程整体替换。 */
    private static volatile Map<String, List<String>> table = Collections.emptyMap();
    private static final Map<String, Long> badUntil = new java.util.concurrent.ConcurrentHashMap<>();

    private Lines() {}

    static void replace(Map<String, List<String>> t) { table = t; }

    /** 不适合当备选的线路。 */
    static boolean usable(String url) {
        // 央视频直连线路会按出口 IP 限频，家用网络播几分钟就整条 403
        if (url.contains("/ysp-")) return false;
        // 纯数字路径是咪咕线路，未登录时基本取不到流
        // 不经本机服务的裸地址来路不明、时好时坏（湖南卫视的几条实测常超时），不如直接走网页
        if (!url.startsWith(IptvSource.LOCAL_SERVER)) return false;
        return !url.substring(IptvSource.LOCAL_SERVER.length()).matches("/\\d+");
    }

    /** 某个内置频道现在可以试的线路，最好的在最前。lowOk：清晰度不够的也算上。 */
    static List<String> of(Context ctx, Channel ch, boolean localReady, boolean lowOk) {
        List<String> all = table.get(key(ch.name));
        List<String> out = new ArrayList<>();
        if (all == null || !localReady) return out;
        String good = prefs(ctx).getString(ch.pid, "");
        long now = SystemClock.elapsedRealtime();
        for (String u : all) {
            Long bad = badUntil.get(u);
            // 只能走线路的台没有别的办法，标记过不通也要再试
            if (!ch.lineOnly() && (bad != null && bad > now || failedLately(ctx, u)
                    || !lowOk && lowRes(ctx, u))) continue;
            if (u.equals(good)) out.add(0, u);
            else out.add(u);
        }
        return out;
    }

    /**
     * 后台把每条线路的清单取一次，取不到的先记下，免得换台时才逐条试错。
     * 只取清单不取分片，两路并发，对省台服务器和本机都很轻。
     */
    static void probe(Context c) {
        final Context ctx = c.getApplicationContext();
        if (probing) return;
        probing = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // 等频道抓取完，表才是全的
                    Thread.sleep(PROBE_DELAY_MS);
                    probeAll(ctx);
                } catch (InterruptedException ignored) {
                } finally {
                    probing = false;
                }
            }
        }, "ysp-lines");
        t.setDaemon(true);
        t.start();
    }

    private static final long PROBE_DELAY_MS = 40_000L;
    private static final long PROBE_BAD_MS = 2 * 60 * 60 * 1000L;
    private static volatile boolean probing;

    private static void probeAll(Context ctx) throws InterruptedException {
        final List<String> urls = new ArrayList<>();
        for (Channel ch : Channel.all()) {
            List<String> l = table.get(key(ch.name));
            if (l == null) continue;
            // 播成功过的不探测：服务忙时清单也会慢，误判一次就要两小时走不了好线路
            for (String u : l) if (!proven(ctx, ch, u)) urls.add(u);
        }
        final List<String> failed = Collections.synchronizedList(new ArrayList<String>());
        final java.util.concurrent.atomic.AtomicInteger next =
                new java.util.concurrent.atomic.AtomicInteger();
        Thread[] ts = new Thread[2];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(new Runnable() {
                @Override public void run() {
                    int k;
                    while ((k = next.getAndIncrement()) < urls.size()) {
                        if (!alive(urls.get(k))) failed.add(urls.get(k));
                    }
                }
            }, "ysp-lines-" + i);
            ts[i].setDaemon(true);
            ts[i].start();
        }
        for (Thread x : ts) x.join();
        android.util.Log.i("ysp-tv", "lines probed " + urls.size() + " bad " + failed.size());
        // 全军覆没说明是自己断网，不能算线路的错
        if (!urls.isEmpty() && failed.size() == urls.size()) return;
        long until = SystemClock.elapsedRealtime() + PROBE_BAD_MS;
        for (String u : failed) badUntil.put(u, until);
    }

    private static boolean alive(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
            long t0 = SystemClock.elapsedRealtime();
            if (c.getResponseCode() != 200) return false;
            java.io.InputStream in = c.getInputStream();
            byte[] b = new byte[64];
            int n = 0, k;       // 一次 read 可能只给几个字节，读够再判断
            while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k;
            in.close();
            // 光清单就要三秒多的线路，起播一定超时
            if (SystemClock.elapsedRealtime() - t0 > 3000) return false;
            return n >= 7 && new String(b, 0, n, "UTF-8").contains("#EXTM3U");
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static void markGood(Context ctx, Channel ch, String url) {
        badUntil.remove(url);
        prefs(ctx).edit().putString(ch.pid, url).remove(BAD_KEY + url).apply();
    }

    /** 这条线路以前在本机播成功过。 */
    static boolean proven(Context ctx, Channel ch, String url) {
        return url.equals(prefs(ctx).getString(ch.pid, ""));
    }

    static void markBad(Context ctx, Channel ch, String url) {
        // 播成功过的线路失败一次多半是偶然，先歇几分钟；再失败才记一天
        if (proven(ctx, ch, url)) {
            prefs(ctx).edit().remove(ch.pid).apply();
            restBriefly(url);
            return;
        }
        prefs(ctx).edit().putLong(BAD_KEY + url, System.currentTimeMillis()).apply();
    }

    static void markLow(Context ctx, Channel ch, String url) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (proven(ctx, ch, url)) e.remove(ch.pid);
        e.putLong(LOW_KEY + url, System.currentTimeMillis()).apply();
    }

    /** 替身没放出来，多久内不再试：来回换台时不能每次都白等，但多半是偶然，也不该让人一直看低清。 */
    private static final long TWIN_BAD_MS = 10 * 60 * 1000L;
    private static final String TWIN_BAD_KEY = "twinbad:";

    /** 直播源频道对应的内置频道（网页有 1080P）；没有同名的、或最近放不出来时返回 null。 */
    static Channel twin(Context ctx, Channel ext) {
        String k = key(ext.name);
        for (Channel c : Channel.all()) {
            if (c.lineOnly() || !k.equals(key(c.name)) && !k.equals(key(c.shortName()))) continue;
            long age = System.currentTimeMillis() - prefs(ctx).getLong(TWIN_BAD_KEY + c.pid, 0L);
            return age >= 0 && age < TWIN_BAD_MS ? null : c;
        }
        return null;
    }

    static void markTwinBad(Context ctx, Channel twin) {
        prefs(ctx).edit().putLong(TWIN_BAD_KEY + twin.pid, System.currentTimeMillis()).apply();
    }

    static boolean lowRes(Context ctx, String url) {
        long age = System.currentTimeMillis() - prefs(ctx).getLong(LOW_KEY + url, 0L);
        return age >= 0 && age < LOW_MS;
    }

    /** 播着播着断的：多半是网络波动，只歇几分钟，不记一天。 */
    static void restBriefly(String url) {
        badUntil.put(url, SystemClock.elapsedRealtime() + REST_MS);
    }

    private static final long REST_MS = 5 * 60 * 1000L;

    private static boolean failedLately(Context ctx, String url) {
        long age = System.currentTimeMillis() - prefs(ctx).getLong(BAD_KEY + url, 0L);
        return age >= 0 && age < BAD_MS;
    }

    static String key(String name) {
        String k = name.replace(" ", "").replace("-", "").toUpperCase(java.util.Locale.ROOT);
        return "福建东南卫视".equals(k) ? "东南卫视" : k;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
