package com.vicsee.fanqiereader;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 七猫原生书源：不跑 JS，用 Java 复刻它 html 里的 MD5 签名和 AES-CBC 解密。
 * 签名 / AES key / 请求头都从书源 JSON 读取，不写死。
 */
public class QimaoSource extends BookSource {

    private static final Pattern P_SIGN = Pattern.compile("sign_key\\s*=\\s*'([^']+)'");
    private static final Pattern P_AES = Pattern.compile("Utf8\\.parse\\(\\s*\"([^\"]+)\"\\s*\\)");
    private static final Pattern P_BASE = Pattern.compile("baseurl\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern P_HEADER_ITEM = Pattern.compile(
            "['\"]([a-zA-Z0-9-]+)['\"]\\s*:\\s*['\"]([^'\"]*)['\"]");

    public QimaoSource(JSONObject source, boolean builtin, boolean enabled) {
        JSONObject config = source.optJSONObject("config");
        if (config == null) config = source;
        this.config = config;
        this.builtin = builtin;
        this.enabled = enabled;
        this.type = "qimao";
        this.name = config.optString("bookSourceName",
                source.optString("name", "七猫"));
        String storedId = source.optString("id", "");
        this.id = storedId.isEmpty() ? "qimao" : storedId;
    }

    // ------------------------------------------------------------ 类型识别 / 转换

    /** 把用户导入的 Legado 版七猫 HTML 源转成本类的配置。 */
    public static JSONObject fromLegado(JSONObject raw) throws Exception {
        String html = raw.optString("html", "");
        if (html.isEmpty()) throw new Exception("缺少七猫脚本");
        Matcher ms = P_SIGN.matcher(html);
        Matcher ma = P_AES.matcher(html);
        Matcher mb = P_BASE.matcher(html);
        if (!ms.find()) throw new Exception("没找到七猫 sign_key");
        JSONObject config = new JSONObject();
        config.put("bookSourceName", raw.optString("bookSourceName", "七猫"));
        config.put("signKey", ms.group(1));
        if (ma.find()) config.put("aesKey", ma.group(1));
        String baseUrl = mb.find() ? mb.group(1) : "https://api-bc.wtzw.com";
        config.put("baseUrl", baseUrl);
        config.put("tocBaseUrl", "https://api-ks.wtzw.com");
        config.put("imei", "2937357107");

        JSONObject headers = new JSONObject();
        int hi = html.indexOf("const headers");
        if (hi < 0) hi = html.indexOf("var headers");
        if (hi >= 0) {
            int end = html.indexOf('}', hi);
            if (end > hi) {
                Matcher hm = P_HEADER_ITEM.matcher(html.substring(hi, end + 1));
                while (hm.find()) headers.put(hm.group(1), hm.group(2));
            }
        }
        if (headers.length() == 0) {
            headers.put("app-version", "77800");
            headers.put("platform", "android");
            headers.put("reg", "0");
            headers.put("AUTHORIZATION", "");
            headers.put("application-id", "com.****.reader");
            headers.put("net-env", "1");
            headers.put("channel", "unknown");
            headers.put("qm-params", "");
        }
        config.put("headers", headers);
        config.put("genres", parseFinds(html));
        if (config.optJSONArray("genres") == null || config.optJSONArray("genres").length() == 0) {
            config.put("genres", defaultGenres());
        }
        config.put("type", "qimao");
        return config;
    }

    private static JSONArray parseFinds(String html) {
        JSONArray out = new JSONArray();
        int i = html.indexOf("var finds=");
        if (i < 0) i = html.indexOf("var finds =");
        if (i < 0) return out;
        int start = html.indexOf('[', i);
        int end = html.indexOf("];", start);
        if (start < 0 || end < 0) return out;
        try {
            JSONArray arr = new JSONArray(html.substring(start, end + 1));
            List<String> seen = new ArrayList<>();
            for (int k = 0; k < arr.length() && out.length() < 24; k++) {
                JSONObject o = arr.optJSONObject(k);
                if (o == null) continue;
                String title = o.optString("title", "").trim();
                String url = o.optString("url", "").trim();
                if (title.isEmpty() || url.isEmpty() || seen.contains(title)) continue;
                Matcher cat = Pattern.compile("category_id=(\\d+)").matcher(url);
                Matcher tag = Pattern.compile("tag_id=(\\d+)").matcher(url);
                Matcher g = Pattern.compile("gender=(\\d+)").matcher(url);
                Matcher nc = Pattern.compile("need_category=(\\d+)").matcher(url);
                Matcher nf = Pattern.compile("need_filters=(\\d+)").matcher(url);
                JSONObject genre = new JSONObject();
                genre.put("title", title);
                genre.put("gender", g.find() ? g.group(1) : "2");
                genre.put("needFilters", nf.find() ? nf.group(1) : "1");
                if (cat.find()) {
                    genre.put("kind", "category");
                    genre.put("categoryId", cat.group(1));
                    genre.put("needCategory", nc.find() ? nc.group(1) : "1");
                } else if (tag.find()) {
                    genre.put("kind", "tag");
                    genre.put("tagId", tag.group(1));
                } else {
                    continue;
                }
                seen.add(title);
                out.put(genre);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static JSONArray defaultGenres() {
        String[][] data = {
                {"都市人生", "203", "2", "1"}, {"异术超能", "219", "2", "1"},
                {"玄幻奇幻", "202", "2", "1"}, {"武侠仙侠", "205", "2", "1"},
                {"奇闻异事", "204", "2", "1"}, {"历史", "56", "2", "1"},
                {"游戏", "75", "2", "1"}, {"科幻", "64", "2", "1"},
                {"二次元", "207", "2", "1"}, {"体育", "206", "2", "1"},
                {"现代言情", "1", "2", "1"}, {"总裁豪门", "8", "2", "0"},
                {"古代言情", "2", "2", "1"}, {"种田经商", "16", "2", "0"},
                {"宫闱宅斗", "209", "2", "0"}, {"幻想言情", "4", "2", "1"}
        };
        JSONArray arr = new JSONArray();
        for (String[] d : data) {
            try {
                JSONObject o = new JSONObject();
                o.put("title", d[0]);
                o.put("kind", "category");
                o.put("categoryId", d[1]);
                o.put("gender", d[2]);
                o.put("needCategory", d[3]);
                o.put("needFilters", "1");
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    public boolean supported() {
        return !config.optString("signKey", "").isEmpty();
    }

    // ------------------------------------------------------------ 发现 / 搜索

    @Override
    public List<String> genres() {
        List<String> out = new ArrayList<>();
        JSONArray arr = config.optJSONArray("genres");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String t = o.optString("title", "").trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    private JSONObject genreOf(String name) {
        JSONArray arr = config.optJSONArray("genres");
        if (arr == null) return null;
        JSONObject first = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (first == null) first = o;
            if (name != null && name.equals(o.optString("title"))) return o;
        }
        return first;
    }

    @Override
    public List<Api.BookInfo> recommend(String genre, int page) throws Exception {
        JSONObject g = genreOf(genre);
        if (g == null) return new ArrayList<>();
        Map<String, String> params = new LinkedHashMap<>();
        String url;
        if ("tag".equals(g.optString("kind"))) {
            params.put("gender", g.optString("gender", "2"));
            params.put("need_filters", g.optString("needFilters", "1"));
            params.put("page", String.valueOf(Math.max(1, page)));
            params.put("tag_id", g.optString("tagId"));
            url = base() + "/api/v4/tag/index";
        } else {
            params.put("gender", g.optString("gender", "2"));
            params.put("category_id", g.optString("categoryId"));
            params.put("need_filters", g.optString("needFilters", "1"));
            params.put("page", String.valueOf(Math.max(1, page)));
            params.put("need_category", g.optString("needCategory", "1"));
            url = base() + "/api/v4/category/get-list";
        }
        return parseBooks(api(url, params), g.optString("title"));
    }

    @Override
    public List<Api.BookInfo> search(String keyword, int page) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("gender", "3");
        params.put("imei_ip", config.optString("imei", "2937357107"));
        params.put("page", String.valueOf(Math.max(1, page)));
        params.put("wd", keyword);
        return parseBooks(api(base() + "/api/v5/search/words", params), "搜索");
    }

    private List<Api.BookInfo> parseBooks(String json, String reason) throws Exception {
        List<Api.BookInfo> out = new ArrayList<>();
        JSONObject root = new JSONObject(json);
        if (root.optInt("code", 0) != 0) {
            throw new Exception(root.optString("message", "接口返回错误"));
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) return out;
        JSONArray books = data.optJSONArray("books");
        if (books == null) return out;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null) continue;
            String bookUrl = b.optString("id", "");
            if (bookUrl.isEmpty()) continue;
            String name = b.optString("original_title", "").trim();
            if (name.isEmpty()) name = HtmlDoc.stripTags(b.optString("title", ""));
            if (name.isEmpty()) continue;
            String author = b.optString("original_author", "").trim();
            if (author.isEmpty()) author = b.optString("author", "");
            Api.BookInfo info = hit(name, author, bookUrl);
            info.abstractText = HtmlDoc.stripTags(b.optString("intro", ""));
            info.coverUrl = Http.absolute("https://api-bc.wtzw.com/",
                    b.optString("image_link", ""));
            info.wordNumber = parseLong(b.optString("words_num"));
            String ptags = b.optString("ptags", "");
            info.tags.addAll(splitTags(ptags));
            info.category = info.tags.isEmpty() ? "" : info.tags.get(0);
            if (b.optString("category1_name", "").length() > 0) {
                info.category = b.optString("category1_name");
            }
            info.creationStatus = "1";
            String over = b.optString("is_over", "");
            String ctype = b.optString("category_type", "");
            info.gender = "boy".equals(ctype) ? "1" : "girl".equals(ctype) ? "0" : "";
            if ("1".equals(over) || "true".equalsIgnoreCase(over)) info.creationStatus = "0";
            String last = b.optString("latest_chapter_title", "");
            if (!last.isEmpty()) info.lastChapter = last;
            info.reason = reason == null ? "" : reason;
            out.add(info);
        }
        return out;
    }

    // ------------------------------------------------------------ 目录 / 正文

    @Override
    public List<TocItem> toc(String bookUrl) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", bookUrl);
        JSONObject root = new JSONObject(api(tocBase() + "/api/v1/chapter/chapter-list", params));
        if (root.optInt("code", 0) != 0) {
            throw new Exception(root.optString("message", "目录接口返回错误"));
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) throw new Exception("这本书没有目录");
        JSONArray list = data.optJSONArray("chapter_lists");
        if (list == null) list = data.optJSONArray("chapter_list");
        List<TocItem> out = new ArrayList<>();
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if (c == null) continue;
            String cid = c.optString("id", "");
            if (cid.isEmpty()) continue;
            String title = c.optString("title", "").trim();
            if (title.isEmpty()) title = "第 " + (i + 1) + " 章";
            out.add(new TocItem(title, bookUrl + "|" + cid));
        }
        return out;
    }

    @Override
    public String content(String chapterRef) throws Exception {
        int bar = chapterRef == null ? -1 : chapterRef.indexOf('|');
        if (bar <= 0) throw new Exception("章节地址不对");
        String bookId = chapterRef.substring(0, bar);
        String chapterId = chapterRef.substring(bar + 1);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("id", bookId);
        params.put("chapterId", chapterId);
        JSONObject root = new JSONObject(api(tocBase() + "/api/v1/chapter/content", params));
        if (root.optInt("code", 0) != 0) {
            throw new Exception(root.optString("message", "正文接口返回错误"));
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) throw new Exception("没有正文");
        String cipherText = data.optString("content", "");
        if (cipherText.isEmpty()) throw new Exception("这一章暂时取不到正文");
        String text = decrypt(cipherText);
        if (text.contains("<")) text = HtmlText.toText(text);
        return text.trim();
    }

    /** 少数古籍 / 出版书一章就是一整本 EPUB（zip），解出里面的 HTML 再转文字。 */
    private static String epubText(byte[] zip) throws Exception {
        // 这些 epub 的条目带 data descriptor，ZipInputStream 读第一项就会吃掉整段数据，
        // 所以先落盘，再用 ZipFile 按中央目录读。
        java.io.File tmp = java.io.File.createTempFile("qimao", ".epub");
        StringBuilder out = new StringBuilder();
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp);
            fo.write(zip);
            fo.close();
            java.util.zip.ZipFile zf = new java.util.zip.ZipFile(tmp);
            try {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                byte[] buf = new byte[8192];
                while (en.hasMoreElements()) {
                    java.util.zip.ZipEntry entry = en.nextElement();
                    String name = entry.getName().toLowerCase();
                    if (!(name.endsWith(".html") || name.endsWith(".xhtml")
                            || name.endsWith(".htm"))) {
                        continue;
                    }
                    java.io.InputStream in = zf.getInputStream(entry);
                    java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(buf)) > 0) body.write(buf, 0, n);
                    in.close();
                    String html = new String(body.toByteArray(), StandardCharsets.UTF_8);
                    String low = html.toLowerCase(java.util.Locale.ROOT);
                    int bStart = low.indexOf("<body");
                    if (bStart >= 0) html = html.substring(bStart);
                    int bEnd = html.toLowerCase(java.util.Locale.ROOT).lastIndexOf("</body");
                    if (bEnd > 0) html = html.substring(0, bEnd);
                    String part = HtmlText.toText(html).trim();
                    // EPUB 正文里常有 <h3>卷上</h3> 这类标题，和阅读页标题重复，去掉
                    java.util.regex.Matcher hm = java.util.regex.Pattern
                            .compile("(?is)<h[1-3][^>]*>(.*?)</h[1-3]>").matcher(html);
                    if (hm.find()) {
                        String h = HtmlDoc.stripTags(hm.group(1)).trim();
                        if (!h.isEmpty() && part.startsWith(h)) {
                            part = part.substring(h.length()).trim();
                        }
                    }
                    if (part.isEmpty()) continue;
                    if (out.length() > 0) out.append('\n');
                    out.append(part);
                    if (out.length() > 200000) break;
                }
            } finally {
                zf.close();
            }
        } finally {
            tmp.delete();
        }
        return out.toString();
    }

    private static boolean isZip(byte[] raw) {
        return raw != null && raw.length > 4
                && raw[0] == 'P' && raw[1] == 'K' && raw[2] == 3 && raw[3] == 4;
    }

    private String decrypt(String content) throws Exception {
        String key = config.optString("aesKey", "242ccb8230d709e1");
        byte[] raw;
        try {
            raw = Base64.decode(content, Base64.DEFAULT);
        } catch (Exception e) {
            return content;
        }
        if (raw.length <= 32 || key.isEmpty()) return content;
        try {
            byte[] iv = Arrays.copyOfRange(raw, 0, 16);
            byte[] body = Arrays.copyOfRange(raw, 16, raw.length);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES"),
                    new IvParameterSpec(iv));
            byte[] plain = cipher.doFinal(body);
            if (isZip(plain)) return epubText(plain);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 有些章节本身就是明文，或者直接是 EPUB
            if (isZip(raw)) return epubText(raw);
            String plain = new String(raw, StandardCharsets.UTF_8);
            if (plain.matches("(?s).*[\\u4e00-\\u9fa5].*")) return plain;
            throw new Exception("这一章需要会员或暂时取不到正文");
        }
    }

    // ------------------------------------------------------------ 签名请求

    private String base() {
        String b = config.optString("baseUrl", "https://api-bc.wtzw.com").trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    private String tocBase() {
        String b = config.optString("tocBaseUrl", "https://api-ks.wtzw.com").trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    private String signKey() {
        return config.optString("signKey", "");
    }

    private String api(String url, Map<String, String> params) throws Exception {
        String key = signKey();
        if (key.isEmpty()) throw new Exception("书源缺少 sign_key");
        params.put("sign", sign(params, key));

        Map<String, String> headers = new LinkedHashMap<>();
        JSONObject configured = config.optJSONObject("headers");
        if (configured != null) {
            List<String> keys = new ArrayList<>();
            for (java.util.Iterator<String> it = configured.keys(); it.hasNext(); ) {
                keys.add(it.next());
            }
            Collections.sort(keys);
            for (String k : keys) headers.put(k, configured.optString(k, ""));
        }
        headers.put("sign", sign(headers, key));

        StringBuilder q = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (q.length() > 0) q.append('&');
            q.append(Http.encode(e.getKey())).append('=').append(Http.encode(e.getValue()));
        }
        return Http.get(url + "?" + q, headers);
    }

    private static String sign(Map<String, String> map, String key) throws Exception {
        List<String> keys = new ArrayList<>(map.keySet());
        Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            sb.append(k).append('=').append(map.get(k));
        }
        sb.append(key);
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : d) hex.append(String.format("%02x", b & 0xff));
        return hex.toString();
    }

    private static long parseLong(String value) {
        if (value == null) return 0;
        String num = value.replaceAll("[^0-9]", "");
        if (num.isEmpty()) return 0;
        try {
            return Long.parseLong(num);
        } catch (Exception e) {
            return 0;
        }
    }
}
