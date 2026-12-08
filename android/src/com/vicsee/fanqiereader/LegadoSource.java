package com.vicsee.fanqiereader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 走 Legado（阅读）书源格式里的 CSS 规则。
 * 支持：搜索、发现分类、目录（含目录分页）、正文（含本章分页）。
 */
public class LegadoSource extends BookSource {

    private static final class Genre {
        final String title;
        final String url;

        Genre(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    private List<Genre> exploreCache;

    public LegadoSource(JSONObject source, boolean builtin, boolean enabled) {
        JSONObject config = source.optJSONObject("config");
        if (config == null) config = source;
        this.config = config;
        this.builtin = builtin;
        this.enabled = enabled;
        this.type = "legado";
        this.name = config.optString("bookSourceName",
                source.optString("name", "自定义书源"));
        String url = config.optString("bookSourceUrl", source.optString("bookSourceUrl", ""));
        String storedId = source.optString("id", "");
        if (!storedId.isEmpty()) {
            this.id = storedId;
        } else {
            this.id = "legado_" + Http.md5(url + "|" + this.name).substring(0, 10);
        }
    }

    private String base() {
        String b = config.optString("bookSourceUrl", "").trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        String ua = config.optString("httpUserAgent", "").trim();
        if (!ua.isEmpty()) h.put("User-Agent", ua);
        String b = base();
        if (!b.isEmpty()) h.put("Referer", b + "/");
        return h;
    }

    private String get(String url) throws Exception {
        return Http.get(url, headers());
    }

    // ------------------------------------------------------------ 发现 / 搜索

    @Override
    public List<String> genres() {
        loadExplore();
        List<String> out = new ArrayList<>();
        for (Genre g : exploreCache) {
            if (!out.contains(g.title)) out.add(g.title);
        }
        return out;
    }

    private void loadExplore() {
        if (exploreCache != null) return;
        exploreCache = new ArrayList<>();
        String ex = config.optString("exploreUrl", "").trim();
        if (ex.isEmpty()) return;
        JSONArray arr = null;
        if (ex.startsWith("@js:") || ex.contains("JSON.stringify")) {
            int start = ex.indexOf('[');
            int end = ex.lastIndexOf(']');
            if (start >= 0 && end > start) {
                try {
                    arr = new JSONArray(ex.substring(start, end + 1));
                } catch (Exception ignored) {
                }
            }
        } else if (ex.startsWith("[")) {
            try {
                arr = new JSONArray(ex);
            } catch (Exception ignored) {
            }
        }
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String title = o.optString("title", "").trim();
                String url = o.optString("url", "").trim();
                if (title.isEmpty() || url.isEmpty()) continue;
                exploreCache.add(new Genre(title, url));
            }
        }
        // 分类太多时只留排行榜，避免顶部 chips 太长
        List<Genre> rank = new ArrayList<>();
        for (Genre g : exploreCache) {
            if (g.title.endsWith("排行榜")) rank.add(g);
        }
        if (rank.size() >= 5) exploreCache = rank;
        if (exploreCache.isEmpty()) {
            // 没有发现规则时，至少给一个搜索入口
            exploreCache.add(new Genre("搜索", ""));
        }
    }

    private Genre genreOf(String name) {
        loadExplore();
        for (Genre g : exploreCache) {
            if (g.title.equals(name)) return g;
        }
        return exploreCache.isEmpty() ? null : exploreCache.get(0);
    }

    @Override
    public List<Api.BookInfo> recommend(String genre, int page) throws Exception {
        Genre g = genreOf(genre);
        if (g == null || g.url.isEmpty()) return new ArrayList<>();
        String url = g.url.replace("{{page}}", String.valueOf(Math.max(1, page)))
                .replace("{{key}}", "");
        url = Http.absolute(base() + "/", url);
        return parseList(get(url), g.title);
    }

    @Override
    public List<Api.BookInfo> search(String keyword, int page) throws Exception {
        String tpl = config.optString("searchUrl", "").trim();
        if (tpl.isEmpty()) throw new Exception("这个书源没有搜索规则");
        String url = tpl.replace("{{key}}", Http.encode(keyword))
                .replace("{{page}}", String.valueOf(Math.max(1, page)));
        url = Http.absolute(base() + "/", url);
        return parseList(get(url), "搜索");
    }

    private List<Api.BookInfo> parseList(String html, String reason) {
        List<Api.BookInfo> out = new ArrayList<>();
        if (html == null || html.isEmpty()) return out;
        HtmlDoc.Node doc = HtmlDoc.parse(html);
        JSONObject rule = config.optJSONObject("ruleSearch");
        if (rule == null) rule = config.optJSONObject("ruleExplore");
        if (rule == null) return out;
        String listSel = selectorOf(rule.optString("bookList", ""));
        if (listSel.isEmpty()) return out;
        List<HtmlDoc.Node> items = HtmlDoc.select(doc, listSel);
        Set<String> seen = new HashSet<>();
        for (HtmlDoc.Node item : items) {
            String name = valueFrom(item, rule.optString("name", ""));
            String bookUrl = valueFrom(item, rule.optString("bookUrl", ""));
            if (name.isEmpty() || bookUrl.isEmpty()) continue;
            bookUrl = Http.absolute(base() + "/", bookUrl);
            if (!seen.add(bookUrl)) continue;

            String author = valueFrom(item, rule.optString("author", ""));
            author = author.replaceFirst("^作者[:：\\s]*", "").trim();
            String kind = valueFrom(item, rule.optString("kind", "")).trim();
            String intro = valueFrom(item, rule.optString("intro", "")).trim();
            String cover = valueFrom(item, rule.optString("coverUrl", ""));
            String wordText = valueFrom(item, rule.optString("wordCount", "")).trim();

            Api.BookInfo b = hit(name, author, bookUrl);
            b.category = firstCategory(kind);
            for (String t : splitTags(kind)) {
                if (t.equals("连载中") || t.equals("已完结") || t.equals("完结")) continue;
                if (!b.tags.contains(t)) b.tags.add(t);
            }
            b.abstractText = intro;
            b.coverUrl = cover.isEmpty() ? "" : Http.absolute(base() + "/", cover);
            b.wordNumber = parseWordNumber(wordText);
            b.creationStatus = kind.contains("完结") ? "0" : "1";
            b.reason = reason;
            out.add(b);
        }
        return out;
    }

    private static String firstCategory(String kind) {
        for (String t : splitTags(kind)) {
            if (t.contains("连载") || t.contains("完结")) continue;
            return t;
        }
        return "";
    }

    private static long parseWordNumber(String text) {
        if (text == null || text.isEmpty()) return 0;
        String num = text.replaceAll("[^0-9.]", "");
        if (num.isEmpty()) return 0;
        try {
            double v = Double.parseDouble(num);
            if (text.contains("万")) v *= 10000;
            return (long) v;
        } catch (Exception e) {
            return 0;
        }
    }

    // ------------------------------------------------------------ 目录

    @Override
    public List<TocItem> toc(String bookUrl) throws Exception {
        JSONObject rule = config.optJSONObject("ruleToc");
        List<TocItem> out = new ArrayList<>();
        if (rule == null) return out;
        String listSel = selectorOf(rule.optString("chapterList", ""));
        if (listSel.isEmpty()) return out;
        String nameRule = rule.optString("chapterName", "");
        String urlRule = rule.optString("chapterUrl", "");

        String pageUrl = bookUrl;
        Set<String> visited = new HashSet<>();
        Set<String> seenChapters = new HashSet<>();
        for (int depth = 0; depth < 60; depth++) {
            if (pageUrl == null || pageUrl.isEmpty()) break;
            String cleanPage = stripFragment(pageUrl);
            if (!visited.add(cleanPage)) break;
            String html = get(cleanPage);
            HtmlDoc.Node doc = HtmlDoc.parse(html);
            List<HtmlDoc.Node> items = HtmlDoc.select(doc, listSel);
            int before = out.size();
            for (HtmlDoc.Node item : items) {
                String title = valueFrom(item, nameRule).trim();
                String href = valueFrom(item, urlRule).trim();
                if (href.isEmpty() || href.startsWith("javascript:")
                        || href.startsWith("#")) continue;
                String abs = Http.absolute(bookUrl, href);
                if (title.isEmpty()) title = "第 " + (out.size() + 1) + " 章";
                if (seenChapters.add(abs)) out.add(new TocItem(title, abs));
            }
            String next = nextTocPage(doc, cleanPage);
            if (next == null) break;
            // 翻页后没新增章节，说明页脚「下一页」不是目录分页
            if (depth > 0 && out.size() == before) break;
            pageUrl = next;
        }
        return out;
    }

    private static String nextTocPage(HtmlDoc.Node doc, String current) {
        List<HtmlDoc.Node> anchors = HtmlDoc.select(doc, "#pages a");
        if (anchors.isEmpty()) anchors = HtmlDoc.select(doc, ".pages a");
        if (anchors.isEmpty()) anchors = HtmlDoc.select(doc, "div.page a");
        for (HtmlDoc.Node a : anchors) {
            String text = HtmlDoc.text(a);
            String href = HtmlDoc.attr(a, "href");
            if (!isNextText(text) || href.isEmpty()) continue;
            return cleanNext(current, href);
        }
        // 兜底：只看像目录分页的链接（p-2.html / index_2.html）
        for (HtmlDoc.Node a : HtmlDoc.select(doc, "a")) {
            String href = HtmlDoc.attr(a, "href");
            if (href.isEmpty() || !href.matches("(?i).*(?:p-|index_|list_|_[0-9]+|-[0-9]+)\\.s?html?.*")) {
                continue;
            }
            if (!isNextText(HtmlDoc.text(a))) continue;
            return cleanNext(current, href);
        }
        return null;
    }

    private static boolean isNextText(String text) {
        return text != null && (text.contains("下一页") || text.contains("下页")
                || text.contains("下一頁"));
    }

    private static String cleanNext(String current, String href) {
        String abs = Http.absolute(current, href);
        abs = stripFragment(abs);
        if (abs.equals(stripFragment(current))) return null;
        return abs;
    }

    // ------------------------------------------------------------ 正文

    @Override
    public String content(String chapterRef) throws Exception {
        JSONObject rule = config.optJSONObject("ruleContent");
        String contentRule = rule == null ? "" : rule.optString("content", "");
        if (contentRule.isEmpty()) throw new Exception("这个书源没有正文规则");

        StringBuilder all = new StringBuilder();
        String pageUrl = chapterRef;
        Set<String> visited = new HashSet<>();
        for (int depth = 0; depth < 12; depth++) {
            if (pageUrl == null || pageUrl.isEmpty()) break;
            String cleanPage = stripFragment(pageUrl);
            if (!visited.add(cleanPage)) break;
            String html = get(cleanPage);
            HtmlDoc.Node doc = HtmlDoc.parse(html);
            String body = valueFrom(doc, contentRule);
            if (body == null || body.trim().isEmpty()) {
                body = fallbackBody(doc);
            }
            if (!body.isEmpty()) {
                String text = body.contains("<") ? HtmlText.toText(body) : body;
                text = cleanBody(text);
                // 有些站点的正文第一行又写了一遍章节名，去掉避免和阅读页标题重复
                if (all.length() == 0) text = stripRepeatedTitle(text, pageTitle(doc));
                if (!text.isEmpty()) {
                    if (all.length() > 0) all.append('\n');
                    all.append(text);
                }
            }
            String next = rule == null ? null : nextContentPage(doc, cleanPage, rule);
            if (next == null) break;
            pageUrl = next;
        }
        return all.toString().trim();
    }

    /** 页面上的章节标题（面包屑里的最后一段）。 */
    private static String pageTitle(HtmlDoc.Node doc) {
        String[] selectors = {"div.submenu h1", "h1"};
        for (String sel : selectors) {
            List<HtmlDoc.Node> nodes = HtmlDoc.select(doc, sel);
            if (nodes.isEmpty()) continue;
            String text = HtmlDoc.text(nodes.get(0));
            int gt = Math.max(text.lastIndexOf('>'), text.lastIndexOf('›'));
            if (gt >= 0 && gt + 1 < text.length()) text = text.substring(gt + 1);
            text = text.trim();
            if (!text.isEmpty()) return text;
        }
        return "";
    }

    private static String stripRepeatedTitle(String text, String title) {
        if (text == null || text.isEmpty() || title == null || title.isEmpty()) return text;
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        if (squash(first).equals(squash(title))) {
            return nl < 0 ? "" : text.substring(nl + 1).trim();
        }
        return text;
    }

    private static String squash(String text) {
        return text.replaceAll("[\\s\\u00a0]+", "")
                .replaceAll("[，。！？、；：,.!?;:…\"“”'‘’（）()《》<>「」\\-—]", "");
    }

    private static String fallbackBody(HtmlDoc.Node doc) {
        String[] selectors = {"div#content", "div.content", "div#chaptercontent",
                "div.chapter-content", "article"};
        for (String sel : selectors) {
            List<HtmlDoc.Node> nodes = HtmlDoc.select(doc, sel);
            if (!nodes.isEmpty()) return HtmlDoc.innerHtml(nodes.get(0));
        }
        return "";
    }

    private static String nextContentPage(HtmlDoc.Node doc, String current, JSONObject rule) {
        List<HtmlDoc.Node> anchors = HtmlDoc.select(doc, "div.prenext a");
        if (anchors.isEmpty()) anchors = HtmlDoc.select(doc, ".prenext a");
        if (anchors.isEmpty()) anchors = HtmlDoc.select(doc, ".page_chapter a");
        if (anchors.isEmpty()) anchors = HtmlDoc.select(doc, "a");
        for (HtmlDoc.Node a : anchors) {
            if (!isNextText(HtmlDoc.text(a))) continue;
            String href = HtmlDoc.attr(a, "href");
            if (href.isEmpty() || href.startsWith("#") || href.startsWith("javascript:")) continue;
            String abs = stripFragment(Http.absolute(current, href));
            if (!sameChapter(current, abs)) continue;
            return abs;
        }
        // 规则里如果有 nextContentUrl（CSS），也试一下
        String nextRule = rule == null ? "" : rule.optString("nextContentUrl", "");
        if (!nextRule.isEmpty() && !nextRule.contains("@js:")) {
            List<HtmlDoc.Node> nodes = HtmlDoc.select(doc, selectorOf(nextRule));
            if (!nodes.isEmpty()) {
                String href = HtmlDoc.attr(nodes.get(0), "href");
                if (!href.isEmpty()) {
                    String abs = stripFragment(Http.absolute(current, href));
                    if (sameChapter(current, abs)) return abs;
                }
            }
        }
        return null;
    }

    /** 3671944.html 与 3671944-2.html 视为同一章。 */
    private static boolean sameChapter(String current, String next) {
        String a = stripFragment(current);
        String b = stripFragment(next);
        if (a.equals(b)) return false;
        return stem(a).equals(stem(b));
    }

    private static String stem(String url) {
        String noQuery = url;
        int q = noQuery.indexOf('?');
        if (q >= 0) noQuery = noQuery.substring(0, q);
        String s = noQuery.replaceAll("(?i)(?:[-_][0-9]+)+(?=\\.s?html?$)", "");
        return s;
    }

    private static String stripFragment(String url) {
        if (url == null) return "";
        int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(0, hash) : url;
    }

    private static final String[] AD_WORDS = {"速读谷", "请记住本站", "加入书签", "求收藏",
            "章节错误", "最新网址", "手机版阅读", "本站域名", "一秒记住", "笔趣阁"};

    private static String cleanBody(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            boolean ad = false;
            if (t.length() < 60) {
                for (String w : AD_WORDS) {
                    if (t.contains(w)) {
                        ad = true;
                        break;
                    }
                }
            }
            if (ad) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    // ------------------------------------------------------------ 规则解析

    /** bookList 这类只要选择器本身。 */
    private static String selectorOf(String rule) {
        String r = rule == null ? "" : rule.trim();
        if (r.startsWith("@css:")) r = r.substring(5).trim();
        int at = r.lastIndexOf('@');
        if (at > 0) {
            String tail = r.substring(at + 1).trim();
            if (tail.matches("[a-zA-Z][a-zA-Z0-9_-]*")
                    && !tail.equals("not") && !tail.equals("has")) {
                r = r.substring(0, at).trim();
            }
        }
        return r;
    }

    /**
     * 执行一条字段规则，例如 @css:h3 a@text、@css:div.con@html、@css:img@src。
     * 同时支持不带 @css: 前缀的选择器。
     */
    private static String valueFrom(HtmlDoc.Node root, String rule) {
        if (rule == null) return "";
        String r = rule.trim();
        if (r.isEmpty() || r.startsWith("@XPath:") || r.startsWith("@json:")) return "";
        String attr = "text";
        int at = r.lastIndexOf('@');
        if (at > 0) {
            String tail = r.substring(at + 1).trim();
            if (tail.matches("[a-zA-Z][a-zA-Z0-9_-]*")) {
                attr = tail;
                r = r.substring(0, at).trim();
            }
        }
        if (r.startsWith("@css:")) r = r.substring(5).trim();
        if (r.isEmpty()) return "";
        List<HtmlDoc.Node> nodes = HtmlDoc.select(root, r);
        if (nodes.isEmpty()) return "";
        if ("html".equals(attr)) return HtmlDoc.innerHtml(nodes.get(0));
        if ("text".equals(attr)) return HtmlDoc.textOf(nodes);
        if ("ownText".equals(attr)) return HtmlDoc.text(nodes.get(0));
        return HtmlDoc.attr(nodes.get(0), attr);
    }
}
