package com.vicsee.fanqiereader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 番茄网页接口（免签名）：目录 + 章节 SSR 正文 + 找书 / 相似推荐。 */
public class Api {

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final String DIR_URL =
            "https://fanqienovel.com/api/reader/directory/detail?bookId=";
    private static final String READER_URL = "https://fanqienovel.com/reader/";
    private static final String STATE_MARK = "window.__INITIAL_STATE__=";

    public static class Chapter {
        public String itemId;
        public String title;
        public int order;
        public boolean locked;
    }

    public static class Book {
        public String bookId;
        public String bookName = "";
        public final List<Chapter> chapters = new ArrayList<>();
    }

    public static class Content {
        public String title = "";
        public String text = "";
        public int wordNumber;
        public boolean trial;
    }

    public static class BookInfo {
        public String bookId = "";
        public String bookName = "";
        public String author = "";
        public String abstractText = "";
        public final List<String> tags = new ArrayList<>();
        public final List<Integer> tagIds = new ArrayList<>();
        public long wordNumber;
        public long readCount;
        public String creationStatus = "";
        public String lastChapter = "";
        public String category = "";
        public String gender = "";   // 1=男频 0=女频 2=出版（官方字段）
        public String reason = "";   // 推荐来源，如「猜你喜欢」，仅推荐页使用
        public int overlap;   // 与源书的标签重合数，仅用于排序
        /** 多书源：来源 id（空 / fanqie 表示番茄） */
        public String sourceId = "";
        /** 多书源：来源内的书籍地址（番茄为空） */
        public String bookUrl = "";
        /** 封面地址，目前只在书源里用到 */
        public String coverUrl = "";
    }

    private static HttpURLConnection open(String url) throws IOException {
        return open(url, 15000, 20000);
    }

    private static HttpURLConnection open(String url, int connectMs, int readMs)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Referer", "https://fanqienovel.com/");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        return c;
    }

    private static String get(String url) throws IOException {
        return get(url, 15000, 20000);
    }

    private static String get(String url, int connectMs, int readMs) throws IOException {
        HttpURLConnection c = open(url, connectMs, readMs);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            }
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    public static Book directory(String bookId) throws Exception {
        return directory(bookId, 15000, 20000);
    }

    /** 指定超时的目录请求，用于启动检测 / 书架更新等不能久等的场景。 */
    public static Book directory(String bookId, int connectMs, int readMs) throws Exception {
        JSONObject root = new JSONObject(get(DIR_URL + bookId, connectMs, readMs));
        if (root.optInt("code", -1) != 0) {
            throw new IOException("目录接口返回 code=" + root.optInt("code"));
        }
        Book book = new Book();
        book.bookId = bookId;
        JSONArray volumes = root.getJSONObject("data")
                .optJSONArray("chapterListWithVolume");
        if (volumes == null) throw new IOException("目录为空");

        int fallbackOrder = 1;
        for (int i = 0; i < volumes.length(); i++) {
            JSONArray vol = volumes.optJSONArray(i);
            if (vol == null) continue;
            for (int j = 0; j < vol.length(); j++) {
                JSONObject ch = vol.optJSONObject(j);
                if (ch == null) continue;
                Chapter c = new Chapter();
                c.itemId = ch.optString("itemId");
                c.title = ch.optString("title");
                c.order = ch.optInt("realChapterOrder", fallbackOrder);
                c.locked = ch.optBoolean("isChapterLock", false);
                if (c.itemId.isEmpty()) continue;
                book.chapters.add(c);
                fallbackOrder = c.order + 1;
            }
        }
        if (book.chapters.isEmpty()) throw new IOException("目录为空");
        return book;
    }

    /** 从任意一章的 SSR 页面里取书名。 */
    public static String bookName(String itemId) throws Exception {
        JSONObject cd = chapterData(itemId);
        return cd.optString("bookName", "");
    }

    private static JSONObject chapterData(String itemId) throws Exception {
        String page = get(READER_URL + itemId);
        int i = page.indexOf(STATE_MARK);
        if (i < 0) throw new IOException("页面结构变了");
        JSONObject state = new JSONObject(page.substring(i + STATE_MARK.length()));
        return state.getJSONObject("reader").getJSONObject("chapterData");
    }

    public static Content chapter(String itemId, PuaDecoder decoder) throws Exception {
        JSONObject cd = chapterData(itemId);
        Content c = new Content();
        c.title = cd.optString("title", "");
        c.wordNumber = cd.optInt("chapterWordNumber", 0);
        String html = cd.optString("content", "");
        String text = HtmlText.toText(html);
        text = decoder.decode(text);
        if (!c.title.isEmpty() && text.startsWith(c.title)) {
            text = text.substring(c.title.length()).trim();
        }
        c.text = text;
        // 标称字数是约数，低于 90% 视为只拿到试读片段
        c.trial = c.wordNumber > 0 && text.length() < c.wordNumber * 0.9;
        return c;
    }

    // ------------------------------------------------------------ 书籍详情 / 搜索 / 相似

    private static final String INFO_URL = "https://fanqienovel.com/api/book/info?bookId=";
    private static final String LIB_URL = "https://fanqienovel.com/api/library/book_list";
    private static final String LIB_PAGE_URL =
            "https://fanqienovel.com/api/author/library/book_list/v0/";

    /** 取书籍详情：书名、作者、分类标签、字数、阅读量。 */
    public static BookInfo bookInfo(String bookId) throws Exception {
        JSONObject root = new JSONObject(get(INFO_URL + bookId));
        JSONObject data = root.optJSONObject("data");
        if (data == null || data.optString("bookName").isEmpty()) {
            throw new IOException("取不到书籍信息");
        }
        BookInfo info = new BookInfo();
        info.bookId = data.optString("bookId", bookId);
        info.bookName = data.optString("bookName");
        info.author = data.optString("authorName", data.optString("author"));
        info.abstractText = data.optString("abstract").trim();
        info.wordNumber = parseLong(data.optString("wordNumber"));
        info.readCount = parseLong(data.optString("readCount"));
        info.creationStatus = data.optString("creationStatus");
        info.lastChapter = data.optString("lastChapterTitle");
        info.category = data.optString("category");
        info.coverUrl = data.optString("thumbUrl", data.optString("thumbUri", ""));

        // 主分类 / 主题标签（Dim=10）优先，玄幻、穿越这类大类放后面
        List<JSONObject> main = new ArrayList<>();
        List<JSONObject> theme = new ArrayList<>();
        List<JSONObject> other = new ArrayList<>();
        try {
            JSONArray cats = new JSONArray(data.optString("categoryV2", "[]"));
            for (int i = 0; i < cats.length(); i++) {
                JSONObject c = cats.optJSONObject(i);
                if (c == null) continue;
                if (c.optBoolean("MainCategory", false)) main.add(c);
                else if (c.optInt("Dim", -1) == 10) theme.add(c);
                else other.add(c);
            }
        } catch (Exception ignored) {
        }
        addTags(info, main);
        addTags(info, theme);
        addTags(info, other);
        if (info.category.isEmpty() && !info.tags.isEmpty()) {
            info.category = info.tags.get(0);
        }
        return info;
    }

    private static void addTags(BookInfo info, List<JSONObject> group) {
        for (JSONObject c : group) {
            String name = c.optString("Name");
            if (!name.isEmpty()) info.tags.add(name);
            int id = c.optInt("ObjectId", 0);
            if (id > 0) info.tagIds.add(id);
        }
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v.replace(",", "").trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** 番茄站内搜索（经常被 bdturing 滑块拦截，能通就用）。 */
    private static List<String> searchFanqie(String keyword) throws Exception {
        String url = "https://fanqienovel.com/api/author/search/search_book/v1?query_word="
                + URLEncoder.encode(keyword, "UTF-8")
                + "&app_id=2503&offset=0&limit=20";
        String body = get(url);
        if (body.isEmpty()) throw new IOException("番茄搜索被风控");
        JSONObject root = new JSONObject(body);
        if (root.optInt("code", -1) != 0) {
            throw new IOException(root.optString("message", "番茄搜索失败"));
        }
        List<String> ids = new ArrayList<>();
        JSONObject data = root.optJSONObject("data");
        JSONArray rows = data == null ? null : data.optJSONArray("search_book_data_list");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                String id = rows.optJSONObject(i).optString("book_id");
                if (!id.isEmpty() && !ids.contains(id)) ids.add(id);
            }
        }
        return ids;
    }

    /** 用必应索引搜站内页面，绕开番茄被滑块拦住的搜索接口。 */
    private static List<String> searchBing(String keyword) throws Exception {
        return searchIndex("https://www.bing.com/search?format=rss&q="
                + URLEncoder.encode("site:fanqienovel.com/page " + keyword, "UTF-8")
                + "&setlang=zh-CN&count=30", "page");
    }

    /** 头条搜索也收录番茄书页，对新书通常比必应快。 */
    private static List<String> searchToutiao(String keyword) throws Exception {
        return searchIndex("https://so.toutiao.com/search?keyword="
                + URLEncoder.encode(keyword, "UTF-8"), "page|reader");
    }

    /** 360 搜索的站内结果，作为必应 / 头条的补充。 */
    private static List<String> search360(String keyword) throws Exception {
        return searchIndex("https://www.so.com/s?q="
                + URLEncoder.encode("site:fanqienovel.com " + keyword, "UTF-8"),
                "page|reader");
    }

    /** 从搜索引擎结果里抽出番茄书号；kinds 是 page / reader 的匹配分支。 */
    private static List<String> searchIndex(String url, String kinds) throws Exception {
        String body = getExternal(url);
        Pattern p = Pattern.compile("fanqienovel\\.com/(?:" + kinds + ")/(\\d{6,})");
        Matcher m = p.matcher(body);
        List<String> ids = new ArrayList<>();
        while (m.find()) {
            String id = m.group(1);
            if (!ids.contains(id)) ids.add(id);
            if (ids.size() >= 20) break;
        }
        return ids;
    }

    /** 搜索引擎请求：不带番茄 Referer，避免被对方当成盗链。 */
    private static String getExternal(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            }
        } finally {
            c.disconnect();
        }
    }

    /** 短关键词的搜索建议，用来补全书名（「挖矿」→「挖矿成神」）。 */
    private static List<String> bingSuggest(String keyword) {
        List<String> out = new ArrayList<>();
        try {
            String body = get("https://api.bing.com/osjson.aspx?query="
                    + URLEncoder.encode(keyword, "UTF-8"));
            JSONArray arr = new JSONArray(body);
            JSONArray words = arr.optJSONArray(1);
            if (words != null) {
                for (int i = 0; i < words.length() && out.size() < 6; i++) {
                    String w = words.optString(i);
                    if (!w.isEmpty() && !out.contains(w)) out.add(w);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 原词 + 按标点拆出的主标题 / 副标题。 */
    private static List<String> queryVariants(String keyword) {
        List<String> out = new ArrayList<>();
        out.add(keyword);
        for (String part : keyword.split("[：:，,、|/]+")) {
            part = part.trim();
            if (part.length() >= 3 && !out.contains(part)) out.add(part);
        }
        return out;
    }

    /** 书名里常见的同音 / 形近手误，搜索时补一个变体。 */
    private static final Map<Character, Character> CHAR_VARIANTS = new HashMap<>();
    static {
        String pairs = "筑铸 铸筑 诛珠 珠诛 萧箫 箫萧 辰晨 晨辰 尘晨 凌菱 菱凌 "
                + "霄宵 宵霄 澜兰 兰澜 瑶遥 遥瑶 嫣焉 焉嫣 锋峰 峰锋 彦颜 颜彦 漫慢 慢漫";
        for (String p : pairs.split(" ")) {
            CHAR_VARIANTS.put(p.charAt(0), p.charAt(1));
        }
    }

    private static List<String> typoVariants(String text, int limit) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < text.length(); i++) {
            Character alt = CHAR_VARIANTS.get(text.charAt(i));
            if (alt == null) continue;
            String cand = text.substring(0, i) + alt + text.substring(i + 1);
            if (!cand.equals(text) && !out.contains(cand)) {
                out.add(cand);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    private static String normTitle(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s：:，,。！!？?、·\\-—_（）()《》\"'“”‘’~～]+", "")
                .toLowerCase();
    }

    /** 书名与搜索词的相似度：最长公共子串占比为主，包含关系加分。 */
    private static double titleScore(String query, String title) {
        String q = normTitle(query);
        String t = normTitle(title);
        if (q.isEmpty() || t.isEmpty()) return 0;
        if (q.equals(t)) return 100;
        int best = 0;
        int[] prev = new int[t.length() + 1];
        for (int i = 1; i <= q.length(); i++) {
            int[] cur = new int[t.length() + 1];
            char qi = q.charAt(i - 1);
            for (int j = 1; j <= t.length(); j++) {
                if (qi == t.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > best) best = cur[j];
                }
            }
            prev = cur;
        }
        double score = 60.0 * best / q.length();
        if (t.contains(q)) {
            score += 10.0 * q.length() / t.length();
        } else if (q.contains(t)) {
            score += 10.0 * t.length() / q.length();
        }
        return score;
    }

    /** 按书名搜索，返回书籍详情列表。 */
    public static List<BookInfo> searchBooks(String keyword, PuaDecoder decoder) throws Exception {
        final String query = keyword.trim();
        List<String> ids = new ArrayList<>();
        try {
            ids.addAll(searchFanqie(query));
        } catch (Exception ignored) {
        }

        // 站内搜索被风控或结果太少时，用多个搜索引擎 + 搜索建议补齐
        if (ids.size() < 3) {
            List<String> queries = queryVariants(query);
            int base = queries.size();
            for (int i = 0; i < base; i++) {
                for (String v : typoVariants(queries.get(i), 2)) {
                    if (!queries.contains(v)) queries.add(v);
                }
            }
            for (String w : bingSuggest(query)) {
                if (!queries.contains(w)) queries.add(w);
            }
            if (queries.size() > 6) queries = new ArrayList<>(queries.subList(0, 6));

            List<Callable<List<String>>> tasks = new ArrayList<>();
            for (final String q : queries) {
                tasks.add(new Callable<List<String>>() {
                    @Override public List<String> call() throws Exception {
                        return searchBing(q);
                    }
                });
                tasks.add(new Callable<List<String>>() {
                    @Override public List<String> call() throws Exception {
                        return searchToutiao(q);
                    }
                });
                tasks.add(new Callable<List<String>>() {
                    @Override public List<String> call() throws Exception {
                        return search360(q);
                    }
                });
            }
            ExecutorService pool = Executors.newFixedThreadPool(
                    Math.min(10, Math.max(1, tasks.size())));
            List<Future<List<String>>> futures = new ArrayList<>();
            for (Callable<List<String>> t : tasks) futures.add(pool.submit(t));
            for (Future<List<String>> f : futures) {
                try {
                    for (String id : f.get(12, TimeUnit.SECONDS)) {
                        if (!ids.contains(id)) ids.add(id);
                    }
                } catch (Exception ignored) {
                }
            }
            pool.shutdownNow();
        }

        if (ids.isEmpty()) {
            throw new IOException("没搜到，试试书名的关键词（比如只搜副标题），或直接输入书号");
        }
        if (ids.size() > 20) ids = new ArrayList<>(ids.subList(0, 20));
        List<BookInfo> rows = fetchInfos(ids, decoder);
        if (rows.isEmpty()) throw new IOException("搜到了链接，但读不到书籍信息");
        Collections.sort(rows, new Comparator<BookInfo>() {
            @Override public int compare(BookInfo a, BookInfo b) {
                return Double.compare(titleScore(query, b.bookName),
                        titleScore(query, a.bookName));
            }
        });
        if (rows.size() > 16) rows = new ArrayList<>(rows.subList(0, 16));
        return rows;
    }

    /** 按当前书的分类标签，从书库推荐池里找同类作品。 */
    public static List<BookInfo> similarBooks(String bookId, PuaDecoder decoder) throws Exception {
        BookInfo src = bookInfo(bookId);
        if (src.tagIds.isEmpty()) {
            throw new IOException("这本书没有分类标签，找不到相似作品");
        }

        // 书库接口的 category_id 实际不严格过滤，多翻几页扩大候选池，
        // 再按分类标签重合度 + 阅读量排序。
        List<String> candidates = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            try {
                String url = LIB_URL + "?category_id=" + src.tagIds.get(0)
                        + "&page_count=10&page_index=" + page
                        + "&book_status=0&word_count=0&sort=0";
                JSONObject root = new JSONObject(get(url));
                JSONObject data = root.optJSONObject("data");
                JSONArray list = data == null ? null : data.optJSONArray("book_list");
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        String id = list.optJSONObject(i).optString("book_id");
                        if (!id.isEmpty() && !id.equals(bookId) && !candidates.contains(id)) {
                            candidates.add(id);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            if (candidates.size() >= 30) break;
        }
        if (candidates.isEmpty()) throw new IOException("书库里没找到同类作品");
        if (candidates.size() > 30) candidates = new ArrayList<>(candidates.subList(0, 30));

        List<BookInfo> infos = fetchInfos(candidates, decoder);
        final Set<String> srcTags = new HashSet<>(src.tags);
        for (BookInfo x : infos) {
            int overlap = 0;
            for (String t : x.tags) {
                if (srcTags.contains(t)) overlap++;
            }
            x.overlap = overlap;
        }
        Collections.sort(infos, new Comparator<BookInfo>() {
            @Override public int compare(BookInfo a, BookInfo b) {
                if (a.overlap != b.overlap) return b.overlap - a.overlap;
                return Long.compare(b.readCount, a.readCount);
            }
        });

        List<BookInfo> matched = new ArrayList<>();
        for (BookInfo x : infos) {
            if (x.overlap > 0) matched.add(x);
        }
        if (matched.size() >= 5) infos = matched;
        if (infos.size() > 20) infos = new ArrayList<>(infos.subList(0, 20));
        return infos;
    }

    // ------------------------------------------------------------ 书库分类翻页

    /** 书库分类列表的一页（真实分类过滤，可连续翻页）。 */
    public static class LibraryPage {
        public final List<BookInfo> books = new ArrayList<>();
        public int total;
        public boolean hasMore;
    }

    /**
     * 按频道 / 分类翻书库。
     * gender：-1 全部、1 男频、0 女频、2 出版；categoryId：-1 全部分类。
     * page 从 0 开始。
     */
    public static LibraryPage libraryPage(int gender, int categoryId, int page,
                                          int pageCount, PuaDecoder decoder) throws Exception {
        String url = LIB_PAGE_URL + "?page_count=" + pageCount
                + "&page_index=" + page
                + "&gender=" + gender
                + "&category_id=" + categoryId
                + "&creation_status=-1&word_count=-1&book_type=-1&sort=0";
        JSONObject root = new JSONObject(get(url, 15000, 25000));
        if (root.optInt("code", -1) != 0) {
            throw new IOException("书库接口 code=" + root.optInt("code"));
        }
        LibraryPage out = new LibraryPage();
        JSONObject data = root.optJSONObject("data");
        if (data == null) return out;
        out.total = data.optInt("total_count", 0);
        out.hasMore = data.optBoolean("has_more", false);

        // 书库列表的文字字段做了字体混淆，只取书号，再逐本拉取明文详情。
        JSONArray list = data.optJSONArray("book_list");
        if (list == null) return out;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject b = list.optJSONObject(i);
            if (b == null) continue;
            String id = b.optString("book_id");
            if (!id.isEmpty() && !ids.contains(id)) ids.add(id);
        }
        out.books.addAll(fetchInfos(ids, decoder));
        for (BookInfo b : out.books) b.sourceId = "fanqie";
        return out;
    }

    /**
     * 后备推荐：官方签名不可用时，从书库热门列表随机翻页取书。
     * seedBookId 只用于排除当前书，pageOffset 决定从哪一页开始。
     */
    public static List<BookInfo> recommendBooks(String seedBookId, int pageOffset,
                                                PuaDecoder decoder) throws Exception {
        List<String> candidates = new ArrayList<>();
        int start = (pageOffset * 5) % 200;

        for (int page = start; page < start + 4; page++) {
            collectLibraryIds("0", page, seedBookId, candidates);
            if (candidates.size() >= 60) break;
        }
        if (candidates.isEmpty()) throw new IOException("暂时没有推荐结果");
        if (candidates.size() > 60) candidates = new ArrayList<>(candidates.subList(0, 60));

        List<BookInfo> infos = fetchInfos(candidates, decoder);
        if (infos.isEmpty()) throw new IOException("暂时没有推荐结果");
        Collections.shuffle(infos);
        if (infos.size() > 40) infos = new ArrayList<>(infos.subList(0, 40));
        return infos;
    }

    private static void collectLibraryIds(String categoryId, int page, String exclude,
                                          List<String> out) {
        try {
            String url = LIB_URL + "?category_id=" + categoryId
                    + "&page_count=20&page_index=" + page
                    + "&book_status=0&word_count=0&sort=0";
            JSONObject root = new JSONObject(get(url));
            JSONObject data = root.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("book_list");
            if (list == null) return;
            for (int i = 0; i < list.length(); i++) {
                String id = list.optJSONObject(i).optString("book_id");
                if (!id.isEmpty() && !id.equals(exclude) && !out.contains(id)) {
                    out.add(id);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 并发拉取多本书的详情，失败的单本直接跳过。 */
    public static List<BookInfo> fetchInfos(List<String> ids, final PuaDecoder decoder) {
        List<BookInfo> out = new ArrayList<>();
        if (ids.isEmpty()) return out;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, ids.size()));
        List<Future<BookInfo>> futures = new ArrayList<>();
        for (final String id : ids) {
            futures.add(pool.submit(new Callable<BookInfo>() {
                @Override public BookInfo call() {
                    try {
                        return bookInfo(id);
                    } catch (Exception e) {
                        return null;
                    }
                }
            }));
        }
        for (Future<BookInfo> f : futures) {
            try {
                BookInfo info = f.get(25, TimeUnit.SECONDS);
                if (info != null) {
                    decodeInfo(info, decoder);
                    out.add(info);
                }
            } catch (Exception ignored) {
            }
        }
        pool.shutdownNow();
        return out;
    }

    private static void decodeInfo(BookInfo info, PuaDecoder decoder) {
        if (decoder == null) return;
        info.bookName = decoder.decode(info.bookName);
        info.author = decoder.decode(info.author);
        info.abstractText = decoder.decode(info.abstractText);
        info.lastChapter = decoder.decode(info.lastChapter);
        info.category = decoder.decode(info.category);
        for (int i = 0; i < info.tags.size(); i++) {
            info.tags.set(i, decoder.decode(info.tags.get(i)));
        }
    }
}
