package com.vicsee.fanqiereader;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * legado 规则引擎（安卓版），与 Windows 版 yushang_legado.YushangRuleEngine 对齐：
 *  - searchUrl {{key}}/{{page}}、POST、charset、headers
 *  - 规则前缀 @css: / @json: / @js: / @XPath: / @regex:，无前缀时先 CSS 后正则，
 *    另支持 legado 默认 @ 链（class.xxx@tag.a@text）
 *  - ruleSearch / ruleExplore / ruleBookInfo / ruleToc（nextTocUrl 翻页）
 *    / ruleContent（nextContentUrl 翻页 + replaceRegex）
 *  - JS 书源走 WebView 运行时（search/bookInfo/toc/chapter/getfinds/find）
 */
public class LegadoEngine {

    private static final Set<String> ATTRS = new HashSet<>();
    static {
        ATTRS.add("text");
        ATTRS.add("texts");
        ATTRS.add("all");
        ATTRS.add("alltext");
        ATTRS.add("textnodes");
        ATTRS.add("html");
        ATTRS.add("innerhtml");
        ATTRS.add("outerhtml");
        ATTRS.add("href");
        ATTRS.add("src");
        ATTRS.add("content");
        ATTRS.add("title");
        ATTRS.add("value");
        ATTRS.add("alt");
        ATTRS.add("data-original");
        ATTRS.add("data-src");
    }

    private final Context ctx;
    private final LegadoSource source;

    public LegadoEngine(Context ctx, LegadoSource source) {
        this.ctx = ctx.getApplicationContext();
        this.source = source;
    }

    public LegadoSource source() {
        return source;
    }

    // ------------------------------------------------------------ 抓取

    private String fetch(LegadoHttp.Request req) throws Exception {
        return LegadoHttp.fetch(req.url, source.url, req.headers,
                req.method, req.body, req.charset);
    }

    // ------------------------------------------------------------ 规则求值

    /** 解析规则为字符串列表。multi=true 时合并所有匹配，否则取第一个有结果的。 */
    public List<String> parse(Object rule, String content, String baseUrl,
                              boolean multi, Map<String, String> variables,
                              String defaultAttr) {
        List<String> parts = new ArrayList<>();
        if (rule instanceof JSONArray) {
            JSONArray arr = (JSONArray) rule;
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) parts.add(s);
            }
        } else {
            String s = String.valueOf(rule == null ? "" : rule);
            if (!s.trim().isEmpty()) parts.add(s.trim());
        }

        List<String> candidates = new ArrayList<>();
        List<String> groups = new ArrayList<>();
        for (String part : parts) {
            for (String line : part.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("//")) continue;
                for (String seg : line.split("\\|\\|")) {
                    seg = seg.trim();
                    if (!seg.isEmpty()) candidates.add(seg);
                }
            }
            if (part.contains("##") && !part.trim().startsWith("regex:")) {
                for (String g : part.split("##")) {
                    g = g.trim();
                    if (!g.isEmpty()) groups.add(g);
                }
            }
        }

        List<String> results = new ArrayList<>();
        for (String candidate : candidates) {
            List<String> values = parseSingle(candidate, content, baseUrl,
                    variables, defaultAttr);
            values = trimAll(values);
            if (values.isEmpty()) continue;
            if (multi) results.addAll(values);
            else return values;
        }
        if (multi && results.isEmpty() && !groups.isEmpty()) {
            for (String g : groups) {
                results.addAll(parse(g, content, baseUrl, false, variables,
                        defaultAttr));
            }
        }
        return results;
    }

    public List<String> parse(Object rule, String content, String baseUrl,
                              boolean multi) {
        return parse(rule, content, baseUrl, multi, null, "text");
    }

    private static List<String> trimAll(List<String> values) {
        List<String> out = new ArrayList<>();
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) out.add(v.trim());
        }
        return out;
    }

    private List<String> parseSingle(String rule, String content, String baseUrl,
                                     Map<String, String> variables,
                                     String defaultAttr) {
        rule = rule == null ? "" : rule.trim();
        if (rule.isEmpty()) return new ArrayList<>();
        Map<String, String> vars = variables == null
                ? new HashMap<String, String>() : variables;
        if (!vars.containsKey("result")) vars.put("result", content);
        if (!vars.containsKey("source")) vars.put("source", content);

        // 前缀归一化：@css: / @json: / @js: / javascript: / @XPath: / regexp:
        Matcher prefix = Pattern.compile("^@?([A-Za-z]+)\\s*:").matcher(rule);
        if (prefix.find()) {
            String kind = prefix.group(1).toLowerCase();
            if (kind.equals("css") || kind.equals("json") || kind.equals("js")
                    || kind.equals("javascript") || kind.equals("xpath")
                    || kind.equals("regex") || kind.equals("regexp")) {
                if (rule.startsWith("@")) rule = rule.substring(1);
                if (kind.equals("javascript")) {
                    rule = "js:" + rule.substring("javascript:".length());
                } else if (kind.equals("regexp")) {
                    rule = "regex:" + rule.substring("regexp:".length());
                }
            }
        }

        if (rule.startsWith("{{") && rule.endsWith("}}")) {
            return jsRule(rule.substring(2, rule.length() - 2), content,
                    baseUrl, vars);
        }
        if (rule.startsWith("json:")) {
            String expr = rule.substring(5).trim();
            Object data;
            try {
                data = new org.json.JSONTokener(content).nextValue();
            } catch (Exception e) {
                return new ArrayList<>();
            }
            List<Object> values = LegadoSelector.jsonPath(expr, data);
            List<String> out = new ArrayList<>();
            for (Object v : values) {
                if (v instanceof String) out.add((String) v);
                else if (v == null || v == JSONObject.NULL) continue;
                else out.add(String.valueOf(v));
            }
            return out;
        }
        if (rule.startsWith("xpath:") || rule.startsWith("xpath ")) {
            return xpathRule(rule.replaceFirst("^xpath\\s*:?", "").trim(),
                    content, defaultAttr);
        }
        if (rule.startsWith("css:")) {
            String[] sa = splitAttr(rule.substring(4).trim(), defaultAttr);
            return cssRule(sa[0], content, sa[1]);
        }
        if (rule.startsWith("regex:")) {
            return regexRule(rule.substring(6).trim(), content);
        }
        if (rule.startsWith("js:")) {
            return jsRule(rule.substring(3).trim(), content, baseUrl, vars);
        }

        // 无前缀：legado 默认 @ 链 → CSS → 正则兜底
        if (LegadoSelector.looksLikeChain(rule)) {
            String[] sa = splitAttr(rule, defaultAttr);
            List<String> out = chainRule(sa[0], content, sa[1]);
            if (!out.isEmpty()) return out;
        }
        String[] sa = splitAttr(rule, defaultAttr);
        List<String> values = cssRule(sa[0], content, sa[1]);
        if (!values.isEmpty()) return values;
        return regexRule(rule, content);
    }

    /** 拆出规则尾部的 @attr / .attr。 */
    private static String[] splitAttr(String rule, String defaultAttr) {
        if (rule.contains("@")) {
            int at = rule.lastIndexOf('@');
            String attr = rule.substring(at + 1).trim().toLowerCase();
            if (!rule.substring(0, at).trim().isEmpty() && ATTRS.contains(attr)) {
                return new String[]{rule.substring(0, at).trim(), attr};
            }
        }
        Matcher m = Pattern.compile("(.+)\\.([A-Za-z]+)$").matcher(rule);
        if (m.matches()) {
            String attr = m.group(2).toLowerCase();
            if (ATTRS.contains(attr)) {
                return new String[]{m.group(1), attr};
            }
        }
        return new String[]{rule, defaultAttr};
    }

    private LegadoSelector.Node dom(String content) {
        return LegadoSelector.parse(content);
    }

    private String nodeValue(LegadoSelector.Node node, String attr) {
        if (node == null) return "";
        if (attr.equals("text") || attr.equals("texts") || attr.equals("all")
                || attr.equals("alltext") || attr.equals("textnodes")) {
            return node.textContent();
        }
        if (attr.equals("html") || attr.equals("innerhtml")) {
            return node.innerHtml();
        }
        if (attr.equals("outerhtml")) {
            return node.outerHtml();
        }
        String v = node.attrs.get(attr);
        return v == null ? "" : v;
    }

    private List<String> cssRule(String selector, String content, String attr) {
        List<String> out = new ArrayList<>();
        if (selector == null || selector.trim().isEmpty()) return out;
        List<LegadoSelector.Node> nodes =
                LegadoSelector.select(selector, dom(content));
        for (LegadoSelector.Node n : nodes) out.add(nodeValue(n, attr));
        return out;
    }

    private List<String> chainRule(String rule, String content, String attr) {
        List<String> out = new ArrayList<>();
        List<LegadoSelector.Node> nodes =
                LegadoSelector.selectChain(rule, dom(content));
        for (LegadoSelector.Node n : nodes) out.add(nodeValue(n, attr));
        return out;
    }

    /**
     * 极简 XPath：翻译常见写法 //tag[@k='v']/a/@href、/text()。
     * 复杂表达式返回空（不炸）。
     */
    private List<String> xpathRule(String expr, String content,
                                   String defaultAttr) {
        List<String> out = new ArrayList<>();
        if (!expr.startsWith("//")) return out;
        String attr = defaultAttr;
        String path = expr;
        Matcher tail = Pattern.compile("/@(\\w+)$|/text\\(\\)$").matcher(path);
        if (tail.find()) {
            attr = tail.group(1) == null ? "text" : tail.group(1);
            path = path.substring(0, tail.start());
        }
        StringBuilder css = new StringBuilder();
        Matcher seg = Pattern.compile("//?([a-zA-Z]+|\\*)"
                + "(?:\\[@?([\\w\\-]+)\\s*=\\s*'([^']*)'\\])?").matcher(path);
        String prev = "";
        while (seg.find()) {
            if (!prev.isEmpty()) css.append(" ");
            String tag = seg.group(1);
            String key = seg.group(2);
            String val = seg.group(3);
            if (key != null) {
                if (tag.equals("*")) {
                    css.append("[").append(key).append("=")
                            .append(val).append("]");
                } else {
                    css.append(tag).append("[").append(key).append("=")
                            .append(val).append("]");
                }
            } else {
                css.append(tag);
            }
            prev = seg.group(0);
        }
        if (prev.isEmpty()) return out;
        return cssRule(css.toString(), content, attr);
    }

    private List<String> regexRule(String pattern, String content) {
        List<String> out = new ArrayList<>();
        if (pattern == null || pattern.isEmpty()) return out;
        try {
            Matcher m = Pattern.compile(pattern, Pattern.DOTALL).matcher(content);
            while (m.find()) {
                String v = m.groupCount() > 0 ? m.group(1) : m.group();
                out.add(v == null ? "" : v);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** JS 规则：result 变量为内容，表达式结果作为输出。 */
    private List<String> jsRule(String code, String content, String baseUrl,
                                Map<String, String> vars) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject payload = new JSONObject();
            payload.put("code", code);
            payload.put("result", content == null ? "" : content);
            payload.put("baseUrl", baseUrl == null ? "" : baseUrl);
            JSONObject v = new JSONObject();
            for (Map.Entry<String, String> e : vars.entrySet()) {
                v.put(e.getKey(), e.getValue());
            }
            payload.put("vars", v);
            Object r = LegadoJs.get(ctx).ruleEval(payload.toString());
            if (r instanceof JSONArray) {
                JSONArray arr = (JSONArray) r;
                for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
            } else if (r instanceof String) {
                out.add((String) r);
            } else if (r != null && r != JSONObject.NULL) {
                out.add(String.valueOf(r));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 规则尾部 ##replace：##pattern##replacement。 */
    public static String applyReplace(String text, Object rule) {
        if (text == null || rule == null) return text == null ? "" : text;
        String r = String.valueOf(rule).trim();
        if (r.isEmpty()) return text;
        String[] blocks = r.split("##");
        for (int i = 0; i + 1 < blocks.length; i += 2) {
            try {
                text = text.replaceAll(blocks[i], blocks[i + 1]);
            } catch (Exception ignored) {
            }
        }
        return text;
    }

    // ------------------------------------------------------------ 业务：搜索

    public boolean isJs() {
        return source.isJs();
    }

    /** 搜索。返回带 name/author/intro/kind/lastChapter/bookUrl/tocUrl/coverUrl 的列表。 */
    public List<JSONObject> search(String keyword, int page, int limit)
            throws Exception {
        if (source.isJs()) {
            return LegadoJs.get(ctx).jsSearch(source, keyword, page, limit);
        }
        String searchUrl = source.raw.optString("searchUrl", "").trim();
        if (searchUrl.isEmpty()) return new ArrayList<>();
        LegadoHttp.Request req = LegadoHttp.parseRequest(searchUrl, keyword,
                page, source.url);
        if (req == null || !req.js.isEmpty()) return new ArrayList<>();
        String html = fetch(req);
        Map<String, String> vars = new HashMap<>();
        vars.put("key", keyword);
        vars.put("page", String.valueOf(page));
        List<String> bookList = parse(source.rule("ruleSearch", "bookList"),
                html, req.url, true, vars, "html");
        List<JSONObject> books = new ArrayList<>();
        for (String nodeHtml : bookList) {
            JSONObject info = new JSONObject();
            for (String[] f : new String[][]{
                    {"name", "name"}, {"author", "author"}, {"intro", "intro"},
                    {"kind", "kind"}, {"wordCount", "wordCount"},
                    {"lastChapter", "lastChapter"}}) {
                List<String> v = parse(source.rule("ruleSearch", f[1]),
                        nodeHtml, req.url, false, vars, "text");
                if (!v.isEmpty()) info.put(f[0], v.get(0));
            }
            List<String> bookUrl = parse(source.rule("ruleSearch", "bookUrl"),
                    nodeHtml, req.url, false, vars, "text");
            List<String> tocUrl = parse(source.rule("ruleSearch", "tocUrl"),
                    nodeHtml, req.url, false, vars, "text");
            List<String> cover = parse(source.rule("ruleSearch", "coverUrl"),
                    nodeHtml, req.url, false, vars, "text");
            info.put("bookUrl", LegadoHttp.absUrl(
                    bookUrl.isEmpty() ? "" : bookUrl.get(0), req.url));
            info.put("tocUrl", LegadoHttp.absUrl(
                    tocUrl.isEmpty() ? "" : tocUrl.get(0), req.url));
            info.put("coverUrl", LegadoHttp.absUrl(
                    cover.isEmpty() ? "" : cover.get(0), req.url));
            info.put("source", source.name);
            info.put("sourceUrl", source.url);
            if (info.optString("name", "").isEmpty()
                    || info.optString("bookUrl", "").isEmpty()) continue;
            if (info.has("author")) {
                info.put("author", LegadoHttp.cleanAuthor(info.optString("author")));
            }
            books.add(info);
            if (books.size() >= limit) break;
        }
        return books;
    }

    // ------------------------------------------------------------ 业务：发现

    /** 发现页分类 [{title,url}]；JS 源调 getfinds()。 */
    public List<JSONObject> exploreCategories() {
        List<JSONObject> out = new ArrayList<>();
        if (source.isJs()) {
            try {
                for (JSONObject row : LegadoJs.get(ctx).jsFinds(source)) {
                    String title = row.optString("title", "").trim();
                    String url = row.optString("url", "").trim();
                    if (!title.isEmpty() && !url.isEmpty()) out.add(row);
                }
            } catch (Exception ignored) {
            }
            return out;
        }
        String raw = source.raw.optString("exploreUrl", "").trim();
        if (raw.isEmpty()) return out;
        String text = raw;
        if (raw.startsWith("@js:")) {
            try {
                Object r = LegadoJs.get(ctx).ruleEval(new JSONObject()
                        .put("code", raw.substring(4).trim())
                        .put("result", "")
                        .put("baseUrl", source.url)
                        .put("vars", new JSONObject()).toString());
                if (r instanceof JSONArray && ((JSONArray) r).length() > 0) {
                    text = ((JSONArray) r).optString(0);
                } else if (r instanceof String) {
                    text = (String) r;
                }
            } catch (Exception ignored) {
            }
        }
        text = text.trim();
        // 纯 JSON 数组
        if (text.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(text);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject row = arr.optJSONObject(i);
                    if (row != null && !row.optString("title", "").isEmpty()
                            && !row.optString("url", "").isEmpty()) {
                        out.add(row);
                    }
                }
                if (!out.isEmpty()) return out;
            } catch (Exception ignored) {
            }
        }
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("//")) continue;
            String title;
            String url;
            int sep = line.indexOf("::");
            if (sep > 0) {
                title = line.substring(0, sep).trim();
                url = line.substring(sep + 2).trim();
            } else {
                int sp = line.lastIndexOf(' ');
                if (sp > 0 && (line.substring(sp + 1).startsWith("http")
                        || line.substring(sp + 1).startsWith("/"))) {
                    title = line.substring(0, sp).trim();
                    url = line.substring(sp + 1).trim();
                } else {
                    title = line;
                    url = "";
                }
            }
            if (title.isEmpty() || url.isEmpty()) continue;
            try {
                JSONObject row = new JSONObject();
                row.put("title", title);
                row.put("url", LegadoHttp.renderUrl(url, "", 1, null));
                out.add(row);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 发现页书单，结构与 search 相同。 */
    public List<JSONObject> explore(String catUrl, int page, int limit)
            throws Exception {
        if (source.isJs()) {
            return LegadoJs.get(ctx).jsFind(source, catUrl, page, limit);
        }
        LegadoHttp.Request req = LegadoHttp.parseRequest(catUrl, "", page,
                source.url);
        if (req == null || !req.js.isEmpty()) return new ArrayList<>();
        String html = fetch(req);
        List<String> bookList = parse(source.rule("ruleExplore", "bookList"),
                html, req.url, true, null, "html");
        List<JSONObject> books = new ArrayList<>();
        for (String nodeHtml : bookList) {
            JSONObject info = new JSONObject();
            for (String[] f : new String[][]{
                    {"name", "name"}, {"author", "author"}, {"intro", "intro"},
                    {"kind", "kind"}, {"wordCount", "wordCount"},
                    {"coverUrl", "coverUrl"}, {"lastChapter", "lastChapter"}}) {
                List<String> v = parse(source.rule("ruleExplore", f[1]),
                        nodeHtml, req.url, false, null, "text");
                if (!v.isEmpty()) info.put(f[0], v.get(0));
            }
            List<String> bookUrl = parse(source.rule("ruleExplore", "bookUrl"),
                    nodeHtml, req.url, false, null, "text");
            info.put("bookUrl", LegadoHttp.absUrl(
                    bookUrl.isEmpty() ? "" : bookUrl.get(0), req.url));
            info.put("coverUrl", LegadoHttp.absUrl(
                    info.optString("coverUrl", ""), req.url));
            info.put("source", source.name);
            info.put("sourceUrl", source.url);
            if (info.optString("name", "").isEmpty()
                    || info.optString("bookUrl", "").isEmpty()) continue;
            if (info.has("author")) {
                info.put("author", LegadoHttp.cleanAuthor(info.optString("author")));
            }
            books.add(info);
            if (books.size() >= limit) break;
        }
        return books;
    }

    // ------------------------------------------------------------ 业务：详情 / 目录 / 正文

    /** 详情页补全（封面、简介、目录地址）。 */
    public JSONObject bookInfo(String bookUrl, JSONObject seed) throws Exception {
        if (source.isJs()) {
            JSONObject js = LegadoJs.get(ctx).jsBookInfo(source, bookUrl);
            if (seed != null) {
                for (String k : new String[]{"name", "author", "intro",
                        "kind", "coverUrl", "tocUrl"}) {
                    if (!js.has(k) && seed.has(k)) js.put(k, seed.opt(k));
                }
            }
            js.put("bookUrl", bookUrl);
            js.put("tocUrl", js.optString("tocUrl", bookUrl));
            js.put("coverUrl", LegadoHttp.absUrl(js.optString("coverUrl", ""),
                    bookUrl));
            js.put("source", source.name);
            js.put("sourceUrl", source.url);
            return js;
        }
        String html = fetch(LegadoHttp.parseRequest(bookUrl, "", 1, source.url));
        JSONObject info = seed == null ? new JSONObject() : new JSONObject(seed.toString());
        for (String[] f : new String[][]{
                {"name", "name"}, {"author", "author"}, {"intro", "content"},
                {"coverUrl", "coverUrl"}, {"wordCount", "wordCount"},
                {"lastChapter", "lastChapter"}}) {
            List<String> v = parse(source.rule("ruleBookInfo", f[1]),
                    html, bookUrl, false, null, "text");
            if (!v.isEmpty()) info.put(f[0], v.get(0));
        }
        if (info.has("author")) {
            String cleaned = LegadoHttp.cleanAuthor(info.optString("author"));
            if ((cleaned.isEmpty() || cleaned.equals(source.name))
                    && seed != null && seed.has("author")) {
                cleaned = LegadoHttp.cleanAuthor(seed.optString("author", ""));
            }
            info.put("author", cleaned);
        }
        List<String> toc = parse(source.rule("ruleBookInfo", "tocUrl"),
                html, bookUrl, false, null, "text");
        info.put("bookUrl", bookUrl);
        info.put("tocUrl", LegadoHttp.absUrl(toc.isEmpty() ? "" : toc.get(0),
                bookUrl));
        if (info.optString("tocUrl", "").isEmpty()) info.put("tocUrl", bookUrl);
        info.put("coverUrl", LegadoHttp.absUrl(info.optString("coverUrl", ""),
                bookUrl));
        info.put("source", source.name);
        info.put("sourceUrl", source.url);
        return info;
    }

    /** 目录，ruleToc.nextTocUrl 支持翻页（最多 50 页）。 */
    public List<JSONObject> toc(String tocUrl) throws Exception {
        if (source.isJs()) {
            List<JSONObject> rows = LegadoJs.get(ctx).jsToc(source, tocUrl);
            List<JSONObject> out = new ArrayList<>();
            for (JSONObject row : rows) {
                String url = row.optString("url", row.optString("bookUrl", ""));
                if (url.isEmpty()) continue;
                JSONObject c = new JSONObject();
                c.put("item_id", LegadoHttp.absUrl(url, tocUrl));
                c.put("title", row.optString("title", row.optString("name", "未命名章节")));
                c.put("order", out.size() + 1);
                out.add(c);
            }
            return out;
        }
        String nextRule = source.rule("ruleToc", "nextTocUrl").trim();
        Set<String> seen = new HashSet<>();
        seen.add(tocUrl);
        String current = tocUrl;
        String html = fetch(LegadoHttp.parseRequest(tocUrl, "", 1, source.url));
        List<String[]> pages = new ArrayList<>();
        pages.add(new String[]{tocUrl, html});
        for (int i = 0; i < 50; i++) {
            List<String> values = nextRule.isEmpty()
                    ? new ArrayList<String>() : parse(nextRule, html, current,
                    false, null, "text");
            String next = nextPageUrl(html, current, values);
            if (next.isEmpty() || seen.contains(next)) break;
            seen.add(next);
            html = fetch(LegadoHttp.parseRequest(next, "", 1, current));
            pages.add(new String[]{next, html});
            current = next;
        }
        String listRule = source.rule("ruleToc", "chapterList");
        String nameRule = source.rule("ruleToc", "chapterName");
        String urlRule = source.rule("ruleToc", "chapterUrl");
        List<JSONObject> rows = new ArrayList<>();
        LinkedHashSet<String> dedupe = new LinkedHashSet<>();
        for (String[] page : pages) {
            List<String> nodes = parse(listRule, page[1], page[0], true, null, "html");
            for (String nodeHtml : nodes) {
                List<String> names = parse(nameRule, nodeHtml, page[0],
                        false, null, "text");
                List<String> urls = parse(urlRule, nodeHtml, page[0],
                        false, null, "text");
                if (names.isEmpty() && urls.isEmpty()) continue;
                String item = LegadoHttp.absUrl(urls.isEmpty() ? "" : urls.get(0),
                        page[0]);
                if (item.isEmpty() || !dedupe.add(item)) continue;
                JSONObject c = new JSONObject();
                c.put("item_id", item);
                c.put("title", names.isEmpty() ? "未命名章节" : names.get(0).trim());
                c.put("order", rows.size() + 1);
                rows.add(c);
            }
        }
        return rows;
    }

    /** 下一页地址；规则取不到时兜底找「下一页」链接（限定同一目录前缀内）。 */
    private String nextPageUrl(String pageHtml, String current,
                               List<String> values) {
        String url = values != null && !values.isEmpty()
                ? values.get(0).trim() : "";
        if (url.isEmpty()) {
            Matcher m = Pattern.compile(
                    "<a[^>]+href=\"([^\"]+)\"[^>]*>[^<]*下一页").matcher(pageHtml);
            if (!m.find()) return "";
            url = m.group(1);
        }
        url = LegadoHttp.absUrl(url, current);
        if (url.isEmpty() || url.equals(current)) return "";
        String curDir = current.replaceAll("/[^/]*(\\?.*)?(#.*)?$", "/");
        String nextPath = url;
        int q = nextPath.indexOf('?');
        if (q > 0) nextPath = nextPath.substring(0, q);
        if (!nextPath.startsWith(curDir) && !nextPath.startsWith(current)) {
            return "";
        }
        return url;
    }

    /** 章节正文，nextContentUrl 支持翻页（最多 80 页）。 */
    public String chapterText(String chapterUrl) throws Exception {
        if (source.isJs()) {
            String text = LegadoJs.get(ctx).jsChapter(source, chapterUrl);
            return LegadoHttp.htmlToText(applyReplace(text,
                    source.rule("ruleContent", "replaceRegex")));
        }
        String contentRule = source.rule("ruleContent", "content");
        String nextRule = source.rule("ruleContent", "nextContentUrl").trim();
        StringBuilder raw = new StringBuilder();
        Set<String> seen = new HashSet<>();
        seen.add(chapterUrl);
        String current = chapterUrl;
        String html = fetch(LegadoHttp.parseRequest(chapterUrl, "", 1, source.url));
        for (int i = 0; i < 80; i++) {
            List<String> parts = parse(contentRule, html, current, true, null, "text");
            for (String p : parts) raw.append(p);
            if (nextRule.isEmpty()) break;
            List<String> values = parse(nextRule, html, current, false, null, "text");
            String next = nextPageUrl(html, current, values);
            if (next.isEmpty() || seen.contains(next)) break;
            seen.add(next);
            html = fetch(LegadoHttp.parseRequest(next, "", 1, current));
            current = next;
        }
        String text = applyReplace(raw.toString(),
                source.rule("ruleContent", "replaceRegex"));
        return LegadoHttp.htmlToText(text);
    }
}
