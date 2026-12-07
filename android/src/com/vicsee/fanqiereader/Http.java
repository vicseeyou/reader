package com.vicsee.fanqiereader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** 书源抓取用的轻量 HTTP 工具：跟随跳转、解 gzip、猜编码。 */
public final class Http {

    private static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private Http() {
    }

    public static String get(String url) throws IOException {
        return get(url, null);
    }

    public static String get(String url, Map<String, String> headers) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) sleep(350L * attempt);
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(25000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() == null || e.getKey().isEmpty()) continue;
                        if (e.getValue() == null) continue;
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (in == null) throw new IOException("HTTP " + code);
                try {
                    String enc = c.getContentEncoding();
                    if (enc != null && enc.toLowerCase().contains("gzip")) {
                        in = new GZIPInputStream(in);
                    }
                    byte[] raw = readAll(in);
                    if (code >= 200 && code < 300) {
                        return new String(raw, charsetOf(c.getContentType(), raw));
                    }
                    last = new IOException("HTTP " + code);
                } finally {
                    try {
                        in.close();
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException e) {
                last = e;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw last == null ? new IOException("抓取失败") : last;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        return buf.toByteArray();
    }

    /** 抓二进制（封面图等），同样跟随跳转、解 gzip。 */
    public static byte[] getBytes(String url, Map<String, String> headers) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) sleep(350L * attempt);
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(25000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "image/*,*/*;q=0.8");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() == null || e.getKey().isEmpty()) continue;
                        if (e.getValue() == null) continue;
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) {
                    last = new IOException("HTTP " + code);
                    continue;
                }
                InputStream in = c.getInputStream();
                try {
                    String enc = c.getContentEncoding();
                    if (enc != null && enc.toLowerCase().contains("gzip")) {
                        in = new GZIPInputStream(in);
                    }
                    return readAll(in);
                } finally {
                    try {
                        in.close();
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException e) {
                last = e;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw last == null ? new IOException("抓取失败") : last;
    }

    /** 优先用响应头里的 charset；没有就按 UTF-8 / GBK 试。 */
    private static Charset charsetOf(String contentType, byte[] raw) {
        if (contentType != null) {
            String lower = contentType.toLowerCase();
            int i = lower.indexOf("charset=");
            if (i >= 0) {
                String name = contentType.substring(i + 8).trim();
                int semi = name.indexOf(';');
                if (semi > 0) name = name.substring(0, semi);
                name = name.replace("\"", "").replace("'", "").trim();
                try {
                    return Charset.forName(name);
                } catch (Exception ignored) {
                }
            }
        }
        // 网页头里的 meta charset
        int n = Math.min(raw.length, 4096);
        String head = new String(raw, 0, n, Charset.forName("ISO-8859-1")).toLowerCase();
        int m = head.indexOf("charset=");
        if (m >= 0) {
            int end = m + 8;
            StringBuilder sb = new StringBuilder();
            while (end < head.length() && sb.length() < 20) {
                char ch = head.charAt(end);
                if (ch == '"' || ch == '\'' || ch == '>' || ch == '/' || ch == ' '
                        || ch == ';') break;
                sb.append(ch);
                end++;
            }
            String name = sb.toString().trim();
            if (name.length() > 1) {
                try {
                    return Charset.forName(name);
                } catch (Exception ignored) {
                }
            }
        }
        // 没有声明时：按 UTF-8 解，坏字符多就换 GBK
        String utf8 = new String(raw, Charset.forName("UTF-8"));
        int bad = 0;
        for (int i = 0; i < utf8.length() && i < 2000; i++) {
            if (utf8.charAt(i) == '\ufffd') bad++;
        }
        if (bad > 3) {
            try {
                return Charset.forName("GBK");
            } catch (Exception ignored) {
            }
        }
        return Charset.forName("UTF-8");
    }

    public static String encode(String value) {
        if (value == null) return "";
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value;
        }
    }

    public static String md5(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 相对地址转绝对地址。 */
    public static String absolute(String base, String rel) {
        if (rel == null) return "";
        String r = rel.trim();
        if (r.isEmpty()) return "";
        if (r.startsWith("http://") || r.startsWith("https://")) return r;
        if (r.startsWith("//")) return "https:" + r;
        try {
            return new URL(new URL(base), r).toString();
        } catch (Exception e) {
            return r;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
