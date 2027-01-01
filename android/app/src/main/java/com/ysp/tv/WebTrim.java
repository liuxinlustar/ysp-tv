package com.ysp.tv;

import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 网页启动瘦身：看直播用不到的脚本（调试面板、统计上报、VR）直接回一个空文件或空壳。
 * 这些脚本在老电视上要占好几秒 CPU。只拦脚本，不碰取流、鉴权和播放器。
 */
final class WebTrim {

    private static final String[] SKIP = {
            "/vconsole.min.js",
            "/qt_web.umd.js",
            "/player/vr/index.js",
            "/player/vr/three.js",
            "/cctvh5-trace.min.js",
    };

    /** 首页会调一次 Trace.init()，给个空壳，免得后面的脚本跟着停。 */
    private static final String TRACE_STUB =
            "window['cctvh5-trace']={'default':{init:function(){},report:function(){}}};";

    private WebTrim() {}

    /**
     * 央视频 CDN 回的 Date 是几个月前的，脚本在网页缓存里永远算过期，每次启动都要先联网核对一遍。
     * 启动页和它引用的脚本直接用缓存里的；轮到接口请求之前恢复正常，接口数据绝不用旧的。
     */
    static boolean endsStaticPhase(WebResourceRequest req) {
        Uri u = req == null ? null : req.getUrl();
        String host = u == null ? null : u.getHost(), path = u == null ? null : u.getPath();
        if (host == null || path == null) return true;
        if (req.isForMainFrame()) return false;
        boolean script = path.endsWith(".js") || path.endsWith(".css");
        return !script || path.contains("/chunk-") && !path.contains("vendors");
    }

    static WebResourceResponse intercept(WebResourceRequest req) {
        Uri u = req == null ? null : req.getUrl();
        String path = u == null ? null : u.getPath();
        if (path == null) return null;
        for (String s : SKIP) {
            if (!path.endsWith(s)) continue;
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            String body = s.contains("trace") ? TRACE_STUB : "";
            return new WebResourceResponse("application/javascript", "utf-8", 200, "OK", h,
                    new ByteArrayInputStream(body.getBytes()));
        }
        return null;
    }
}
