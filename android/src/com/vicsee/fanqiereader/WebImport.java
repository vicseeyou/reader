package com.vicsee.fanqiereader;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从外部链接导入小说：
 * 1. 番茄分享短链（changdunovel.com / fanqienovel.com）→ 解析出书号，交给在线阅读；
 * 2. 笔趣阁类站点（/0_15/ 书页、/0_18/6685.html 章节页）→ 抓目录和正文，存成本地全本。
 */
public final class WebImport {

    public interface Progress {
        void onProgress(int done, int total, String title);
    }

    public static class Chapter {
        public final String title;
        public final String url;

        Chapter(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    public static class Source {
        public String url = "";
        public String title = "";
        public String author = "";
        public String intro = "";
        public String category = "";
        /** 书页 og:image 封面地址，可能为空。 */
        public String coverUrl = "";
        public String fanqieBookId = "";
        /** 多书源导入：来源 id（空 = 通用网页抓取）。 */
        public String sourceId = "";
        /** 由 resolve() 填好：章节地址所在目录，用于判断目录里的链接是否属于本书。 */
        String chapterUrl = "";
        boolean findMode;
        /** 整页扫描：不做「像不像章节」的过滤，只靠地址归组。 */
        boolean fullScan;
        public final List<Chapter> chapters = new ArrayList<>();

        public boolean isFanqie() {
            return fanqieBookId != null && !fanqieBookId.isEmpty();
        }
    }

    private static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final Map<String, String> COOKIES = new ConcurrentHashMap<>();
    private static final Pattern CHARSET = Pattern.compile(
            "(?i)charset\\s*=\\s*[\"']?([a-z0-9_-]+)");
    private static final Pattern META_TAG = Pattern.compile(
            "(?is)<meta\\s+[^>]*>");
    private static final Pattern LINK_TAG = Pattern.compile(
            "(?is)<a\\s+([^>]*)>(.*?)</a\\s*>");
    private static final Pattern ATTR_HREF = Pattern.compile(
            "(?is)href\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern ATTR_CLASS = Pattern.compile(
            "(?is)class\\s*=\\s*[\"']([^\"']*)[\"']");
    private static final Pattern ATTR_REL_CHAPTER = Pattern.compile(
            "(?i)\\brel\\s*=\\s*[\"']?chapter[\"']?");
    private static final Pattern LIST_PAGE = Pattern.compile(
            "(?i).*/list\\d+\\.html$");
    private static final Pattern CHAPTER_MARK = Pattern.compile(
            "(?i)第\\s*[0-9一二三四五六七八九十百千万零两〇]{1,12}\\s*[章节回卷话]|^\\s*\\d+[、.．]|《");
    /** 章节地址一般长这样：/b/46945/00f1c.html、/chapter/t3j/8165.html、/5/4343364 */
    private static final Pattern SITE_PATH = Pattern.compile(
            "(?i)/(?:[a-z]+/)?\\d+[\\w-]{3,}\\.s?html?$|/\\d+/\\d+(?:-\\d+)?/?$|/[a-z]+/[a-z0-9]+/\\d+");
    /** 20zw 的正文：document.writeln(base64(...)) 或 document.write(base64(...))。 */
    private static final Pattern BASE64_WRITELN = Pattern.compile(
            "document\\.write(?:ln)?\\s*\\([^;]*?[\"']([A-Za-z0-9+/=]{16,})[\"']");
    /** 部分 20zw 章节不做 base64，直接把 <p> 放在 #booktxt 里。 */
    private static final Pattern ZW_CONTENT_BOX = Pattern.compile(
            "(?is)<div[^>]+id\\s*=\\s*[\"']?booktxt[\"']?[^>]*>(.*?)</div\\s*>");

    private WebImport() {
    }

    /** 解析链接，返回番茄书号或某本书的目录。 */
    public static Source resolve(String raw) throws Exception {
        final String input = raw == null ? "" : raw.trim();
        if (input.isEmpty()) throw new IOException("链接为空");
        String url = input;
        if (!url.toLowerCase(Locale.ROOT).startsWith("http")) {
            url = "https://" + url;
        }
        URL u = new URL(url);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);

        if (host.contains("changdunovel") || host.contains("fanqienovel")
                || host.contains("fqnovel") || host.contains("douyin")) {
            return resolveFanqie(url);
        }

        if (host.endsWith("20zw.com") && url.contains("/book/")) {
            return resolve20zw(url);
        }

        // bqquge 这类站点的书根就是 /<数字>，章节页是 /<书号>/<数字>，先归一到书页
        if (host.contains("bqquge")) {
            Matcher m = Pattern.compile("^(https?://[^/]+/\\d+)(?:/[\\w-]+)?/?$").matcher(url);
            if (m.matches()) url = m.group(1);
        }

        Matcher book = Pattern.compile("^(https?://[^/]+)/(\\d+)_(\\d+)(?:/.*)?$").matcher(url);
        if (book.matches()) {
            Source s = resolveBiquge(book.group(1) + "/" + book.group(2) + "_"
                    + book.group(3) + "/");
            s.chapterUrl = book.group(1) + "/" + book.group(2) + "_"
                    + book.group(3) + "/";
            return s;
        }

        // 其它站点：先当书页抓，能识别 og:novel 或章节列表就导入
        return resolveBiquge(url);
    }

    private static String dirOf(String url) {
        int slash = url.lastIndexOf('/');
        return slash > 8 ? url.substring(0, slash + 1) : url;
    }

    private static String altDir(String url) {
        String dir = dirOf(url);
        String host = hostOf(url);
        int idx = dir.indexOf('/');
        String pathOnly = idx >= 0 ? dir.substring(idx) : dir;
        // 章节页第一段是纯数字（/5/123）时，/<数字>/ 就是书根
        Matcher m = Pattern.compile("^/(\\d+)/").matcher(pathOnly);
        if (m.find()) return "https://" + host + "/" + m.group(1) + "/";
        return null;
    }

    private static Source resolveFanqie(String url) throws Exception {
        String id = "";
        Matcher page = Pattern.compile("/page/(\\d{6,})").matcher(url);
        if (page.find()) id = page.group(1);
        Matcher bid = Pattern.compile("[?&](?:book_id|bookId|bookid)=(\\d{6,})").matcher(url);
        if (id.isEmpty() && bid.find()) id = bid.group(1);

        if (id.isEmpty()) {
            String location = redirectLocation(url);
            if (location != null) {
                Matcher m = Pattern.compile("[?&]book_id=(\\d{6,})").matcher(location);
                if (m.find()) id = m.group(1);
                if (id.isEmpty()) {
                    Matcher p = Pattern.compile("/page/(\\d{6,})").matcher(location);
                    if (p.find()) id = p.group(1);
                }
                if (id.isEmpty()) {
                    // 分享页可能需要再跳一次
                    String html = fetch(location);
                    Matcher h = Pattern.compile("[\"']book_?[iI]d[\"']?\\s*[:=]\\s*[\"']?(\\d{6,})")
                            .matcher(html);
                    if (h.find()) id = h.group(1);
                }
            }
        }
        if (id.isEmpty()) throw new IOException("没从番茄链接里解析出书号");

        Source s = new Source();
        s.url = url;
        s.fanqieBookId = id;
        s.title = "番茄书 " + id;
        return s;
    }

    private static String redirectLocation(String url) throws Exception {
        HttpURLConnection c = open(url);
        c.setInstanceFollowRedirects(false);
        try {
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            if (loc != null && !loc.isEmpty()) {
                return new URL(new URL(url), loc).toString();
            }
            // 没有 302 时把页面读出来再找
            if (code >= 200 && code < 300) {
                String text = decode(readAll(c.getInputStream()),
                        c.getContentType());
                Matcher m = Pattern.compile("[?&]book_id=(\\d{6,})").matcher(text);
                if (m.find()) return url + "?book_id=" + m.group(1);
            }
            return null;
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------- 20zw.com

    /**
     * 爱你中文网（20zw）目录分页，每页 100 章；正文放在
     * document.writeln(...) 的 base64 里，长章节还会再分 _1、_2 页。
     */
    private static Source resolve20zw(String url) throws Exception {
        Matcher root = Pattern.compile(
                "^(https?://[^/]+/book/[^/]+)(?:/|$)").matcher(url);
        if (!root.find()) throw new IOException("不是 20zw 书页链接");
        String bookRoot = root.group(1) + "/";
        String bookPath = pathOf(bookRoot);
        String html = fetch(bookRoot);

        Source s = new Source();
        s.url = bookRoot;
        s.title = unescape(meta(html, "og:novel:book_name"));
        s.author = unescape(meta(html, "og:novel:author"));
        s.category = unescape(meta(html, "og:novel:category"));
        s.intro = unescape(meta(html, "og:description"));
        s.coverUrl = metaImage(html, bookRoot);
        if (s.title.isEmpty()) s.title = unescape(meta(html, "og:title"));
        if (s.title.isEmpty()) {
            Matcher h1 = Pattern.compile("(?is)<h1[^>]*>(.*?)</h1>").matcher(html);
            if (h1.find()) s.title = HtmlText.toText(h1.group(1));
        }
        s.title = cleanTitle(s.title);

        String listUrl = "";
        Matcher link = LINK_TAG.matcher(html);
        while (link.find()) {
            String href = attr(link.group(1), ATTR_HREF);
            if (href.isEmpty() || href.startsWith("javascript")) continue;
            String abs = absolute(bookRoot, href);
            if (abs.contains(bookPath) && abs.contains("/list1.html")) {
                listUrl = abs;
                break;
            }
        }
        if (listUrl.isEmpty()) listUrl = bookRoot + "list1.html";

        List<String> pages = new ArrayList<>();
        pages.add(listUrl);
        String first;
        try {
            first = fetch(listUrl);
        } catch (Exception e) {
            first = html;
        }

        // list1 的页码下拉框里带出了全部分页地址，省去逐页找「下一页」
        Matcher option = Pattern.compile(
                "(?is)<option[^>]*value\\s*=\\s*[\"']([^\"']+)[\"']").matcher(first);
        while (option.find()) {
            String abs = absolute(bookRoot, option.group(1).trim());
            if (!LIST_PAGE.matcher(abs).matches()) continue;
            if (!abs.contains(bookPath)) continue;
            if (!pages.contains(abs)) pages.add(abs);
        }
        // 有些书的下拉框只列前 10 页，后面的目录页要顺着「下一页」接着找
        String tailHtml = null;
        String tailUrl = "";
        for (int guard = 0; guard < 60; guard++) {
            String current = pages.get(pages.size() - 1);
            if (!current.equals(tailUrl)) {
                try {
                    tailHtml = fetch(current);
                    tailUrl = current;
                } catch (Exception e) {
                    break;
                }
            }
            String nextPage = null;
            Matcher a = LINK_TAG.matcher(tailHtml);
            while (a.find()) {
                String text = HtmlText.toText(a.group(2)).trim();
                if (!text.contains("下一页") && !text.contains("下页")) continue;
                String href = attr(a.group(1), ATTR_HREF);
                if (href.isEmpty() || href.startsWith("javascript") || href.startsWith("#")) {
                    continue;
                }
                String abs = absolute(bookRoot, href);
                if (!LIST_PAGE.matcher(abs).matches() || !abs.contains(bookPath)) continue;
                nextPage = abs;
                break;
            }
            if (nextPage == null || pages.contains(nextPage)) break;
            pages.add(nextPage);
        }

        List<String> seen = new ArrayList<>();
        // 20zw 的最后一页目录会把同一章的不同转写版本重复列出来（同标题不同地址），
        // 有的书还会把番外、续集混进来。按标题去重，保留第一次出现的正文，
        // 否则目录看起来章节重复、顺序跳回，容易被误认为「章节不全」。
        Set<String> seenTitles = new HashSet<>();
        parse20zwChapters(s, first, bookRoot, seen, seenTitles);
        for (int i = 1; i < pages.size(); i++) {
            try {
                parse20zwChapters(s, fetch(pages.get(i)), bookRoot, seen, seenTitles);
            } catch (Exception e) {
                // 目录页偶发抓取失败会整页丢 100 章，隔一秒再补一次
                try {
                    sleepQuietly(1200);
                    parse20zwChapters(s, fetch(pages.get(i)), bookRoot, seen, seenTitles);
                } catch (Exception ignored) {
                }
            }
        }
        if (s.chapters.isEmpty()) {
            parse20zwChapters(s, html, bookRoot, seen, seenTitles);
        }
        if (s.chapters.isEmpty()) {
            throw new IOException("没找到章节列表，可能该站点结构不支持");
        }
        if (s.title.isEmpty()) s.title = "网页导入";
        return s;
    }

    private static void parse20zwChapters(Source s, String list, String bookRoot,
                                          List<String> seen, Set<String> seenTitles) {
        String rootPath = pathOf(bookRoot);
        Matcher a = LINK_TAG.matcher(list);
        while (a.find()) {
            if (!ATTR_REL_CHAPTER.matcher(a.group(1)).find()) continue;
            String href = attr(a.group(1), ATTR_HREF);
            if (href.isEmpty() || href.startsWith("javascript") || href.startsWith("#")) {
                continue;
            }
            String abs = absolute(bookRoot, href);
            if (!abs.contains(rootPath)
                    || !abs.toLowerCase(Locale.ROOT).endsWith(".html")) {
                continue;
            }
            String title = HtmlText.toText(a.group(2)).trim();
            if (title.isEmpty() || isNavTitle(title)) continue;
            if (seen.contains(abs)) continue;
            String normTitle = title.replaceAll("\\s+", "");
            if (!seenTitles.add(normTitle)) continue;
            seen.add(abs);
            s.chapters.add(new Chapter(title, abs));
        }
    }

    /** 20zw 一章可能拆成多页，跟在「下一页」后面直到进入下一章。 */
    private static String fetch20zwChapter(String url) throws Exception {
        String key = chapterKey(url);
        String pageUrl = url;
        StringBuilder all = new StringBuilder();
        List<String> seen = new ArrayList<>();
        List<String> seenText = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            if (seen.contains(pageUrl)) break;
            seen.add(pageUrl);
            String html = fetch(pageUrl);
            String text = decode20zw(html);
            // 少数书会把 _1 页指回正文开头，重复内容只留一份
            if (!text.isEmpty() && !seenText.contains(text)) {
                seenText.add(text);
                if (all.length() > 0) all.append('\n');
                all.append(text);
            }
            String next = next20zwUrl(html, pageUrl);
            if (next == null) break;
            String nextKey = chapterKey(next);
            // 只有仍是同一章的 _1、_2（或 -1）页才继续，否则就是翻到下一章了
            if (!nextKey.equals(key)
                    && !nextKey.startsWith(key + "_")
                    && !nextKey.startsWith(key + "-")) {
                break;
            }
            pageUrl = next;
        }
        String clean = cleanBody(all.toString());
        if (clean.trim().isEmpty()) throw new IOException("正文为空");
        return clean;
    }

    /**
     * 20zw 正文有两种写法：
     * 1. 正文 HTML 被 base64 后逐段 document.writeln 出来；
     * 2. 长章节被拆页后，第一页直接是明文 &lt;p&gt;…&lt;/p&gt;（没有 base64）。
     * 两种都要还原，否则这类章节会被当成「正文为空」直接丢掉。
     */
    private static String decode20zw(String html) {
        Matcher m = BASE64_WRITELN.matcher(html);
        StringBuilder raw = new StringBuilder();
        while (m.find()) {
            try {
                byte[] data = Base64.decode(m.group(1), Base64.DEFAULT);
                String seg = new String(data, StandardCharsets.UTF_8);
                // 段落自带 <p>，直接拼接就是整章；纯文本段之间才补换行
                if (raw.length() > 0 && seg.indexOf('<') < 0) raw.append('\n');
                raw.append(seg);
            } catch (Exception ignored) {
            }
        }
        if (raw.length() > 0) {
            String text = HtmlText.toText(raw.toString());
            if (!text.trim().isEmpty()) return text;
        }
        Matcher box = ZW_CONTENT_BOX.matcher(html);
        while (box.find()) {
            String text = HtmlText.toText(box.group(1));
            if (!text.trim().isEmpty()) return text;
        }
        return "";
    }

    private static String next20zwUrl(String html, String base) {
        Matcher a = LINK_TAG.matcher(html);
        while (a.find()) {
            Matcher cls = ATTR_CLASS.matcher(a.group(1));
            if (!cls.find()
                    || !cls.group(1).toLowerCase(Locale.ROOT).contains("next")) {
                continue;
            }
            String href = attr(a.group(1), ATTR_HREF);
            if (href.isEmpty() || href.startsWith("javascript") || href.startsWith("#")) {
                continue;
            }
            return absolute(base, href);
        }
        return null;
    }

    private static String chapterKey(String url) {
        try {
            String path = new URL(url).getPath();
            int slash = path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path;
            int dot = name.lastIndexOf('.');
            if (dot > 0) name = name.substring(0, dot);
            return name;
        } catch (Exception e) {
            return url;
        }
    }

    private static String pathOf(String url) {
        try {
            return new URL(url).getPath();
        } catch (Exception e) {
            return url;
        }
    }

    private static final String[] AD_WORDS = {"武动乾坤"};

    private static String cleanBody(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n")) {
            String t = stripAds(line.trim());
            if (t.isEmpty()) continue;
            if (isJunk(t)) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    private static String stripAds(String line) {
        for (String word : AD_WORDS) {
            if (line.contains(word)) line = line.replace(word, "");
        }
        return line.trim();
    }

    /** 抓书页，解析书名、作者、分类和完整目录。 */
    private static Source resolveBiquge(String bookUrl) throws Exception {
        return resolveBiquge(bookUrl, 0);
    }

    /**
     * 找目录分页：先按「下一页 / 更多章节列表」一路跟（最多 50 页），
     * 同时认 list_2.html、?page=2 这类页码链接。地址必须和书页同主机。
     */
    private static List<String> nextDirPages(String html, String base) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        String host = hostOf(base);
        // 分页链接的根按「书页所在目录」算（/558/558579/1910.html → /558/558579/）
        String root = bookGroupOf(base);
        if (root == null) root = dirOf(base);
        String next = base;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < 50; i++) {
            String found = findNextPageLink(next, host);
            if (found == null || seen.contains(found) || found.equals(base)) break;
            seen.add(found);
            set.add(found);
            String page = null;
            try {
                page = fetch(found);
            } catch (Exception ignored) {
            }
            if (page == null) break;
            next = found;
        }
        // 书页上直接列出的页码 / 「更多章节列表」
        if (html != null) {
            Matcher a = LINK_TAG.matcher(html);
            while (a.find() && set.size() < 50) {
                String href = attr(a.group(1), ATTR_HREF);
                String text = HtmlText.toText(a.group(2)).trim();
                String abs;
                if (href.isEmpty() || href.startsWith("javascript")) {
                    Matcher js = Pattern.compile("location\\.href\\s*=\\s*['\"]([^'\"]+)['\"]")
                            .matcher(a.group(0));
                    if (!js.find()) continue;
                    abs = absolute(base, js.group(1));
                } else {
                    abs = absolute(base, href);
                }
                if (!validPage(abs, host, root, base)) continue;
                boolean pageLink = DIR_PAGE.matcher(abs).find() || text.matches("[0-9]{1,3}");
                if (pageLink || text.contains("更多") || text.contains("全部章节")
                        || text.contains("下一页") || text.contains("下页")) {
                    if (!abs.equals(base)) set.add(abs);
                }
            }
        }
        List<String> pages = new ArrayList<>(set);
        if (pages.size() > 50) pages = pages.subList(0, 50);
        return pages;
    }

    /** 抓一页目录，找指向下一批目录的链接；必须在同一本书下、不是章节页。 */
    private static String findNextPageLink(String pageUrl, String host) {
        String html;
        try {
            html = fetch(pageUrl);
        } catch (Exception e) {
            return null;
        }
        if (html == null || html.isEmpty()) return null;
        Matcher a = LINK_TAG.matcher(html);
        java.util.List<String> candidates = new ArrayList<>();
        while (a.find()) {
            String text = HtmlText.toText(a.group(2)).trim();
            if (!(text.contains("下一页") || text.contains("下页") || text.contains("更多章节")
                    || text.contains("全部章节") || text.equals(">"))) continue;
            String href = attr(a.group(1), ATTR_HREF);
            String abs;
            if (href.isEmpty() || href.startsWith("javascript")) {
                Matcher js = Pattern.compile("location\\.href\\s*=\\s*['\"]([^'\"]+)['\"]")
                        .matcher(a.group(0));
                if (!js.find()) continue;
                abs = absolute(pageUrl, js.group(1));
            } else {
                abs = absolute(pageUrl, href);
            }
            if (!validPage(abs, host, pageUrl, pageUrl)) continue;
            Matcher pre = DIR_PAGE.matcher(pageUrl);
            boolean numeric = pre.find() && pre.start() == 0;
            if (numeric && !abs.equals(pageUrl) && abs.startsWith(pageUrl)
                    && abs.substring(pageUrl.length()).matches("[0-9]+/?")) continue;
            candidates.add(abs);
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /** 目录分页地址是否可信：同主机、在本书目录内、不是章节页。 */
    private static boolean validPage(String abs, String host, String root, String base) {
        if (!abs.startsWith("http") || !hostOf(abs).equals(host)) return false;
        if (abs.equals(base)) return false;
        // root 是上一页（/558/558579/2/ 这种分页本身会变），用它上一级的书目录来判断
        String book = root;
        Matcher tail = Pattern.compile("/([0-9]{1,3})/?$").matcher(book.endsWith("/")
                ? book.substring(0, book.length() - 1) : book);
        if (tail.find()) {
            book = book.endsWith("/") ? book.substring(0, book.length() - 1) : book;
            book = book.substring(0, tail.start()) + "/";
        }
        if (book.length() > 0 && !abs.startsWith(book)) return false;
        // 结尾带 .html 的是章节页；/558/558579/2/ 这种「数字目录页」可以认
        return !CH_EXT.matcher(abs).find();
    }

    private static final Pattern CH_EXT = Pattern.compile("(?i)[._-][0-9]+[.]s?html?$|[.]s?html?$");

    /** 目录分页地址：/list_2.html、/page/2、?page=2、/index_2.html。 */
    private static final Pattern DIR_PAGE = Pattern.compile(
            "(?i)(?:/(?:list|index|page|mulu|dir)(?:_|/)?[0-9]+|/dir/[0-9]+|[?&]page=[0-9]+)" +
            "(?:[.]s?html?)?/?$");

    private static Source resolveBiquge(String bookUrl, int depth) throws Exception {
        String html = fetch(bookUrl);
        Source s = new Source();
        s.url = bookUrl;
        s.title = unescape(meta(html, "og:novel:book_name"));
        s.author = unescape(meta(html, "og:novel:author"));
        s.category = unescape(meta(html, "og:novel:category"));
        s.intro = unescape(meta(html, "og:description"));
        s.coverUrl = metaImage(html, bookUrl);
        if (s.title.isEmpty()) s.title = unescape(meta(html, "og:title"));
        if (s.title.isEmpty()) {
            Matcher h1 = Pattern.compile("(?is)<h1[^>]*>(.*?)</h1>").matcher(html);
            if (h1.find()) s.title = HtmlText.toText(h1.group(1));
        }
        if (s.title.isEmpty()) {
            Matcher t = Pattern.compile("(?is)<title>(.*?)</title>").matcher(html);
            if (t.find()) {
                s.title = t.group(1).split("[_（(]")[0].trim();
            }
        }
        s.title = cleanTitle(s.title);

        // 目录可能只列了一部分（「最新十条」/ 分页 / 更多章节列表），先把分页都抓下来合并
        for (String p : nextDirPages(html, bookUrl)) {
            try {
                String extra = fetch(p);
                if (extra != null && !extra.isEmpty()) html = html + "\n" + extra;
            } catch (Exception ignored) {
            }
        }

        // 1. 先在整页里找「第 N 章」链接，出现最多的那个目录就是本书章节目录
        ChapterList all = new ChapterList();
        parseChaptersInto(s, all, bookUrl, html, "");
        String mainDir = bestGroup(all);
        if (mainDir == null) mainDir = mainChapterDir(all);
        // 书根 = 上级目录 +（下一段数字很长的）书号：/558/558579/1910.html → 章节在 /558/558579/；
        // 首页只挂了「最近更新」时，别把上级 /558/ 当成本书目录（那是别的书）
        if (mainDir == null) mainDir = bookDirOf(bookUrl);
        if (mainDir == null) mainDir = altDir(bookUrl);
        if (mainDir == null) mainDir = bookRoot(bookUrl);
        if (mainDir == null) {
            // 章节地址各不相同（/5/4343364 这种），用主机 + 路径第一段的清单再找一次
            Map<String, Integer> count = new HashMap<>();
            for (Chapter c : all) {
                int slash = c.url.indexOf('/', 8);
                if (slash < 0) continue;
                String rest = c.url.substring(slash + 1);
                int k = rest.indexOf('/');
                if (k <= 0) continue;
                count.merge(c.url.substring(0, slash + 1) + rest.substring(0, k) + "/",
                        1, Integer::sum);
            }
            mainDir = bestDir(count);
        }

        // 2. 书根对得上时，这些链接本身就是本章（可能只有前十几条：最新章节 / 试读目录）
        if (mainDir != null) {
            s.chapterUrl = mainDir;
            for (Chapter c : all) {
                if (!sameBook(mainDir, c.url)) continue;
                if (isChapterTitle(c.title) || isChapterish(c.title, hasHint(html, c.url))) {
                    s.chapters.add(c);
                }
            }
        }

        // 3. 按「目录区」整页扫章节链接，再按「属于哪本书」归组
        FOUND.get().clear();
        s.findMode = true;
        s.fullScan = true;
        try {
            parseChapters(s, html, bookUrl, mainDir == null ? "" : mainDir);
        } finally {
            s.findMode = false;
            s.fullScan = false;
        }
        java.util.List<Chapter> found = new ArrayList<>(FOUND.get());
        FOUND.get().clear();
        boolean sawFirst = false;
        boolean sawAscNum = false;
        int prevNum = -1;
        Map<String, List<Chapter>> byBook = new java.util.LinkedHashMap<>();
        Map<String, Boolean> sawFirstBook = new HashMap<>();
        Map<String, Boolean> descBook = new HashMap<>();
        for (Chapter c : found) {
            String ct = HtmlText.toText(c.title).trim();
            if (ct.isEmpty() || ct.length() > 40 || isNavTitle(ct) || flatEq(ct, s.title)) continue;
            Integer tn = titleChapterNum(ct);
            // 「第2章 吞噬剑魂」不是第一章，却出现在第一章前面？说明前面有广告块，没关系；
            // 只记下整页章节序号是升序还是降序，判断目录方向
            if (tn != null) {
                if (tn == 1) sawFirst = true;
                if (prevNum >= 0 && tn == prevNum + 1) sawAscNum = true;
                prevNum = tn;
            }
            // 书名/SEO 链接不是章节；标题太长又不像章节的（推荐语）也跳过
            if (!isChapterTitle(ct) && ct.length() > 20) continue;
            String b = chapterBook(c.url, bookUrl);
            if (b == null) continue;
            List<Chapter> list = byBook.get(b);
            if (list == null) {
                byBook.put(b, list = new ArrayList<>());
                sawFirstBook.put(b, false);
                descBook.put(b, false);
            }
            list.add(c);
            Integer n = titleChapterNum(ct);
            if (n != null) {
                if (n == 1) sawFirstBook.put(b, true);
                if (list.size() >= 2) {
                    Integer p = titleChapterNum(list.get(list.size() - 2).title);
                    if (p != null && p > n) descBook.put(b, true);
                }
            }
        }
        String best = pickBook(byBook);
        if (best == null) best = pickAscending(byBook, sawFirstBook, descBook);
        for (java.util.Map.Entry<String, List<Chapter>> e : byBook.entrySet()) {
            List<Chapter> l = e.getValue();
            int first1 = -1;
            for (int i = 0; i < Math.min(3, l.size()); i++) {
            }
        }
        List<Chapter> listChapters = new ArrayList<>();
        if (best != null) {
            listChapters = dedupe(byBook.get(best));
            mainDir = best;
        } else {
            // 链接结构认不出时，退回书页上「第N章」链接
            for (Chapter c : all) {
                if (mainDir != null && !sameBook(mainDir, c.url)) continue;
                if (isChapterTitle(c.title)) listChapters.add(c);
            }
            listChapters = dedupe(listChapters);
        }
        if (listChapters.size() >= 3) {
            s.chapters.clear();
            s.chapters.addAll(listChapters);
        }

        // 4. 先按章节号排好序，再补目录里漏掉的地址，避免「最新章节片段」打乱补洞
        List<Chapter> sorted = orderChapters(s.chapters);
        if (sorted != s.chapters) {
            s.chapters.clear();
            s.chapters.addAll(sorted);
        }
        List<Chapter> filled = fillByNumbers(s.chapters);
        if (filled != s.chapters) {
            s.chapters.clear();
            s.chapters.addAll(filled);
        }

        // 5. 书页里没有像样的目录（比如已经是章节页）：找「目录」链接再抓一次
        if (s.chapters.size() < 3 && depth < 2) {
            String dir = findDirectoryLink(html, bookUrl);
            if (dir != null && !dir.equals(bookUrl)) {
                Source retry = resolveBiquge(dir, depth + 1);
                if (retry.chapters.size() > s.chapters.size()) {
                    if (!s.title.isEmpty()) retry.title = s.title;
                    return retry;
                }
            }
        }
        if (s.chapters.isEmpty()) {
            throw new IOException("没找到章节列表，可能该站点结构不支持");
        }

        // 6. 去重、去掉「书名 / SEO 外链」、修正外站广告域名、确定目录顺序
        List<Chapter> uniq = new ArrayList<>();
        List<String> uniqTitles = new ArrayList<>();
        for (Chapter c : s.chapters) {
            if (uniqTitles.contains(c.title)) continue;
            uniqTitles.add(c.title);
            uniq.add(c);
        }
        s.chapters.clear();
        s.chapters.addAll(uniq);
        fixHosts(s.chapters, hostOf(bookUrl));
        String host = hostOf(bookUrl);
        List<Chapter> clean = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        String flatBook = HtmlText.toText(s.title).replaceAll("[\\s《》]", "");
        String normBookUrl = bookUrl.endsWith("/") ? bookUrl.substring(0, bookUrl.length() - 1) : bookUrl;
        for (Chapter c : s.chapters) {
            if (!hostOf(c.url).equals(host)) continue;
            if (titles.contains(c.title)) continue;
            String flat = HtmlText.toText(c.title).replaceAll("[\\s《》]", "");
            String normUrl = c.url.endsWith("/") ? c.url.substring(0, c.url.length() - 1) : c.url;
            // 封面 / 书名链接：「《书名》」、地址就是书页本身、或「书名 小说 / txt下载」这类 SEO 外链
            boolean isBookTitle = flatBook.length() >= 2 && flat.equals(flatBook);
            boolean bookLink = flatBook.length() >= 2
                    && flat.startsWith(flatBook) && !isChapterTitle(c.title);
            if (isBookTitle || bookLink || normUrl.equals(normBookUrl)) continue;
            titles.add(c.title);
            clean.add(c);
        }
        if (!clean.isEmpty()) {
            s.chapters.clear();
            s.chapters.addAll(clean);
        }
        List<Chapter> byNum = new ArrayList<>();
        for (Chapter c : s.chapters) {
            if (titleChapterNum(c.title) != null) byNum.add(c);
        }
        boolean listDesc = byNum.size() >= 10 && byNum.size() * 2 >= s.chapters.size()
                && isTitleDescending(byNum) && !isTitleAscending(byNum);
        List<Chapter> ordered = chapterOrder(s.chapters, listDesc, byNum);
        if (ordered != s.chapters) {
            s.chapters.clear();
            s.chapters.addAll(ordered);
        }
        if (s.title.isEmpty()) s.title = "网页导入";
        return s;
    }

    /** 地址末尾带编号（/558/558579/10.html、/5/4343364）的，就是章节页。 */
    private static boolean isNumberedUrl(String url) {
        try {
            String path = new URL(url).getPath();
            return path.matches(".*/[0-9]+(?:[._-][0-9]+)?(?:[.]s?html?)?/?$");
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean flatEq(String a, String b) {
        if (a == null || b == null) return false;
        String x = HtmlText.toText(a).replaceAll("[\\s《》]", "");
        String y = HtmlText.toText(b).replaceAll("[\\s《》]", "");
        return !x.isEmpty() && x.equals(y);
    }

    /** 链接标题是否像章节（允许「请记住本站…」这类首尾广告文字）。 */
    /** 去掉网页标题里混进来的「399.5万字」前缀。 */
    private static String cleanTitle(String title) {
        if (title == null) return "";
        String t = title.replaceAll("^[0-9.]+\\s*万字", "").trim();
        return t.isEmpty() ? title.trim() : t;
    }

    private static boolean isChapterish(String title, boolean hasHint) {
        if (title == null) return false;
        String t = HtmlText.toText(title).trim();
        if (t.isEmpty() || isNavTitle(t)) return false;
        if (t.length() > 40) return false;
        return isChapterTitle(t) || hasHint;
    }

    /** 该链接在页面里是不是就挨着「第 N 章」字样（有些站点把标题写成「请记住…第5章…」）。 */
    private static boolean hasHint(String html, String url) {
        try {
            String path = new URL(url).getPath();
            int idx = html.indexOf(path);
            if (idx < 0) return false;
            int from = Math.max(0, idx - 120);
            int to = Math.min(html.length(), idx + path.length() + 120);
            return CHAPTER_MARK.matcher(html.substring(from, to)).find();
        } catch (Exception e) {
            return false;
        }
    }

    /** 书页地址的目录：/558/558579/1910.html → /558/558579/，/5 → /5/，/b/46945/x.html → /b/46945/。 */
    private static String bookDirOf(String bookUrl) {
        try {
            String url = bookUrl.endsWith("/") ? bookUrl : bookUrl;
            String path = new URL(url).getPath();
            if (path == null || path.isEmpty() || path.equals("/")) return null;
            String[] segs = path.replaceAll("^/+", "").split("/");
            java.util.List<String> parts = new ArrayList<>();
            for (String p : segs) if (!p.isEmpty()) parts.add(p);
            if (parts.isEmpty()) return null;
            String last = parts.get(parts.size() - 1);
            if (!last.matches(".*[.]s?html?$") && !last.matches("[0-9]+")) return null;
            if (parts.size() == 1) {
                // /5 这种：书根就是 /5/
                if (last.matches("[0-9]+")) return url.endsWith("/") ? url : url + "/";
                return null;
            }
            if (last.matches(".*[.]s?html?$")) {
                parts.remove(parts.size() - 1);
            }
            if (parts.isEmpty()) return null;
            String dir = "https://" + new URL(url).getHost() + "/" + String.join("/", parts) + "/";
            return dir;
        } catch (Exception e) {
            return null;
        }
    }

    /** 书页地址的第一段路径就是书根：/n/46967.html → /n/，/chapter/t3j/8165.html → /chapter/t3j/。 */
    private static String bookRoot(String bookUrl) {
        try {
            URL u = new URL(bookUrl);
            String host = u.getHost();
            if (host == null) return null;
            String path = u.getPath() == null ? "/" : u.getPath();
            String[] parts = path.split("/");
            List<String> segs = new ArrayList<>();
            for (String p : parts) {
                if (!p.isEmpty()) segs.add(p);
            }
            if (segs.isEmpty()) return null;
            String root;
            if (segs.size() >= 2) {
                root = "https://" + host + "/" + segs.get(0) + "/" + segs.get(1) + "/";
            } else {
                root = "https://" + host + "/" + segs.get(0) + "/";
            }
            return root;
        } catch (Exception e) {
            return null;
        }
    }

    /** 暂存书页上「已找出」的章节，真正要下载的完整目录最后统一放进 s.chapters。 */
    private static final ThreadLocal<List<Chapter>> FOUND = new ThreadLocal<List<Chapter>>() {
        @Override protected List<Chapter> initialValue() {
            return new ArrayList<Chapter>();
        }
        // 别用 remove()：源码里每处 FOUND.get() 会拿到一个新列表，结果全丢
    };

    /** 目录里挂在外站广告域名上的章节地址，换回书页同一台主机（路径保持）。 */
    private static void fixHosts(List<Chapter> chapters, String host) {
        if (host == null || host.isEmpty()) return;
        for (int i = 0; i < chapters.size(); i++) {
            Chapter c = chapters.get(i);
            String ch = hostOf(c.url);
            if (ch.isEmpty() || ch.equals(host) || ch.equals("www." + host)
                    || ("www." + ch).equals(host)) continue;
            int slash = c.url.indexOf('/', 8);
            if (slash < 0) continue;
            chapters.set(i, new Chapter(c.title, "https://" + host + c.url.substring(slash)));
        }
    }

    /** id= / class= 这类容器标记，结束位置按最近闭合标签算；<ul 这类标签，结束位置就是标签自己。 */
    private static boolean isBlockMark(String mark) {
        String m = mark.toLowerCase(Locale.ROOT);
        return m.startsWith("id=") || m.startsWith("class=");
    }

    /** 章节数最多的那本书。 */
    private static String pickBook(Map<String, List<Chapter>> byBook) {
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, List<Chapter>> e : byBook.entrySet()) {
            int n = uniqueSize(e.getValue());
            if (n > bestN) { bestN = n; best = e.getKey(); }
        }
        return best;
    }

    /**
     * 首选：有「第一章」且不是倒序的那本。
     * 有些站把「平时文案」也写成「第2章…」并排在全书前面，页码会混进同一组；
     * 真正全文目录一定有第一章，且从第一章往后排。
     */
    private static String pickAscending(Map<String, List<Chapter>> byBook,
                                        Map<String, Boolean> sawFirst,
                                        Map<String, Boolean> desc) {
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, List<Chapter>> e : byBook.entrySet()) {
            String b = e.getKey();
            if (!Boolean.TRUE.equals(sawFirst.get(b)) || Boolean.TRUE.equals(desc.get(b))) continue;
            int n = uniqueSize(e.getValue());
            if (n > bestN) { bestN = n; best = b; }
        }
        return best;
    }

    private static int uniqueSize(List<Chapter> list) {
        List<String> titles = new ArrayList<>();
        for (Chapter c : list) if (!titles.contains(c.title)) titles.add(c.title);
        return titles.size();
    }

    private static List<Chapter> dedupe(List<Chapter> list) {
        List<Chapter> out = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        for (Chapter c : list) {
            if (titles.contains(c.title)) continue;
            titles.add(c.title);
            out.add(c);
        }
        return out;
    }

    /** 「第1234章 / 第1234回」里的数字，没有则 null。 */
    private static Integer titleChapterNum(String title) {
        if (title == null) return null;
        Matcher m = Pattern.compile("第\\s*([0-9]{1,6}|[零一二三四五六七八九十百千万两〇]{1,12})\\s*[章节回]")
                .matcher(title);
        if (!m.find()) return null;
        String g = m.group(1);
        if (g.matches("[0-9]+")) return Integer.valueOf(g);
        try {
            return cnToInt(g);
        } catch (Exception e) {
            return null;
        }
    }

    /** 前言几个标题是否在倒序（第900章 → 第899章）。 */
    private static boolean isTitleDescending(List<Chapter> list) {
        int prev = -1, drops = 0, ups = 0;
        for (Chapter c : list) {
            Integer n = titleChapterNum(c.title);
            if (n == null) continue;
            if (prev >= 0) {
                if (n < prev) drops++;
                else if (n > prev) ups++;
            }
            prev = n;
            if (drops + ups >= 8) break;
        }
        return drops >= 3 && drops > ups * 2;
    }

    private static int cnToInt(String cn) {
        java.util.Map<Character, Integer> digit = new HashMap<>();
        String d = "零一二三四五六七八九";
        for (int i = 0; i < d.length(); i++) digit.put(d.charAt(i), i);
        digit.put('两', 2);
        digit.put('〇', 0);
        java.util.Map<Character, Integer> unit = new HashMap<>();
        unit.put('十', 10); unit.put('百', 100); unit.put('千', 1000); unit.put('万', 10000);
        int total = 0, section = 0, number = 0;
        for (char ch : cn.toCharArray()) {
            if (digit.containsKey(ch)) {
                number = digit.get(ch);
            } else if (unit.containsKey(ch)) {
                int u = unit.get(ch);
                if (u == 10000) {
                    section = (section + number) * u;
                    total += section;
                    section = 0;
                } else {
                    section += (number == 0 ? 1 : number) * u;
                }
                number = 0;
            }
        }
        return total + section + number;
    }

    private static void parseChapters(Source s, String list, String pageUrl, String hint) {
        ChapterList out = new ChapterList();
        // 目录区里的链接常常是相对地址（1975700.html），先按书页地址补全
        String base = pageUrl;
        parseChaptersInto(s, out, base, list, hint);
        // 目录区解析阶段：结果先暂存，最后统一筛成 s.chapters
        if (s.findMode) {
            FOUND.get().addAll(out);
            return;
        }
        s.chapters.addAll(out);
        // 目录为空时，返回本次页面里所有「第 N 章」链接的地址目录，后面用它放宽路径过滤
        if (s.chapters.isEmpty()) s.chapterUrl = out.anyDir;
    }

    /**
     * 章节地址尾号一般按顺序排列（/chapter/t3j/1..8165.html、/558/558579/10.html）。
     * 目录里常混着广告链接（别的书号、页面自身的目录分页），先剔掉不属于本书的；
     * 剩下的按尾号递增切成若干段，段内补 50 以内的小洞。
     * 只有「第一段就占了大多数」时才启用（首页只给前 100 章这类片段不要乱补）。
     */
    private static List<Chapter> fillByNumbers(List<Chapter> chapters) {
        if (chapters.size() < 5 || chapters.size() > 20000) return chapters;
        Pattern tail = Pattern.compile("([0-9]{1,7})(?:[._-][0-9]{1,3})?(?:[.]s?html?)?/?$");
        List<Long> nums = new ArrayList<>();
        List<String> prefixes = new ArrayList<>();
        List<String> suffixes = new ArrayList<>();
        List<Chapter> keep = new ArrayList<>();
        for (Chapter c : chapters) {
            Matcher m = tail.matcher(c.url);
            if (!m.find()) return chapters;
            String pre = c.url.substring(0, m.start(1));
            // 结尾没有扩展名（/5/12345）时最后一段是章节号；/3_3086/2.html 这种
            // 书号_数字/ 也是同一个前缀，属于目录分页，直接当杂链去掉
            if (!pre.endsWith("/")) continue;
            prefixes.add(pre);
            suffixes.add(c.url.substring(m.end(1)));
            nums.add(Long.parseLong(m.group(1)));
            keep.add(c);
        }
        if (keep.size() != chapters.size() || keep.size() < 5) return chapters;
        if (keep.size() != chapters.size() || keep.size() < 5) return chapters;
        // 按前缀 + 递增切成段
        List<int[]> segs = new ArrayList<>();
        int from = 0;
        for (int i = 1; i <= nums.size(); i++) {
            boolean same = i < nums.size() && prefixes.get(i).equals(prefixes.get(i - 1))
                    && nums.get(i) > nums.get(i - 1);
            if (!same || i == nums.size()) {
                if (i - from >= 3) segs.add(new int[]{from, i});
                from = i;
            }
        }
        if (segs.isEmpty()) return chapters;
        int[] first = segs.get(0);
        // 第一段必须覆盖大部分章节，否则说明地址结构不统一（如 piquge 首 100 章 +「最新」杂链）
        if ((first[1] - first[0]) * 2 < keep.size()) return chapters;
        List<Chapter> out = new ArrayList<>();
        int cursor = 0;
        for (int k = 0; k < segs.size(); k++) {
            int[] seg = segs.get(k);
            int a0 = seg[0], a1 = seg[1];
            String pre = prefixes.get(a0);
            String suf = suffixes.get(a0);
            // 两段之间换前缀是正常分卷，直接接着往下
            List<Long> sn = nums.subList(a0, a1);
            long stride = k == 0 ? 1 : 0;
            int ones = 0, steps = 0, near = 0;
            long step = -1;
            for (int i = 1; i < sn.size(); i++) {
                long d = sn.get(i) - sn.get(i - 1);
                if (d <= 51) near++;
                if (d == 1) ones++;
                else { if (step < 0) step = d; if (d == step) steps++; }
            }
            int total = sn.size() - 1;
            // 全段地址像一本完整目录（章数多、几乎每章都只差几号）时，才照顾「非 1 步长」的站点；
            // 首页只给 20 条「最近更新」的，绝不按 50 以内的步长去补
            boolean dense = k == 0 && sn.size() >= 100 && near * 10 >= total * 9;
            if (total > 0 && (k > 0 || ones * 2 < total)) {
                if (steps * 2 >= total && near == total && (k == 0 || dense)) stride = step;
                else stride = 0;
            }
            for (int i = a0; i < a1; i++) {
                out.add(keep.get(i));
                if (i + 1 >= a1 || stride <= 0) continue;
                long cur = nums.get(i);
                long next = nums.get(i + 1);
                long gap = (next - cur) / stride;
                if (gap <= 1 || gap > 50) continue;
                for (long n = cur + stride; n < next; n += stride) {
                    out.add(new Chapter("第续" + ((n - cur) / stride) + "章",
                            pre + n + suf));
                }
            }
            cursor = a1;
        }
        if (cursor == 0) return chapters;
        return out.size() > chapters.size() ? out : chapters;
    }


    private static void countDir(Map<String, Integer> count, String dir) {
        if (dir == null || dir.isEmpty()) return;
        count.merge(dir, 1, Integer::sum);
    }

    private static String bestDir(Map<String, Integer> count) {
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, Integer> e : count.entrySet()) {
            if (e.getValue() > bestN) { bestN = e.getValue(); best = e.getKey(); }
        }
        return bestN >= 3 ? best : null;
    }

    /** 一次解析的产物：章节列表 + 页面里任意章节链接所在目录。 */
    private static class ChapterList extends ArrayList<Chapter> {
        String anyDir = "";
    }

    private static void parseChaptersInto(Source s, List<Chapter> out, String base,
                                          String list, String hint) {
        Matcher a = LINK_TAG.matcher(list);
        List<String> seen = new ArrayList<>();
        // 书页地址本身就是书根（/5、/n/46967.html、/chapter/t3j/8165.html）时，
        // 已经指定了本书，不用再按路径筛链接
        boolean pageIsBook = base.matches("(?i)^https?://[^/]+/[\\w-]*\\d+(?:\\.s?html?)?/?$")
                || base.matches("(?i)^https?://[^/]+/\\d+(?:/\\d+)?(?:\\.s?html?)?/?$");
        while (a.find()) {
            String href = attr(a.group(1), ATTR_HREF);
            if (href.isEmpty() || href.startsWith("javascript") || href.startsWith("#")) {
                // 有些站整站用 onclick="location.href='/1/2.html'"
                Matcher js = Pattern.compile("location\\.href\\s*=\\s*['\"]([^'\"]+)['\"]")
                        .matcher(a.group(0));
                if (!js.find()) continue;
                href = js.group(1);
            }
            String title = HtmlText.toText(a.group(2)).trim();
            if (title.isEmpty() || isNavTitle(title)) continue;
            boolean rel = ATTR_REL_CHAPTER.matcher(a.group(1)).find();
            // 目录区解析时标题常常是「7802.第7755章…」这类带序号的，别被长度卡掉
            if (!isChapterTitle(title) && !rel && !s.findMode && title.length() > 24) continue;
            String abs = absolute(base, href);
            if (seen.contains(abs)) continue;
            boolean firstAnchor = rel || (a.group(0) != null
                    && a.group(0).toLowerCase(Locale.ROOT).contains("title=" + "\""
                    + title.toLowerCase(Locale.ROOT) + "\""));
            // 目录区解析：地址都在本书目录下，标题不像章节（「7802.第7755章…」）也收
            if (s.findMode) {
                // 整页扫描：只收像章节页的地址（末尾带编号 / 编号.html），书名链接一律不要
                String flatT = title.replaceAll("[\\s《》]", "");
                String flatB = s.title == null ? "" : HtmlText.toText(s.title).replaceAll("[\\s《》]", "");
                if (!flatB.isEmpty() && flatT.equals(flatB)) continue;
                String ap = pathOf(abs);
                boolean chapterLike = abs.matches("(?i)^https?://[^/]+/[0-9]{1,6}(?:[._-][0-9]{1,3})?/?$")
                        || (ap != null && ap.matches("(?i).*/[0-9]{1,8}(?:[._-][0-9]{1,3})?(?:[.]s?html?)?/?$"))
                        // 哈希章节号：/b/46945/bdba3dad085a6.html
                        || abs.matches("(?i).*/[0-9a-f]{8,}[.]s?html?$");
                if (!chapterLike) continue;
                // 只排除「长篇推荐语/书名」：目录里的章名常有二十多个字，不能按长度卡
                if (title.length() > 60) continue;
            } else {
                if (!pageIsBook && !isChapterTitle(title) && !rel && !firstAnchor) continue;
                if (!rel && !SITE_PATH.matcher(abs).find()
                        && !abs.startsWith(s.chapterUrl)
                        && !abs.startsWith(altDir(base) == null ? "@" : altDir(base))
                        && !isNumberedUrl(abs)) continue;
                // 目录里偶尔夹带「书名 / 类别 / 推荐」这类非章节页，标题是「第N章」的才一定收
                if (!isChapterTitle(title) && !rel && !abs.contains("/chapter")
                        && !(firstAnchor && pageIsBook) && !(hint != null && !hint.isEmpty()
                        && abs.startsWith(hint))) continue;
            }
            // 同书名不同地址的一串「xxx顶点 / xxxtxt下载」SEO 链接，不算章节；
            // 以及「书名」本身（书页链接），也不是章节
            String book = s.title == null ? "" : s.title.replaceAll("[《》\\s]", "");
            if (book.length() >= 2 && title.replaceAll("[\\s《》]", "").startsWith(book)
                    && !isChapterTitle(title)) continue;
            String flat = HtmlText.toText(title).replaceAll("[\\s《》]", "");
            String bookTitle = HtmlText.toText(s.title).replaceAll("[\\s《》]", "");
            if (!flat.isEmpty() && flat.equals(bookTitle) && !isChapterTitle(title)) continue;
            seen.add(abs);
            out.add(new Chapter(title, abs));
            if (out instanceof ChapterList) {
                ChapterList cl = (ChapterList) out;
                if (cl.anyDir.isEmpty()) cl.anyDir = dirOf(abs);
            }
        }
    }

    /**
     * 按「第 N 章 / 第 N 回」里的数字升序排。很多站把「最新章节」倒序挂在正文目录前，
     * 或者中文数字章节和阿拉伯数字章节分两块，直接按位置排会乱；按章节号排最稳。
     * 编号不足 80% 的（卷名/番外很多的）不排，交给原来的首尾方向判断。
     */
    private static List<Chapter> orderChapters(List<Chapter> chapters) {
        int n = chapters.size();
        if (n < 10) return chapters;
        // 1) 「最新章节/番外」块倒序挂在正文目录最前面时，先把它移到末尾并翻正，
        //    这样正文从第1章开始，新章接在最后一章后面。分「新篇/终篇」重新编号的
        //    书（章号会重复）也靠这一步，后面不再按章号全局排序。
        int firstOne = -1;
        for (int i = 0; i < n; i++) {
            Integer v = titleChapterNum(chapters.get(i).title);
            if (v != null && v == 1) { firstOne = i; break; }
        }
        List<Chapter> work = chapters;
        if (firstOne > 0 && firstOne < n / 2) {
            boolean prefixOk = true;
            int prefixNum = 0;
            int prev = Integer.MAX_VALUE;
            for (int i = 0; i < firstOne; i++) {
                Integer v = titleChapterNum(work.get(i).title);
                if (v == null) continue;
                if (v <= 1 || v > prev) { prefixOk = false; break; }
                prev = v;
                prefixNum++;
            }
            // 至少要有几章「最新章节」，否则可能只是「序章/楔子」这种正常开头
            if (prefixOk && prefixNum >= 3) {
                List<Chapter> pre = new ArrayList<>(work.subList(0, firstOne));
                java.util.Collections.reverse(pre);
                List<Chapter> out = new ArrayList<>(work.subList(firstOne, n));
                out.addAll(pre);
                work = out;
            }
        }
        // 2) 编号全局不重复（一篇到底）时，再按章节号排，合并中文数字/阿拉伯数字两块；
        //    「新篇 第1章」「终篇 第1章」这种重复编号的保持站点原顺序
        int numbered = 0;
        Set<Integer> nums = new HashSet<>();
        for (Chapter c : work) {
            Integer v = titleChapterNum(c.title);
            if (v != null) {
                numbered++;
                nums.add(v);
            }
        }
        if (numbered * 5 < n * 4) return work;
        if (nums.size() * 10 < numbered * 7) return work;
        // 没编号的（番外/请假/感言）跟随它前一个已编号章节，保证相对位置不乱
        final int[] keys = new int[n];
        int last = 0;
        for (int i = 0; i < n; i++) {
            Integer v = titleChapterNum(work.get(i).title);
            if (v != null) last = v;
            keys[i] = last;
        }
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        java.util.Arrays.sort(idx, new java.util.Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) {
                int d = Integer.compare(keys[a], keys[b]);
                return d != 0 ? d : Integer.compare(a, b);
            }
        });
        List<Chapter> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(work.get(idx[i]));
        return out;
    }

    /**
     * 最终排序：正常目录已正序；倒序目录整体反过来。
     * 只在「目录的整体方向」与标题序号矛盾、且第一章在本页时纠正，避免误伤。
     */
    private static List<Chapter> chapterOrder(List<Chapter> chapters, boolean mainReversed,
                                              List<Chapter> numbered) {
        if (numbered.size() < 10 || numbered.size() * 2 < chapters.size()) {
            // 没有章节编号的站点：只能按首尾对比判断
            List<Chapter> out = new ArrayList<>(chapters);
            if (isReversed(chapters)) java.util.Collections.reverse(out);
            return out;
        }
        // 找不到第一章（页面只挂最新章，或编号断在中间）时不能下结论，保持原样
        boolean hasFirst = false;
        int maxAt = -1, maxNum = -1;
        for (int i = 0; i < chapters.size(); i++) {
            Integer n = titleChapterNum(chapters.get(i).title);
            if (n == null) continue;
            if (n == 1) hasFirst = true;
            if (n > maxNum) { maxNum = n; maxAt = i; }
        }
        if (!hasFirst) return chapters;
        // 目录整体倒序：把整段反过来（无编号的「番外/感言」也会跟着到末尾）
        if (mainReversed) {
            List<Chapter> out = new ArrayList<>(chapters);
            java.util.Collections.reverse(out);
            return out;
        }
        // 标题用中文数字的站点会把「第一千两百三十八章」这类放在最前、和阿拉伯数字章节
        // 分成两块：最大编号出现在开头，说明两块倒序相接，整段反过来才是章序
        if (maxAt > 0 && maxAt < chapters.size() / 4) {
            List<Chapter> out = new ArrayList<>(chapters);
            java.util.Collections.reverse(out);
            return out;
        }
        return chapters;
    }

    private static boolean isTitleAscending(List<Chapter> list) {
        int prev = -1, ups = 0, drops = 0;
        for (Chapter c : list) {
            Integer n = titleChapterNum(c.title);
            if (n == null) continue;
            if (prev >= 0) {
                if (n > prev) ups++;
                else if (n < prev) drops++;
            }
            prev = n;
            if (ups + drops >= 8) break;
        }
        return ups >= 3 && ups > drops * 2;
    }

    /** 目录倒序时，开头是最新章节、结尾是第一章：对比首尾几章判断。 */
    private static boolean isReversed(List<Chapter> chapters) {
        int n = chapters.size();
        if (n < 4) return false;
        int k = Math.min(3, n / 3);
        int head = 0, tail = 0, headFirst = 0, tailFirst = 0;
        for (int i = 0; i < k; i++) {
            int a = chapterOrder(chapters.get(i).title);
            int b = chapterOrder(chapters.get(n - 1 - i).title);
            if (a > 1) head++;
            if (b > 1) tail++;
            if (a == 1) headFirst++;
            if (b == 1) tailFirst++;
        }
        if (tailFirst > 0 && headFirst == 0) return true;
        int a = chapterOrder(chapters.get(0).title);
        int b = chapterOrder(chapters.get(n - 1).title);
        return a > 1 && b > 1 && b < a;
    }

    /** 从「第123章 / 第12节 / 第一百零二章」里取序号，取不到返回 -1。 */
    private static int chapterOrder(String title) {
        if (title == null) return -1;
        Matcher m = Pattern.compile("第\\s*([0-9]+)\\s*[章节回卷话]").matcher(title);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        Matcher c = Pattern.compile("第\\s*([一二三四五六七八九十百千万零两〇]+)\\s*[章节回卷话]")
                .matcher(title);
        if (c.find()) {
            String cn = c.group(1);
            int total = 0;
            int num = 0;
            java.util.Map<Character, Integer> digits = new java.util.HashMap<>();
            digits.put('一', 1); digits.put('二', 2); digits.put('两', 2); digits.put('三', 3);
            digits.put('四', 4); digits.put('五', 5); digits.put('六', 6); digits.put('七', 7);
            digits.put('八', 8); digits.put('九', 9); digits.put('〇', 0); digits.put('零', 0);
            for (char ch : cn.toCharArray()) {
                Integer d = digits.get(ch);
                if (d != null) { num = d; continue; }
                int unit = ch == '十' ? 10 : ch == '百' ? 100 : ch == '千' ? 1000
                        : ch == '万' ? 10000 : 0;
                if (unit == 10000) { total = (total + num) * 10000; num = 0; continue; }
                if (unit > 0) { total += (num == 0 ? 1 : num) * unit; num = 0; }
            }
            return total + num;
        }
        return -1;
    }

    /** 章节地址是否属于同一本（同一目录分组，或都在 mainDir 下）。 */
    private static boolean sameBook(String mainDir, String url) {
        if (url.startsWith(mainDir)) return true;
        // 外站广告域名（biquge12）和书页主机是同一套路径，只看路径
        String mp = pathOf(mainDir + "x.html");
        String up = pathOf(url);
        if (mp != null && up != null) {
            String mroot = mp.endsWith("/") ? mp : mp.substring(0, mp.lastIndexOf('/') + 1);
            if (up.startsWith(mroot) && !up.equals(mroot)) return true;
        }
        String g = chapterGroup(url);
        String m = chapterGroup(mainDir + "x.html");
        return g != null && g.equals(m);
    }

    private static String mainChapterDir(List<Chapter> chapters) {
        Map<String, Integer> count = new HashMap<>();
        for (Chapter c : chapters) {
            String dir = dirOf(c.url);
            String host = hostOf(c.url);
            String key = host + "@" + dir;
            count.merge(key, 1, Integer::sum);
        }
        // 目录分页和书页目录是同一个地址，取章数最多的
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, Integer> e : count.entrySet()) {
            if (e.getValue() > bestN) { bestN = e.getValue(); best = e.getKey(); }
        }
        if (best == null || bestN < 3) return null;
        return best.substring(best.indexOf('@') + 1);
    }

    /**
     * 章节页地址分组后最多的一批（书目录）。/558/558579/101.html 这种要按
     * 「主机 + 书号路径第一段」归组（/558/558579/ 或 /5/），不能只取最后一个 / 之前。
     */
    private static String bestGroup(List<Chapter> chapters) {
        Map<String, Integer> count = new HashMap<>();
        Map<String, Integer> len = new HashMap<>();
        for (Chapter c : chapters) {
            String key = chapterGroup(c.url);
            if (key == null) continue;
            count.merge(key, 1, Integer::sum);
        }
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, Integer> e : count.entrySet()) {
            if (e.getValue() > bestN) { bestN = e.getValue(); best = e.getKey(); }
        }
        if (best == null || bestN < 3) return null;
        return best;
    }

    /** 书页地址所在的「书根分组」：/558/558579/ → /558/558579/，/b/46945/x.html → /b/46945/。 */
    private static String bookGroupOf(String bookUrl) {
        try {
            String host = new URL(bookUrl).getHost();
            String path = new URL(bookUrl).getPath();
            String[] segs = path.replaceAll("^/+", "").split("/");
            java.util.List<String> parts = new ArrayList<>();
            for (String p : segs) if (!p.isEmpty()) parts.add(p);
            if (!parts.isEmpty() && parts.get(parts.size() - 1).matches(".*[.]s?html?$")) {
                parts.remove(parts.size() - 1);
            }
            // 目录分页 /558/558579/2/ 的尾段页码不属于书根；单独 /5 这种书号要保留
            if (parts.size() >= 3 && parts.get(parts.size() - 1).matches("[0-9]{1,3}")) {
                parts.remove(parts.size() - 1);
            }
            if (parts.isEmpty()) return null;
            return "https://" + host + "/" + String.join("/", parts) + "/";
        } catch (Exception e) {
            return null;
        }
    }

    /** 章节地址归组：/558/558579/101.html → https://host/558/558579/。书根 /5 时就是 /5/。 */
    private static String chapterBook(String url, String bookUrl) {
        String g = chapterGroup(url);
        if (g == null) return null;
        // 书页地址推出本书目录（/558/558579/1910.html → /558/558579/；/b/46945/x.html → /b/46945/）
        String bd = bookGroupOf(bookUrl);
        if (g.equals(bookGroupOf(bookUrl))) return g;
        if (bd != null && g.equals(bd)) return bd;
        // 同主机、同上级目录下的两位/三位数字目录，是本书的目录分页（不是章节）
        String root = bookRoot(bookUrl);
        if (root != null && g.startsWith(root) && g.equals(root)) return root;
        return g;
    }

    /** 章节地址归组：/558/558579/101.html → https://host/558/558579/。 */
    private static String chapterGroup(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost();
            String path = u.getPath() == null ? "/" : u.getPath();
            String[] segs = path.split("/");
            java.util.List<String> parts = new ArrayList<>();
            for (String p : segs) if (!p.isEmpty()) parts.add(p);
            if (parts.isEmpty()) return null;
            // 最后一段是章节页（章节号 / 数字.html / 哈希.html）时，它前面才是书根；
            // 这样 /5/2077 → /5/，/558/558579/1910.html → /558/558579/，
            // /b/46945/bdba3dad085a6.html → /b/46945/
            String last = parts.get(parts.size() - 1);
            boolean leaf = last.matches("(?i)[0-9]{1,9}(?:[._-][0-9]{1,3})?[.]s?html?")
                    || last.matches("[0-9]{1,9}")
                    || last.matches("(?i)[0-9a-f]{8,}[.]s?html?");
            if (leaf && parts.size() > 1) {
                parts.remove(parts.size() - 1);
            }
            return "https://" + host + "/" + String.join("/", parts) + "/";
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean pathMatches(String path, String abs, String hint) {
        // 书页地址本身就是书根（/5、/n/46967.html）时，凡是同一站点的章节链接都算本书
        return true;
    }

    private static String hostOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isChapterTitle(String title) {
        if (title.length() > 80) return false;
        return CHAPTER_MARK.matcher(title).find();
    }

    private static boolean isNavTitle(String title) {
        String[] nav = {"上一章", "下一章", "目录", "返回目录", "加入书签", "首页",
                "书架", "上一页", "下一页", "章节目录", "查看更多", "开始阅读", "TXT下载",
                "回目录", "收藏本书", "加入书架", "最新章节", "全部章节", "免费阅读"};
        for (String n : nav) {
            if (title.contains(n)) return true;
        }
        return false;
    }

    private static String findDirectoryLink(String html, String pageUrl) {
        Matcher a = LINK_TAG.matcher(html);
        while (a.find()) {
            String title = HtmlText.toText(a.group(2)).trim();
            if (!title.contains("目录")) continue;
            String href = attr(a.group(1), ATTR_HREF);
            if (href.isEmpty() || href.startsWith("javascript") || href.startsWith("#")) {
                continue;
            }
            return absolute(pageUrl, href);
        }
        return null;
    }

    private static String bookPath(String bookUrl) {
        Matcher m = Pattern.compile("https?://[^/]+(/\\d+_\\d+/).*").matcher(bookUrl);
        if (m.matches()) return m.group(1);
        return "/";
    }

    /** 供阅读页按需抓单章正文（后台还没轮到这一章时也能先读）。 */
    public static String fetchChapterText(String url) throws Exception {
        return fetchChapter(new Chapter("", url));
    }

    private static String fetchChapter(Chapter ch) throws Exception {
        if (is20zw(ch.url)) return fetch20zwChapter(ch.url);
        return fetchPagedChapter(ch.url);
    }

    /** 「本节未完 / 点击下一页」等标记：只有出现这些才去拼下一页。 */
    private static final Pattern PAGE_HINT = Pattern.compile(
            "本章未完|本节未完|请点击下一页继续|下一页继续阅读|点击下一页|未完待续\\s*请点击|分页|com/p/|第\\s*\\d+\\s*/\\s*\\d+\\s*页");

    /**
     * 部分站点一章拆成多页（例如 bqquge 的 /5/4343364-2、piquge 的 1910_2.html、
     * biquge.icu 的 /8165/2.html）。顺着正文后面的「下一页」把整章拼起来，
     * 只在链接仍属于同一章（KEY 前缀相同）时才继续，避免误抓下一章。
     */
    private static String fetchPagedChapter(String url) throws Exception {
        String key = pageKey(url);
        Set<String> seen = new HashSet<>();
        StringBuilder all = new StringBuilder();
        String pageUrl = url;
        for (int page = 0; page < 12; page++) {
            String html = fetch(pageUrl);
            if (html == null || html.isEmpty()) break;
            String body = extractBody(html);
            if (body != null && !body.isEmpty()) {
                if (all.length() > 0) all.append('\n');
                all.append(body);
            } else if (all.length() == 0 && page > 0) {
                break;
            }
            String next = nextPageUrl(html, pageUrl);
            if (next == null || seen.contains(next)) break;
            if (!pageKey(next).startsWith(key)) break;
            // 章节里出现「本节未完，点击下一页」说明正文确实被拆页；
            // 否则「下一页」是翻到下一章，不跟。前一页页头出现「上一页」也视为分页。
            boolean paged = PAGE_HINT.matcher(body == null ? "" : body).find()
                    || (page > 0) || hasPrevPageLink(html);
            if (!paged) break;
            seen.add(next);
            pageUrl = next;
            sleepQuietly(60);
        }
        String text = all.toString().trim();
        if (text.isEmpty()) throw new IOException("页面没有正文");
        return text;
    }

    private static final Pattern PREV_PAGE = Pattern.compile(
            "(?is)<a\\s+[^>]*>\\s*(?:<[^>]+>\\s*)*(?:上一页)\\s*(?:<[^>]+>\\s*)*</a\\s*>");

    private static boolean hasPrevPageLink(String html) {
        Matcher m = PREV_PAGE.matcher(html);
        return m.find() && m.start() < html.length();
    }

    /** 章节分页链接的归一键：去掉页码后缀，只留「书 + 章」。 */
    private static String pageKey(String url) {
        try {
            URL u = new URL(url);
            String path = u.getPath().toLowerCase(Locale.ROOT);
            path = path.replaceAll("(_\\d+|/\\d+)\\.s?html?$", "/");
            return u.getHost() + path;
        } catch (Exception e) {
            return url;
        }
    }

    private static final Pattern NEXT_PAGE = Pattern.compile(
            "(?is)<a\\s+([^>]*)>\\s*(?:<[^>]+>\\s*)*(?:下一页|下页)\\s*(?:<[^>]+>\\s*)*</a\\s*>");

    private static String nextPageUrl(String html, String base) {
        Matcher m = NEXT_PAGE.matcher(html);
        if (m.find()) {
            String href = attr(m.group(1), ATTR_HREF);
            if (!href.isEmpty() && !href.startsWith("javascript") && !href.startsWith("#")) {
                return absolute(base, href);
            }
        }
        return null;
    }

    private static boolean is20zw(String url) {
        try {
            String host = new URL(url).getHost();
            return host != null && host.toLowerCase(Locale.ROOT).endsWith("20zw.com");
        } catch (Exception e) {
            return false;
        }
    }

    /** 并发下载所有章节，返回按顺序排列的正文。 */
    public static List<TextBook.Section> download(Source src, final Progress progress)
            throws Exception {
        final int total = src.chapters.size();
        if (total == 0) throw new IOException("没有可下载的章节");
        final TextBook.Section[] arr = new TextBook.Section[total];
        final AtomicInteger done = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            final int index = i;
            final Chapter ch = src.chapters.get(i);
            futures.add(pool.submit(new Runnable() {
                @Override public void run() {
                    String text;
                    try {
                        text = fetchChapter(ch);
                    } catch (Exception e) {
                        text = "【本章抓取失败：" + e.getMessage() + "】";
                    }
                    arr[index] = new TextBook.Section(ch.title, text);
                    sleepQuietly(120);
                    int d = done.incrementAndGet();
                    if (progress != null) progress.onProgress(d, total, ch.title);
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get(45, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        try {
            pool.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }

        // 并发抓取偶尔会被站点限流，失败的章节顺序重试一轮
        for (int pass = 0; pass < 2; pass++) {
            boolean any = false;
            for (int i = 0; i < total; i++) {
                if (!isBadSection(arr[i])) continue;
                any = true;
                Chapter ch = src.chapters.get(i);
                try {
                    arr[i] = new TextBook.Section(ch.title, fetchChapter(ch));
                } catch (Exception e) {
                    if (arr[i] == null || arr[i].body == null
                            || arr[i].body.isEmpty()) {
                        arr[i] = new TextBook.Section(ch.title,
                                "【本章抓取失败：" + e.getMessage() + "】");
                    }
                }
                sleepQuietly(350);
            }
            if (!any) break;
        }

        List<TextBook.Section> out = new ArrayList<>();
        for (TextBook.Section s : arr) {
            if (s != null && s.body != null && !s.body.trim().isEmpty()) out.add(s);
        }
        if (out.isEmpty()) throw new IOException("没有抓到正文");
        return out;
    }

    private static boolean isBadSection(TextBook.Section s) {
        return s == null || s.body == null || s.body.trim().length() < 30
                || s.body.startsWith("【本章抓取失败");
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** 广告 / 站点导航行，抓正文时顺手去掉。 */
    private static final String[] JUNK_LINES = {
            "笔趣阁", "请记住本站", "最快更新", "手机版阅读网址", "章节错误",
            "加入书签", "上一章", "下一章", "返回目录", "本章未完", "点击下一页",
            "最新网址", "首发域名", "无弹窗", "全文阅读", "求收藏", "求推荐票",
            "本站所有小说", "转载作品", "网友上传"};

    private static String extractChapter(String html) throws IOException {
        String text = extractBody(html);
        if (text == null) throw new IOException("页面没有正文");
        return text;
    }

    /** 正文容器：常见站点的 id / class 组合，按顺序找第一个能出正文的。 */
    private static final String[][] BODY_MARKERS = {
            {"id=\"content\""}, {"id='content'"}, {"class=\"content\""},
            {"id=\"chaptercontent\""}, {"id=\"chapterContent\""}, {"id=\"tts-content\""},
            {"class=\"read-section\""}, {"class=\"con\""},
            {"class=\"read-content\""}, {"id=\"booktxt\""}, {"class=\"showtxt\""},
            {"id=\"htmlContent\""}, {"class=\"yd_text2\""},
    };

    private static String extractBody(String html) {
        for (String[] marker : BODY_MARKERS) {
            int idx = html.indexOf(marker[0]);
            if (idx < 0) continue;
            int start = html.indexOf('>', idx);
            if (start < 0) continue;
            int end = endOfBlock(html, start + 1);
            String text = cleanBodyText(HtmlText.toText(html.substring(start + 1, end)));
            if (text != null && text.length() >= 20) return text;
        }
        return null;
    }

    private static String cleanBodyText(String text) {
        if (text == null) return null;
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (isJunk(t)) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        String clean = out.toString();
        return clean.trim().isEmpty() ? null : clean;
    }

    /** 找到与正文开头配对的结束标签（div / article / section），避免嵌套被截断。 */
    private static int endOfBlock(String html, int from) {
        String s = html.toLowerCase(Locale.ROOT);
        int best = -1;
        String bestTag = null;
        // 逐个候选容器计算层级；最先结束的就是正文块
        for (String tag : new String[]{"div", "article", "section"}) {
            int close = matchingClose(s, tag, from);
            if (close < 0) continue;
            if (best < 0 || close < best) {
                best = close;
                bestTag = tag;
            }
        }
        return best < 0 ? html.length() : best;
    }

    private static int matchingClose(String s, String tag, int from) {
        String open = "<" + tag;
        String close = "</" + tag;
        int depth = 1;
        int i = from;
        while (i < s.length()) {
            int o = s.indexOf(open, i);
            int c = s.indexOf(close, i);
            if (c < 0) return -1;
            if (o >= 0 && o < c) {
                depth++;
                i = o + open.length();
            } else {
                depth--;
                if (depth == 0) return c;
                i = c + close.length();
            }
        }
        return -1;
    }

    /** 找到与正文开头配对的 </div>，避免正文里嵌套 div 时被截断。 */
    private static int endOfDiv(String html, int from) {
        String s = html.toLowerCase(Locale.ROOT);
        int depth = 1;
        int i = from;
        while (i < s.length()) {
            int open = s.indexOf("<div", i);
            int close = s.indexOf("</div", i);
            if (close < 0) return html.length();
            if (open >= 0 && open < close) {
                depth++;
                i = open + 4;
            } else {
                depth--;
                if (depth == 0) return close;
                i = close + 5;
            }
        }
        return html.length();
    }

    private static boolean isJunk(String line) {
        if (line.length() > 60) return false;
        for (String j : JUNK_LINES) {
            if (line.contains(j)) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- 网络

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        String host = new URL(url).getHost();
        String cookie = COOKIES.get(host);
        if (cookie != null && !cookie.isEmpty()) {
            c.setRequestProperty("Cookie", cookie);
        }
        return c;
    }

    /** 部分站点第一次会返回 403 + Set-Cookie，带上 Cookie 重试即可。 */
    private static String fetch(String url) throws Exception {
        Exception last = null;
        String host = new URL(url).getHost();
        for (int attempt = 0; attempt < 4; attempt++) {
            // 不少镜像站第一次访问只下发 Cookie 并返回一个跳转页，拿到 Cookie 后再抓一次
            if (attempt > 0) Thread.sleep(400L * attempt);
            HttpURLConnection c = open(url);
            String location = null;
            try {
                int code = c.getResponseCode();
                String setCookie = setCookies(c);
                if (!setCookie.isEmpty()) {
                    String old = COOKIES.get(host);
                    COOKIES.put(host, old == null || old.isEmpty()
                            ? setCookie : old + "; " + setCookie);
                }
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String text = decode(readAll(in), c.getContentType());
                if (code == 200) {
                    // 拦截页只有几百字节，正文页里偶尔也会出现 window.location.href
                    boolean challenge = text.length() < 1500
                            && text.contains("window.location.href");
                    if (!challenge) return text;
                    location = jsRedirect(text);
                } else if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    if (loc != null && !loc.isEmpty()) location = absolute(url, loc);
                }
                last = new IOException("HTTP " + code);
            } finally {
                c.disconnect();
            }
            if (location != null && !location.isEmpty() && attempt == 0) {
                url = location;
                host = new URL(url).getHost();
            }
        }
        throw last == null ? new IOException("抓取失败") : last;
    }

    /** 拦截页里的 window.location.href = "/3_3086/"。 */
    private static String jsRedirect(String html) {
        Matcher m = Pattern.compile(
                "window\\.location(?:\\.href)?\\s*=\\s*[\"']([^\"']+)[\"']").matcher(html);
        return m.find() ? m.group(1) : null;
    }

    private static String setCookies(HttpURLConnection c) {
        StringBuilder sb = new StringBuilder();
        Map<String, List<String>> headers = c.getHeaderFields();
        if (headers == null) return "";
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String v : e.getValue()) {
                if (v == null) continue;
                int semi = v.indexOf(';');
                String pair = semi > 0 ? v.substring(0, semi) : v;
                pair = pair.trim();
                if (pair.isEmpty() || pair.toLowerCase(Locale.ROOT).startsWith("path=")) continue;
                if (sb.length() > 0) sb.append("; ");
                sb.append(pair);
            }
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                if (total > 6 * 1024 * 1024) break;
            }
        } finally {
            in.close();
        }
        return out.toByteArray();
    }

    private static String decode(byte[] body, String contentType) {
        String charset = null;
        String head = new String(body, 0, Math.min(body.length, 8192),
                StandardCharsets.ISO_8859_1);
        Matcher m = CHARSET.matcher(head);
        if (m.find()) charset = m.group(1);
        if (charset == null && contentType != null) {
            Matcher c = CHARSET.matcher(contentType);
            if (c.find()) charset = c.group(1);
        }
        if (charset == null) charset = "utf-8";
        charset = charset.toLowerCase(Locale.ROOT);
        try {
            if (charset.startsWith("gb") || charset.contains("gb2312")
                    || charset.contains("gbk")) {
                return new String(body, "GBK");
            }
            return new String(body, "UTF-8");
        } catch (Exception e) {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    // ---------------------------------------------------------------- 解析工具

    private static String meta(String html, String property) {
        Matcher tags = META_TAG.matcher(html);
        while (tags.find()) {
            String tag = tags.group();
            if (tag.toLowerCase(Locale.ROOT).contains(property.toLowerCase(Locale.ROOT))) {
                Matcher content = Pattern.compile(
                        "(?is)content\\s*=\\s*[\"']([^\"']*)[\"']").matcher(tag);
                if (content.find()) return content.group(1);
            }
        }
        return "";
    }

    /** 书页封面：优先 og:novel:image / og:image，过滤掉数字宽度这类误匹配。 */
    private static String metaImage(String html, String base) {
        String cover = meta(html, "og:novel:image");
        if (cover.isEmpty()) cover = meta(html, "og:image:secure_url");
        if (cover.isEmpty()) cover = meta(html, "og:image");
        if (cover.isEmpty() || cover.matches("\\d+")) return "";
        return absolute(base, unescape(cover));
    }

    private static String attr(String attrs, Pattern p) {
        Matcher m = p.matcher(attrs);
        return m.find() ? m.group(1) : "";
    }

    private static String absolute(String base, String href) {
        try {
            return new URL(new URL(base), href).toString();
        } catch (Exception e) {
            return href;
        }
    }

    private static String unescape(String s) {
        if (s == null) return "";
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
