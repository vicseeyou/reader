package com.vicsee.fanqiereader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 书源 HTTP 层：GET/POST、编码声明、自定义请求头、绝对地址、HTML 转文本。
 * 与 Windows 版 yushang_legado.YushangRuleEngine.fetch 行为对齐。
 */
public class LegadoHttp {

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** 绝对地址：http(s) 原样，// 开头补协议，其余按 base 拼。 */
    public static String absUrl(String raw, String base) {
        raw = raw == null ? "" : raw.trim();
        if (raw.isEmpty()) return "";
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw;
        if (raw.startsWith("//") && base != null && !base.isEmpty()) {
            int p = base.indexOf("://");
            return (p > 0 ? base.substring(0, p) : "https") + ":" + raw;
        }
        if (base == null || base.isEmpty()) return raw;
        try {
            URL u = new URL(new URL(base), raw);
            return u.toString();
        } catch (Exception e) {
            return raw;
        }
    }

    /** 去掉「作者：」前缀。 */
    public static String cleanAuthor(String text) {
        if (text == null) return "";
        return text.replaceFirst("^\\s*作\\s*者\\s*[:：]\\s*", "").trim();
    }

    /** 展开 legado 的 {{key}} / {{page}} 及其它 {{name}} 占位符。 */
    public static String renderUrl(String template, String key, int page,
                                   Map<String, String> extra) {
        String result = template == null ? "" : template;
        try {
            result = result.replace("{{key}}",
                    key == null ? "" : URLEncoder.encode(key, "UTF-8"));
        } catch (Exception e) {
            result = result.replace("{{key}}", key == null ? "" : key);
        }
        result = result.replace("{{page}}", String.valueOf(page));
        if (result.contains("{{")) {
            Matcher m = Pattern.compile("\\{\\{([^{}]+)\\}\\}").matcher(result);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String name = m.group(1).trim();
                String v = extra == null ? "" : extra.get(name);
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        v == null ? "" : v));
            }
            m.appendTail(sb);
            result = sb.toString();
        }
        // legado 常见写法：url,{{page}} 表示第 1 页不带分页段
        if (page <= 1) {
            result = result.replaceAll(",[01](?=[?&#/]|$)", "");
        }
        return result;
    }

    /** 请求描述（searchUrl / 发现页分类地址）。 */
    public static class Request {
        public String url = "";
        public String method = "GET";
        public String body = "";
        public Map<String, String> headers = new HashMap<>();
        public String charset = "";
        public String js = "";   // @js: 开头的请求，交给 JS 运行时
    }

    /**
     * 解析请求描述，支持：
     *  1. 纯 URL（GET）
     *  2. url,{json} 后缀配置（method / body / headers / charset）
     *  3. POST 前缀写法；body 里同样展开 {{key}} / {{page}}
     */
    public static Request parseRequest(String spec, String key, int page,
                                       String base) {
        spec = spec == null ? "" : spec.trim();
        if (spec.isEmpty()) return null;
        Request r = new Request();
        if (spec.startsWith("@js:")) {
            r.js = spec.substring(4).trim();
            return r;
        }
        String urlPart = spec;
        JSONObject config = null;
        int brace = spec.indexOf(",{");
        if (brace > 0 && spec.trim().endsWith("}")) {
            urlPart = spec.substring(0, brace).trim();
            try {
                config = new JSONObject(LegadoSource.extractJson(
                        spec.substring(brace + 1).trim()));
            } catch (Exception e) {
                config = null;
            }
        }
        Map<String, String> extra = new HashMap<>();
        if (config != null) {
            r.method = config.optString("method", "").toUpperCase();
            String body = config.optString("body", "");
            JSONObject bodyObj = config.optJSONObject("body");
            if (bodyObj != null) {
                StringBuilder sb = new StringBuilder();
                java.util.Iterator<String> it = bodyObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (sb.length() > 0) sb.append("&");
                    try {
                        sb.append(URLEncoder.encode(k, "UTF-8")).append("=")
                                .append(URLEncoder.encode(
                                        bodyObj.optString(k, ""), "UTF-8"));
                    } catch (Exception e) {
                        sb.append(k).append("=").append(bodyObj.optString(k, ""));
                    }
                }
                body = sb.toString();
            }
            body = renderUrl(body, key, page, extra);
            r.body = body == null ? "" : body;
            JSONObject hs = config.optJSONObject("headers");
            if (hs != null) {
                java.util.Iterator<String> it = hs.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = hs.optString(k, "");
                    if (!v.isEmpty()) r.headers.put(k, v);
                }
            }
            r.charset = config.optString("charset", "").trim();
        }
        if (urlPart.toUpperCase().startsWith("POST ")) {
            r.method = "POST";
            urlPart = urlPart.substring(5).trim();
        }
        if (!r.body.isEmpty() && "GET".equals(r.method)) r.method = "POST";
        r.url = absUrl(renderUrl(urlPart, key, page, extra), base);
        return r.url.isEmpty() && r.js.isEmpty() ? null : r;
    }

    /** 抓取文本。失败重试 2 次，间隔递增。 */
    public static String fetch(String url, String referer,
                               Map<String, String> extraHeaders,
                               String method, String body, String charset)
            throws IOException {
        if (url == null || url.isEmpty()) {
            throw new IOException("规则没有给出 URL");
        }
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return fetchOnce(url, referer, extraHeaders, method, body, charset);
            } catch (IOException e) {
                last = e;
                if (attempt < 2) {
                    try {
                        Thread.sleep(600L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw last == null ? new IOException("请求失败") : last;
    }

    private static String fetchOnce(String url, String referer,
                                    Map<String, String> extraHeaders,
                                    String method, String body, String charset)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        if (referer != null && !referer.isEmpty()) {
            c.setRequestProperty("Referer", referer);
        }
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        boolean post = "POST".equalsIgnoreCase(method);
        if (post) {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            boolean hasType = false;
            if (extraHeaders != null) {
                for (String k : extraHeaders.keySet()) {
                    if ("content-type".equalsIgnoreCase(k)) hasType = true;
                }
            }
            if (!hasType) {
                c.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded;charset=UTF-8");
            }
            if (body != null && !body.isEmpty()) {
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(data.length);
                OutputStream out = c.getOutputStream();
                out.write(data);
                out.flush();
                out.close();
            }
        }
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] raw = readAll(in);
            String encoding = charset == null || charset.isEmpty()
                    ? encodingOf(c) : charset;
            try {
                return new String(raw, encoding);
            } catch (Exception e) {
                return new String(raw, StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    private static String encodingOf(HttpURLConnection c) {
        String ct = c.getContentType();
        if (ct != null) {
            Matcher m = Pattern.compile("charset=([\\w\\-]+)",
                    Pattern.CASE_INSENSITIVE).matcher(ct);
            if (m.find()) return m.group(1);
        }
        return "UTF-8";
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        in.close();
        return buf.toByteArray();
    }

    /** 下载二进制（封面）。 */
    public static byte[] download(String url, String referer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        if (referer != null && !referer.isEmpty()) {
            c.setRequestProperty("Referer", referer);
        }
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    /** HTML 转纯文本：去 script/style、块级标签换行、实体反转义。 */
    public static String htmlToText(String markup) {
        if (markup == null) return "";
        String s = markup
                .replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
                .replaceAll("(?i)<\\s*(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", "\n")
                .replaceAll("<[^>]+>", "");
        s = s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&mdash;", "—")
                .replace("&hellip;", "…")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
                .replace("&middot;", "·");
        // 数字实体手动展开
        Matcher m = Pattern.compile("&#(\\d+);").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rep;
            try {
                int cp = Integer.parseInt(m.group(1));
                rep = new String(Character.toChars(cp));
            } catch (Exception e) {
                rep = "";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        s = sb.toString();
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                .replaceAll(" ?\n ?", "\n")
                .replaceAll("\n{3,}", "\n\n");
        return s.trim();
    }
}
