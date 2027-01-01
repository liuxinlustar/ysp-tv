package com.ysp.tv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 读写文件、HTTP 下载、解压这些各处都要用的小工具。 */
final class Io {

    private Io() {}

    // ===================== 流和文件 =====================

    /** 读完并关闭。 */
    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(16 * 1024);
            copy(i, bo);
            return bo.toByteArray();
        }
    }

    static String text(InputStream in) throws IOException {
        return new String(readAll(in), StandardCharsets.UTF_8);
    }

    static String text(File f) throws IOException {
        return text(new FileInputStream(f));
    }

    static void write(File f, String text) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[32 * 1024];
        int k;
        while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] cs = f.listFiles();
        if (cs != null) for (File c : cs) deleteTree(c);
        f.delete();
    }

    /** 解压并关闭 in；skip 命中的条目不落盘。 */
    static void unzip(InputStream in, File dst, Predicate<String> skip) throws IOException {
        String root = dst.getCanonicalPath() + File.separator;
        try (ZipInputStream z = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                String name = e.getName();
                if (skip.test(name)) continue;
                File out = new File(dst, name);
                // 防路径穿越（../）
                if (!(out.getCanonicalPath() + File.separator).startsWith(root)) {
                    throw new IOException("bad zip entry: " + name);
                }
                File dir = e.isDirectory() ? out : out.getParentFile();
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdirs failed: " + dir);
                if (e.isDirectory()) continue;
                try (FileOutputStream o = new FileOutputStream(out)) {
                    copy(z, o);
                }
            }
        }
    }

    // ===================== HTTP =====================

    static String getText(String url, String userAgent, int timeoutMs) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(16 * 1024);
        download(url, userAgent, timeoutMs, timeoutMs, bo);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    static void download(String url, String userAgent, int connectMs, int readMs, File to)
            throws IOException {
        try (FileOutputStream o = new FileOutputStream(to)) {
            download(url, userAgent, connectMs, readMs, o);
        }
    }

    private static void download(String url, String userAgent, int connectMs, int readMs,
                                 OutputStream out) throws IOException {
        // 系统不跟 http / https 之间的跳转，自己跟
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setConnectTimeout(connectMs);
                c.setReadTimeout(readMs);
                c.setRequestProperty("User-Agent", userAgent);     // GitHub API 必须带
                c.setRequestProperty("Accept", "*/*");
                int code = c.getResponseCode();
                String next = c.getHeaderField("Location");
                if (code >= 301 && code <= 308 && next != null) {
                    url = new URL(new URL(url), next).toString();
                    continue;
                }
                if (code != 200) throw new IOException("HTTP " + code);
                try (InputStream in = c.getInputStream()) {
                    copy(in, out);
                }
                return;
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("重定向次数过多");
    }
}
