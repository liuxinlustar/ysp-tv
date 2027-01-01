package com.ysp.tv;

import android.content.Context;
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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 对接 akiralereal/iptv（Node.js 自托管直播源聚合服务）：
 * 从 <code>http://&lt;host&gt;:1905/interface.m3u</code> 拉播放列表并解析成频道。
 *
 * <p>服务端把央视频/咪咕/地方广电/哔哩哔哩等聚合成上千个台，这里原样接入：
 * 台号接在内置 48 个台之后，播放走内置 hls.js 播放页（assets/player.html）。
 */
public final class IptvSource {

    public interface Listener {
        /**
         * 拉取解析完成（无论成败）。
         *
         * @param changed 与上次交付的列表相比是否有变化；false 时 channels 为 null
         */
        void onLoaded(boolean ok, boolean changed, List<Channel> channels, String message);
    }

    private static final String TAG = "ysp-iptv";
    private static final String PREFS = "ysp_tv_prefs";
    private static final String KEY_SERVER = "iptv_server";
    /** 内置 Node 服务的地址（NodeRunner 启动在本机 1905 端口）。 */
    public static final String LOCAL_SERVER = "http://127.0.0.1:1905";
    private static final int TIMEOUT_MS = 15_000;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private static final String CACHE_FILE = "iptv-playlist.m3u";

    private final File cacheFile;
    /** 以下字段只在主线程读写。 */
    private boolean busy;
    private boolean again;
    /** 界面已销毁：在途的结果丢掉，也不再接新请求。 */
    private boolean closed;
    /** 上次交付给界面的播放列表原文，及它来自哪个服务器。 */
    private String lastBody = "";
    private String lastServer = "";

    public IptvSource(Context ctx) {
        cacheFile = new File(ctx.getApplicationContext().getFilesDir(), CACHE_FILE);
    }

    private static volatile String cacheServer = "";

    // ===================== 服务器地址配置 =====================

    /** 默认本机内置服务；用户在设置里填了别的地址则用用户的。 */
    public static String server(Context ctx) {
        String s = cacheServer;
        if (!s.isEmpty()) return s;
        s = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SERVER, "");
        cacheServer = s;
        return s.isEmpty() ? LOCAL_SERVER : s;
    }

    /** 是否用内置本机服务（未在设置里改过地址）。 */
    public static boolean isLocal(Context ctx) {
        return server(ctx).equals(LOCAL_SERVER);
    }

    public static void setServer(Context ctx, String url) {
        String v = url == null ? "" : url.trim();
        // 遥控器输入常漏掉协议头，补上，否则 URL 解析直接失败
        if (!v.isEmpty() && !v.contains("://")) v = "http://" + v;
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.equals(LOCAL_SERVER)) v = ""; // 本机地址等于默认值，存空
        cacheServer = v;
        ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SERVER, v).apply();
    }

    public static boolean configured(Context ctx) {
        return !server(ctx).isEmpty();
    }

    /** 拼播放列表地址（mpass 部署的密码前缀由用户直接写进地址里）。 */
    public static String playlistUrl(String server) {
        if (server.endsWith("/interface.m3u")) return server;
        if (server.endsWith(".m3u")) return server;
        return server + "/interface.m3u";
    }

    // ===================== 拉取与解析 =====================

    /** 后台拉取最新播放列表；结果回调到主线程。拉取途中再次调用会在结束后补拉一次。 */
    public void refresh(final Listener listener) {
        if (closed) return;
        if (busy) {
            again = true;
            return;
        }
        busy = true;
        final String srv = cacheServer.isEmpty() ? LOCAL_SERVER : cacheServer;
        final String prev = srv.equals(lastServer) ? lastBody : "";
        pool.execute(new Runnable() {
            @Override public void run() {
                String body = null, error = null;
                List<Channel> list = null;
                try {
                    body = httpGet(playlistUrl(srv));
                    // 服务刚启动、列表还没生成时会以 200 返回「获取失败」四个字
                    if (!body.trim().startsWith("#EXTM3U")) throw new Exception("播放列表尚未生成");
                    if (!body.equals(prev)) {
                        list = parse(body);   // 上千个频道，不能放主线程
                        if (!list.isEmpty()) writeCache(srv, body);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "fetch m3u failed: " + t);
                    error = String.valueOf(t.getMessage());
                }
                final String fbody = body, ferror = error;
                final List<Channel> flist = list;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy = false;
                        if (closed) return;
                        boolean rerun = again;
                        again = false;
                        // 拉取途中用户改了地址：这份结果作废
                        String now = cacheServer.isEmpty() ? LOCAL_SERVER : cacheServer;
                        if (!now.equals(srv)) {
                            refresh(listener);
                            return;
                        }
                        if (ferror != null) {
                            listener.onLoaded(false, false, null, ferror);
                        } else if (flist == null) {
                            listener.onLoaded(true, false, null, "");
                        } else {
                            lastBody = fbody;
                            lastServer = srv;
                            listener.onLoaded(true, true, flist, flist.size() + " 个频道");
                        }
                        if (rerun) refresh(listener);
                    }
                });
            }
        });
    }

    /** 读上次成功的列表，让「直播源」一打开就有内容。没有缓存时 channels 为空列表。 */
    public void loadCache(final Listener listener) {
        if (closed) return;
        final String srv = cacheServer.isEmpty() ? LOCAL_SERVER : cacheServer;
        pool.execute(new Runnable() {
            @Override public void run() {
                String body = "";
                List<Channel> list = new ArrayList<>();
                try {
                    if (cacheFile.exists()) {
                        String raw = readAll(new FileInputStream(cacheFile));
                        int nl = raw.indexOf('\n');
                        // 首行记录来源地址，换过服务器的旧缓存不能用
                        if (nl > 0 && raw.substring(0, nl).equals(srv)) {
                            body = raw.substring(nl + 1);
                            list = parse(body);
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "read cache failed: " + t);
                }
                final String fbody = body;
                final List<Channel> flist = list;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (!flist.isEmpty() && lastBody.isEmpty()) {
                            lastBody = fbody;
                            lastServer = srv;
                        }
                        listener.onLoaded(true, true, flist, "");
                    }
                });
            }
        });
    }

    /** 界面已清空外部频道（关闭内置服务）：下次拉到同样内容也要重新交付。 */
    public void forgetDelivered() {
        lastBody = "";
        lastServer = "";
    }

    public void shutdown() {
        closed = true;
        pool.shutdownNow();
    }

    private void writeCache(String srv, String body) {
        File tmp = new File(cacheFile.getPath() + ".tmp");
        try {
            FileOutputStream o = new FileOutputStream(tmp);
            try {
                o.write((srv + "\n" + body).getBytes(StandardCharsets.UTF_8));
            } finally {
                o.close();
            }
            if (!tmp.renameTo(cacheFile)) tmp.delete();
        } catch (Throwable t) {
            Log.w(TAG, "write cache failed: " + t);
        }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[16384];
            int k;
            while ((k = in.read(buf)) > 0) bo.write(buf, 0, k);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    /**
     * 极简 M3U 解析：只关心 #EXTINF 的 group-title 与名称、以及紧随其后的 URL 行。
     * 同名同分组的台保留第一个（服务端已做过一轮去重，这里只防外部源重复追加）。
     */
    public static List<Channel> parse(String m3u) {
        java.util.Map<String, List<String>> table = new java.util.HashMap<>();
        List<Channel> out = new ArrayList<>();
        if (m3u == null || m3u.isEmpty()) return out;

        Map<String, Boolean> seen = new LinkedHashMap<>();
        String pendingGroup = "";
        String pendingName = "";

        String[] lines = m3u.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                if (line.startsWith("#EXTINF")) {
                    pendingGroup = attr(line, "group-title");
                    if (pendingGroup.isEmpty()) pendingGroup = "其他"; // 无分组的台否则在分组页签里看不到
                    int c = nameComma(line);
                    pendingName = c >= 0 && c < line.length() - 1
                            ? line.substring(c + 1).trim() : "";
                }
                continue;
            }
            // URL 行
            if (pendingName.isEmpty()) continue;
            String name = pendingName;
            pendingName = "";
            String group = pendingGroup;
            if (line.startsWith("http") && Lines.usable(line)) {
                String k = Lines.key(name);
                List<String> urls = table.get(k);
                if (urls == null) table.put(k, urls = new ArrayList<>());
                urls.add(line);
            }
            String key = group + "|" + name;
            if (seen.containsKey(key)) continue;
            seen.put(key, Boolean.TRUE);

            if (!line.startsWith("http://") && !line.startsWith("https://")) continue;
            String pid = "iptv:" + md5(key).substring(0, 12);
            out.add(new Channel(out.size() + 49, name, pid, line, group));
        }
        if (!out.isEmpty()) Lines.replace(table);
        return out;
    }

    /** 属性和台名之间的逗号：第一个不在引号里的。台名自身可以含逗号和引号。 */
    static int nameComma(String line) {
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') quoted = !quoted;
            else if (ch == ',' && !quoted) return i;
        }
        return line.lastIndexOf(',');      // 引号不成对，按最后一个逗号算
    }

    /** 取 EXTINF 行的属性值，如 group-title="卫视"。 */
    private static String attr(String line, String key) {
        int i = line.indexOf(key + "=\"");
        if (i < 0) return "";
        int s = i + key.length() + 2;
        int e = line.indexOf('"', s);
        return e > s ? line.substring(s, e) : "";
    }

    private static String md5(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("MD5");
            byte[] b = d.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) {
                sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }
}
