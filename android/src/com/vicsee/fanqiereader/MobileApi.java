package com.vicsee.fanqiereader;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 手机端全文接口：本地签名 + 设备注册 + registerkey + batch_full + AES 解密。
 * 协议与桌面端 fqnet.py 完全一致，只是签名改由 libmetasec_ml.so 在手机上直接算。
 */
public final class MobileApi {

    private static final String API_HOST = "https://api5-normal-sinfonlineb.fqnovel.com";
    private static final String REGISTER_URL =
            "https://log5-applog.fqnovel.com/service/2/device_register/";
    private static final String REG_KEY_HEX = "ac25c67ddd8f38c1b37a2348828e222e";
    private static final String AID = "1967";
    private static final String VERSION_CODE = "68132";
    private static final String VERSION_NAME = "6.8.1.32";
    private static final String PACKAGE = "com.dragon.read.oversea.gp";
    private static final String CHANNEL = "googleplay";

    private static final Object LOCK = new Object();
    private static Context appCtx;
    private static JSONObject device;
    private static String aesKey;

    /** 服务端签名请求最小间隔：连续批量抓章太快会被识别成风控并返回空响应。 */
    private static final long SIGN_MIN_GAP_MS = 1800L;
    /** 换设备的最小间隔：拒绝时不能每次重试都注册新设备，否则会把注册接口也撞限流。 */
    private static final long ROTATE_COOLDOWN_MS = 45_000L;
    private static long lastSignedCallAt;

    /** 服务端限流 / 风控 / 拒绝访问。上层应停一下或换设备重试，而不是逐章猛撞。 */
    public static class RateLimitException extends IOException {
        public RateLimitException(String msg) {
            super(msg);
        }
    }

    private MobileApi() {}

    private static void throttleSignedCall() {
        long wait;
        synchronized (LOCK) {
            long now = System.nanoTime() / 1_000_000L;
            long gap = SIGN_MIN_GAP_MS + (now % 257);
            long next = lastSignedCallAt + gap;
            wait = next > now ? next - now : 0L;
            lastSignedCallAt = Math.max(now, next);
        }
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static boolean isRateLimited(Throwable e) {
        if (e == null) return false;
        if (e instanceof RateLimitException) return true;
        String m = e.getMessage();
        if (m == null) return false;
        return m.contains("响应为空") || m.contains("响应体为空")
                || m.contains("ILLEGAL_ACCESS") || m.contains("code=110")
                || m.contains("被拒") || m.contains("设备注册没拿到")
                || m.contains("设备注册 HTTP 429");
    }

    public static void init(Context context) {
        appCtx = context.getApplicationContext();
        try (InputStream in = appCtx.getAssets().open("ms_16777218.bin");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            ms.bd.c.m.cert = out.toByteArray();
        } catch (Exception ignored) {
            ms.bd.c.m.cert = new byte[0];
        }
        // 触发 NativeSigner 静态块，加载失败时 isReady() 返回 false
        NativeSigner.isLoaded();
        pruneStaleKeys();
    }

    /** 只保留当前设备对应的密钥，清掉旧版本反复换设备留下的 mobile_key_*。 */
    private static void pruneStaleKeys() {
        try {
            SharedPreferences p = prefs();
            String did = "";
            String raw = p.getString("mobile_device", "");
            if (raw != null && !raw.isEmpty()) {
                did = new JSONObject(raw).optString("device_id", "");
            }
            String keep = did == null || did.isEmpty() ? "" : "mobile_key_" + did;
            SharedPreferences.Editor ed = null;
            for (String k : new ArrayList<>(p.getAll().keySet())) {
                if (!k.startsWith("mobile_key_")) continue;
                if (!k.equals(keep)) {
                    if (ed == null) ed = p.edit();
                    ed.remove(k);
                }
            }
            if (ed != null) ed.apply();
        } catch (Exception ignored) {
        }
    }

    public static boolean isReady() {
        return NativeSigner.isLoaded();
    }

    public static String deviceSummary() {
        try {
            JSONObject d = device();
            String did = d.optString("device_id");
            String iid = d.optString("install_id");
            if (did.isEmpty()) return "未注册";
            return "device_id " + did + "\ninstall_id " + iid;
        } catch (Exception e) {
            return "读取失败：" + e.getMessage();
        }
    }

    /** 清掉设备与密钥，下次取正文时重新注册。 */
    public static void resetDevice() {
        synchronized (LOCK) {
            rotateDevice();
        }
    }

    /** 强制换一台新设备并注册，返回新的 device_id / install_id。 */
    public static String registerDevice() throws Exception {
        synchronized (LOCK) {
            synthesizeCertIfNeeded();
            prefs().edit().remove("mobile_device").apply();
            device = null;
            aesKey = null;
            ensureRegistered();
            return deviceSummary();
        }
    }

    /** 快速自检：生成一次签名并返回包含的签名头。 */
    public static String testSignature() throws Exception {
        synthesizeCertIfNeeded();
        long now = System.currentTimeMillis();
        LinkedHashMap<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json; charset=utf-8,application/x-protobuf");
        h.put("Accept-Encoding", "gzip");
        h.put("User-Agent", "com.dragon.read.oversea.gp/68132 "
                + "(Linux; U; Android 12; zh_CN; V2197A; Build/V417IR;tt-ok/3.12.13.4-tiktok)");
        h.put("Cookie", "store-region=cn-zj; store-region-src=did; install_id=456");
        h.put("x-xs-from-web", "0");
        h.put("x-ss-req-ticket", String.valueOf(now));
        h.put("x-reading-request", now + "-123456");
        h.put("x-vc-bdturing-sdk-version", "3.7.2.cn");
        h.put("sdk-version", "2");
        h.put("lc", "101");
        h.put("passport-sdk-version", "50564");
        h.put("x-tt-store-region", "cn-zj");
        h.put("x-tt-store-region-src", "did");
        String url = API_HOST + "/reading/reader/batch_full/v"
                + "?aid=1967&app_name=novelapp&version_code=68132&version_name=6.8.1.32"
                + "&device_platform=android&os=android&ssmix=a&device_type=V2197A"
                + "&device_brand=vivo&language=zh&os_api=32&os_version=12"
                + "&manifest_version_code=68132&resolution=2400*1080&dpi=480"
                + "&update_version_code=68132&_rticket=" + now + "&host_abi=arm64-v8a"
                + "&dragon_device_type=phone&pv_player=68132&compliance_status=0"
                + "&need_personal_recommend=1&player_so_load=1&is_android_pad_screen=0"
                + "&rom_version=V417IR&cdid=abc&channel=googleplay&ac=wifi"
                + "&device_id=1&iid=1&item_ids=1&key_register_ts=0&book_id=1&req_type=0";
        Map<String, String> sig = signHeaders(url, h);
        if (sig.isEmpty()) throw new IOException("签名为空");
        StringBuilder sb = new StringBuilder("本地签名成功：\n");
        for (String k : sig.keySet()) sb.append(k).append('\n');
        return sb.toString().trim();
    }

    /**
     * 取一章手机端全文。失败抛异常，由界面回退到试读/已导入的全本。
     */
    public static Api.Content chapter(String bookId, String itemId, String chapterTitle,
                                      PuaDecoder decoder) throws Exception {
        Api.Chapter ch = new Api.Chapter();
        ch.itemId = itemId;
        ch.title = chapterTitle;
        List<Api.Chapter> one = new ArrayList<>();
        one.add(ch);
        Map<String, Api.Content> got = chapterBatch(bookId, one, decoder);
        Api.Content c = got.get(itemId);
        if (c == null) throw new IOException("正文为空（key 未注册或已失效）");
        return c;
    }

    /**
     * 批量取正文。服务端一次只返回前 30 章的有效内容，调用方按 30 章切片。
     * 返回 {item_id: 内容}，取不到的章节不会出现在结果里。
     */
    public static Map<String, Api.Content> chapterBatch(String bookId,
                                                        List<Api.Chapter> chapters,
                                                        PuaDecoder decoder) throws Exception {
        return chapterBatchWithFailures(bookId, chapters, decoder).contents;
    }

    /** 批量取正文的结果：成功的正文 + 取不到的章节（item_id 列表）。 */
    public static final class BatchResult {
        /** item_id -> 正文 */
        public final Map<String, Api.Content> contents = new LinkedHashMap<>();
        /** 服务端返回了但解密失败的 item_id */
        public final List<String> decodeFailed = new ArrayList<>();
        /** 服务端压根没返回的 item_id */
        public final List<String> missing = new ArrayList<>();

        void reset() {
            contents.clear();
            decodeFailed.clear();
            missing.clear();
        }
    }

    /**
     * 批量取正文，并如实报告哪些章节没拿到。
     * 单章解密失败不再静默忽略，调用方可以据此重试，避免章节永久缺失。
     */
    public static BatchResult chapterBatchWithFailures(String bookId,
                                                       List<Api.Chapter> chapters,
                                                       PuaDecoder decoder) throws Exception {
        BatchResult res = new BatchResult();
        if (chapters == null || chapters.isEmpty()) return res;
        synchronized (LOCK) {
            synthesizeCertIfNeeded();
            ensureRegistered();
            final String did = device().optString("device_id");
            String key = prefs().getString("mobile_key_" + did, "");
            if (key == null || key.isEmpty()) {
                try {
                    key = registerKey();
                } catch (IOException denied) {
                    if (isAccessDenied(denied)) {
                        RateLimitException still = limitOrRotate(denied, bookId,
                                chapters, decoder, res);
                        if (still != null) throw still;
                        return res;
                    }
                    throw denied;
                }
            }
            IOException denied = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt > 0) {
                    // 本地缓存的 key 可能已过期/被服务端轮换：清掉后重新注册一次。
                    // 整批解密失败（Padding error 等）时不会抛请求异常，必须在这里兜底。
                    try {
                        aesKey = null;
                        prefs().edit().remove("mobile_key_" + did).apply();
                        key = registerKey();
                    } catch (IOException e) {
                        if (isAccessDenied(e)) {
                            denied = e;
                            break;
                        }
                        throw e;
                    }
                }
                try {
                    fetchBatch(bookId, chapters, key, decoder, res);
                } catch (IOException first) {
                    if (isAccessDenied(first)) {
                        // 服务端按设备/频率风控：换一台新设备重试，但必须有冷却时间，
                        // 不能每失败一次就注册一台新设备（会把注册接口也撞进黑名单）。
                        denied = first;
                        break;
                    }
                    if (attempt == 0) {
                        // 缓存的 key 可能已失效，下一轮重新注册一次
                        continue;
                    }
                    throw first;
                }
                if (!res.contents.isEmpty()) break;
                if (attempt == 0) continue;
                // 同一设备重新注册 key 后仍然整批拿不到正文：按设备被拒处理，尝试换设备。
                denied = batchEmptyError(res);
            }
            if (denied != null) {
                RateLimitException still = limitOrRotate(denied, bookId,
                        chapters, decoder, res);
                if (still != null) throw still;
            }
        }
        // 服务端没返回的也算缺章
        for (Api.Chapter ch : chapters) {
            if (!res.contents.containsKey(ch.itemId)
                    && !res.decodeFailed.contains(ch.itemId)
                    && !res.missing.contains(ch.itemId)) {
                res.missing.add(ch.itemId);
            }
        }
        return res;
    }

    private static IOException batchEmptyError(BatchResult res) {
        if (!res.decodeFailed.isEmpty()) {
            return new IOException("正文解密失败（密钥刷新后仍取不到正文）");
        }
        return new IOException("正文接口响应为空");
    }

    private static boolean isAccessDenied(Exception e) {
        if (e instanceof RateLimitException) return true;
        String m = e == null ? null : e.getMessage();
        if (m == null) return false;
        return m.contains("110")
                || m.contains("ILLEGAL_ACCESS")
                || m.contains("响应为空")
                || m.contains("响应体为空")
                || m.contains("被拒")
                || m.contains("正文为空")
                || m.contains("解密失败");
    }

    /**
     * 遇到服务端拒绝 / 限流：冷却时间外只换一台设备重试一次；
     * 冷却时间内或换设备后仍被拒，直接抛 RateLimitException 让上层暂停并稍后续传。
     */
    private static RateLimitException limitOrRotate(IOException first,
                                                    String bookId,
                                                    List<Api.Chapter> chapters,
                                                    PuaDecoder decoder,
                                                    BatchResult res) throws Exception {
        if (!canRotateNow()) {
            return new RateLimitException(rateLimitMessage(first));
        }
        rotateDevice();
        try {
            String key = registerKey();
            fetchBatch(bookId, chapters, key, decoder, res);
            if (res.contents.isEmpty()) {
                return new RateLimitException(rateLimitMessage(batchEmptyError(res)));
            }
            return null;
        } catch (IOException second) {
            if (isAccessDenied(second) || second instanceof RateLimitException) {
                return new RateLimitException(rateLimitMessage(second));
            }
            throw second;
        }
    }

    private static String rateLimitMessage(IOException e) {
        String m = e == null ? "" : e.getMessage();
        if (m != null && m.contains("设备注册")) return m;
        return m == null || m.isEmpty()
                ? "番茄服务端限流，请稍后再试"
                : "番茄服务端限流（" + m + "），请稍后再试";
    }

    private static boolean canRotateNow() {
        SharedPreferences p = prefs();
        long now = System.currentTimeMillis();
        long last = p.getLong("mobile_rotate_at", 0L);
        if (last > 0 && now >= last && now - last < ROTATE_COOLDOWN_MS) return false;
        p.edit().putLong("mobile_rotate_at", now).apply();
        return true;
    }

    private static void rotateDevice() {
        SharedPreferences p = prefs();
        SharedPreferences.Editor ed = p.edit();
        ed.remove("mobile_device");
        for (String k : new ArrayList<>(p.getAll().keySet())) {
            if (k.startsWith("mobile_key_")) ed.remove(k);
        }
        ed.apply();
        device = null;
        aesKey = null;
    }

    /**
     * 官方 App 的搜索接口。返回按相关度排好的书，正文书优先；
     * 无关的推荐位（没有高亮命中）会被过滤掉。
     */
    public static List<Api.BookInfo> searchBooks(String keyword, PuaDecoder decoder)
            throws Exception {
        return searchBooksPage(keyword, decoder, 0, 20).books;
    }

    /** 一页搜索结果：books 是本页新书，nextOffset 用于下一页，hasMore 表示还有。 */
    public static final class SearchPage {
        public final List<Api.BookInfo> books;
        public final int nextOffset;
        public final boolean hasMore;
        public final String searchId;
        public final String passback;

        SearchPage(List<Api.BookInfo> books, int nextOffset, boolean hasMore,
                   String searchId, String passback) {
            this.books = books;
            this.nextOffset = nextOffset;
            this.hasMore = hasMore;
            this.searchId = searchId == null ? "" : searchId;
            this.passback = passback == null ? "" : passback;
        }
    }

    public static SearchPage searchBooksPage(String keyword, PuaDecoder decoder,
                                             int offset, int count) throws Exception {
        return searchBooksPage(keyword, decoder, offset, count, "", "");
    }

    /**
     * 官方搜索分页。offset / count 直接透传；下一页还要带上第一页返回的
     * search_id / passback，否则服务端会把 offset 当成第一页重新返回。
     */
    public static SearchPage searchBooksPage(String keyword, PuaDecoder decoder,
                                             int offset, int count,
                                             String searchId, String passback) throws Exception {
        List<Api.BookInfo> out = new ArrayList<>();
        final String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) {
            return new SearchPage(out, offset, false, searchId, passback);
        }
        if (count <= 0) count = 10;
        if (offset < 0) offset = 0;
        synchronized (LOCK) {
            synthesizeCertIfNeeded();
            ensureRegistered();
            LinkedHashMap<String, String> extra = new LinkedHashMap<>();
            extra.put("query", URLEncoder.encode(kw, "UTF-8"));
            extra.put("offset", String.valueOf(offset));
            extra.put("count", String.valueOf(count));
            if (searchId != null && !searchId.isEmpty()) {
                extra.put("search_id", searchId);
            }
            if (passback != null && !passback.isEmpty()) {
                extra.put("passback", passback);
            }
            JSONObject resp;
            try {
                resp = request("GET", "/reading/bookapi/search/page/v1/", extra, null);
            } catch (IOException first) {
                if (!isAccessDenied(first)) throw first;
                if (!canRotateNow()) {
                    throw new RateLimitException(rateLimitMessage(first));
                }
                rotateDevice();
                resp = request("GET", "/reading/bookapi/search/page/v1/", extra, null);
            }
            if (resp.optInt("code", -1) != 0) {
                throw new IOException("搜索接口 code=" + resp.optInt("code") + " "
                        + resp.optString("message"));
            }
            JSONArray cells = resp.optJSONArray("data");
            if (cells == null) {
                return new SearchPage(out, offset, false, searchId, passback);
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < cells.length(); i++) {
                JSONObject cell = cells.optJSONObject(i);
                if (cell == null || !hasHighlight(cell.optJSONObject("search_high_light"))) {
                    continue;
                }
                JSONArray books = cell.optJSONArray("book_data");
                if (books == null) continue;
                for (int j = 0; j < books.length(); j++) {
                    JSONObject b = books.optJSONObject(j);
                    if (b == null) continue;
                    String id = b.optString("book_id");
                    if (id.isEmpty() || seen.contains(id)) continue;
                    // book_type 1 是有声书，正文接口取不到文章
                    if (!"0".equals(b.optString("book_type", "0"))) continue;
                    seen.add(id);
                    Api.BookInfo info = new Api.BookInfo();
                    info.bookId = id;
                    info.bookName = decode(decoder, b.optString("book_name"));
                    info.author = decode(decoder, b.optString("author"));
                    info.abstractText = decode(decoder, b.optString("abstract")).trim();
                    info.wordNumber = parseNumber(b.optString("word_number"));
                    info.readCount = parseNumber(b.optString("read_count"));
                    info.creationStatus = b.optString("creation_status");
                    info.lastChapter = decode(decoder, b.optString("last_chapter_title"));
                    info.category = decode(decoder, b.optString("category"));
                    String tags = b.optString("tags");
                    if (!tags.isEmpty()) {
                        for (String t : tags.split(",")) {
                            t = t.trim();
                            if (!t.isEmpty()) info.tags.add(decode(decoder, t));
                        }
                    }
                    out.add(info);
                }
            }
            int nextOffset = resp.optInt("next_offset", offset + cells.length());
            boolean hasMore = resp.optBoolean("has_more",
                    cells.length() > 0 && !out.isEmpty());
            String nextSearchId = resp.optString("search_id", searchId);
            String nextPassback = resp.optString("passback", passback);
            return new SearchPage(out, nextOffset, hasMore, nextSearchId, nextPassback);
        }
    }

    // 推荐池：多次拉首页累积，避免每次刷新都是同一批书
    private static final List<Api.BookInfo> recPool = new ArrayList<>();
    private static final Set<String> recPoolIds = new HashSet<>();
    private static final Set<String> recLastShown = new HashSet<>();
    private static final int REC_POOL_MAX = 2000;
    private static final int REC_PAGE_SIZE = 80;
    private static boolean recPoolLoaded = false;

    public static int recommendPoolSize() {
        synchronized (LOCK) {
            return recPool.size();
        }
    }

    public static boolean hasRecommendPool() {
        synchronized (LOCK) {
            return !recPool.isEmpty();
        }
    }

    /** 直接用已有的池子换一批，不发起网络请求。 */
    public static List<Api.BookInfo> recommendFromPool() {
        synchronized (LOCK) {
            if (recPool.isEmpty()) return new ArrayList<>();
            return pickFromPool();
        }
    }

    /** 官方书城首页推荐：猜你喜欢、高分佳作、排行榜。 */
    public static List<Api.BookInfo> recommendBooks(PuaDecoder decoder) throws Exception {
        return recommendBooks(decoder, recPoolLoaded ? 3 : 5);
    }

    /**
     * 拉取多轮首页推荐并累积到推荐池，再随机挑一批没看过的书返回。
     * rounds 越大可选内容越多，首次加载建议 5，之后每次 3。
     */
    public static List<Api.BookInfo> recommendBooks(PuaDecoder decoder, int rounds)
            throws Exception {
        synchronized (LOCK) {
            synthesizeCertIfNeeded();
            ensureRegistered();
            for (int r = 0; r < Math.max(1, rounds); r++) {
                mergeRecommendPool(fetchHomepage(decoder));
            }
            recPoolLoaded = true;
            if (recPool.isEmpty()) throw new IOException("暂时没有推荐结果");
            return pickFromPool();
        }
    }

    /** 从池子里挑一批没看过的书；池子快看完时重新开一轮。 */
    private static List<Api.BookInfo> pickFromPool() {
        List<Api.BookInfo> candidates = new ArrayList<>();
        for (Api.BookInfo b : recPool) {
            if (!recLastShown.contains(b.bookId)) candidates.add(b);
        }
        Collections.shuffle(candidates);
        if (candidates.size() < REC_PAGE_SIZE) {
            // 池子里基本都看过了，重新开一轮
            recLastShown.clear();
            candidates.clear();
            candidates.addAll(recPool);
            Collections.shuffle(candidates);
        }

        List<Api.BookInfo> out = new ArrayList<>();
        for (Api.BookInfo b : candidates) {
            out.add(b);
            if (out.size() >= REC_PAGE_SIZE) break;
        }
        for (Api.BookInfo b : out) recLastShown.add(b.bookId);
        return out;
    }

    /** 拉一次首页推荐，返回按「猜你喜欢 → 高分佳作 → 排行榜」排好的书。 */
    private static List<Api.BookInfo> fetchHomepage(PuaDecoder decoder) throws Exception {
        JSONObject resp;
        try {
            resp = request("GET", "/reading/bookapi/bookmall/homepage/v1/", null, null);
        } catch (IOException first) {
            if (!isAccessDenied(first)) throw first;
            if (!canRotateNow()) {
                throw new RateLimitException(rateLimitMessage(first));
            }
            rotateDevice();
            resp = request("GET", "/reading/bookapi/bookmall/homepage/v1/", null, null);
        }
        if (resp.optInt("code", -1) != 0) {
            throw new IOException("推荐接口 code=" + resp.optInt("code") + " "
                    + resp.optString("message"));
        }
        List<Api.BookInfo> out = new ArrayList<>();
        JSONArray cells = resp.optJSONArray("data");
        if (cells == null) return out;

        List<JSONObject> ordered = new ArrayList<>();
        for (int i = 0; i < cells.length(); i++) {
            JSONObject c = cells.optJSONObject(i);
            if (c != null) ordered.add(c);
        }
        Collections.sort(ordered, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                return recommendWeight(a.optInt("show_type"))
                        - recommendWeight(b.optInt("show_type"));
            }
        });

        Set<String> seen = new HashSet<>();
        for (JSONObject cell : ordered) {
            String cellName = cell.optString("cell_name");
            addRecommendBooks(cell.optJSONArray("book_data"), cellName, out, seen, decoder);
            JSONArray subs = cell.optJSONArray("cell_data");
            if (subs != null) {
                for (int i = 0; i < subs.length(); i++) {
                    JSONObject sub = subs.optJSONObject(i);
                    if (sub == null) continue;
                    String name = sub.optString("cell_name");
                    if (name.isEmpty()) name = cellName;
                    addRecommendBooks(sub.optJSONArray("book_data"), name, out, seen, decoder);
                }
            }
        }
        return out;
    }

    private static void mergeRecommendPool(List<Api.BookInfo> fresh) {
        for (Api.BookInfo b : fresh) {
            if (recPoolIds.add(b.bookId)) recPool.add(b);
        }
        if (recPool.size() > REC_POOL_MAX) {
            int drop = recPool.size() - REC_POOL_MAX;
            for (int i = 0; i < drop; i++) {
                recPoolIds.remove(recPool.get(i).bookId);
            }
            recPool.subList(0, drop).clear();
        }
    }

    private static int recommendWeight(int showType) {
        if (showType == 125) return 0; // 猜你喜欢
        if (showType == 119) return 1; // 高分佳作
        if (showType == 117) return 2; // 排行榜
        return 3;
    }

    private static void addRecommendBooks(JSONArray books, String reason,
                                          List<Api.BookInfo> out, Set<String> seen,
                                          PuaDecoder decoder) {
        if (books == null) return;
        for (int i = 0; i < books.length(); i++) {
            JSONObject b = books.optJSONObject(i);
            if (b == null) continue;
            String id = b.optString("book_id");
            if (id.isEmpty() || seen.contains(id)) continue;
            // book_type 1 是有声书，正文接口取不到文章
            if (!"0".equals(b.optString("book_type", "0"))) continue;
            seen.add(id);
            Api.BookInfo info = new Api.BookInfo();
            info.bookId = id;
            info.bookName = decode(decoder, b.optString("book_name"));
            info.author = decode(decoder, b.optString("author"));
            info.abstractText = decode(decoder, b.optString("abstract")).trim();
            info.wordNumber = parseNumber(b.optString("word_number"));
            info.readCount = parseNumber(b.optString("read_count"));
            info.creationStatus = b.optString("creation_status");
            info.lastChapter = decode(decoder, b.optString("last_chapter_title"));
            info.category = decode(decoder, b.optString("category"));
            info.gender = b.optString("gender");
            info.reason = reason;
            String tags = b.optString("tags");
            if (!tags.isEmpty()) {
                for (String t : tags.split(",")) {
                    t = t.trim();
                    if (!t.isEmpty()) info.tags.add(decode(decoder, t));
                }
            }
            out.add(info);
            if (out.size() >= 80) return;
        }
    }

    private static boolean hasHighlight(JSONObject hl) {
        if (hl == null) return false;
        for (Iterator<String> it = hl.keys(); it.hasNext(); ) {
            JSONObject part = hl.optJSONObject(it.next());
            if (part == null) continue;
            JSONArray pos = part.optJSONArray("high_light_position");
            if (pos != null && pos.length() > 0) return true;
        }
        return false;
    }

    private static String decode(PuaDecoder decoder, String text) {
        return decoder == null ? text : decoder.decode(text);
    }

    private static long parseNumber(String v) {
        try {
            return Long.parseLong(v == null ? "" : v.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static void synthesizeCertIfNeeded() {
        if (ms.bd.c.m.cert == null || ms.bd.c.m.cert.length == 0) {
            try (InputStream in = appCtx.getAssets().open("ms_16777218.bin");
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                ms.bd.c.m.cert = out.toByteArray();
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------ 设备

    private static SharedPreferences prefs() {
        return appCtx.getSharedPreferences("reader", Context.MODE_PRIVATE);
    }

    private static JSONObject device() throws Exception {
        if (device != null) return device;
        String raw = prefs().getString("mobile_device", "");
        if (!raw.isEmpty()) {
            try {
                device = new JSONObject(raw);
                return device;
            } catch (Exception ignored) {
            }
        }
        device = randomDevice();
        saveDevice();
        return device;
    }

    private static void saveDevice() {
        if (device != null) {
            prefs().edit().putString("mobile_device", device.toString()).apply();
        }
    }

    private static JSONObject randomDevice() throws Exception {
        String[] brands = {"Xiaomi", "HUAWEI", "OPPO", "vivo", "OnePlus", "Samsung"};
        String[][] models = {
                {"22081212C", "2304FPN6DC", "M2102K1AC", "RedmiK50"},
                {"ANA-AN00", "ELS-AN00", "TAS-AL00", "WLZ-AN00"},
                {"CPH2371", "PDSM00", "PGJM10", "PEQM00"},
                {"V2197A", "PD2186", "X90", "S15"},
                {"LE2100", "MT2110", "PJZ110", "OnePlus9"},
                {"SM-G9980", "SM-G9910", "SM-A5260", "GalaxyS23"},
        };
        String[][] versions = {{"12", "32", "V417IR"}, {"13", "33", "V433IR"},
                {"11", "30", "V394IR"}, {"14", "34", "V451IR"}};
        String[][] screens = {{"2400*1080", "480", "xxhdpi"},
                {"2340*1080", "440", "xxhdpi"}, {"1920*1080", "480", "xxhdpi"},
                {"3200*1440", "640", "xxxhdpi"}};
        String[] abis = {"arm64-v8a", "armeabi-v7a"};

        Random r = new Random();
        SecureRandom sr = new SecureRandom();
        int bi = r.nextInt(brands.length);
        String brand = brands[bi];
        String model = models[bi][r.nextInt(models[bi].length)];
        String[] ver = versions[r.nextInt(versions.length)];
        String[] scr = screens[r.nextInt(screens.length)];
        String androidId = randomHex(sr, 8);
        long now = System.currentTimeMillis();

        JSONObject d = new JSONObject();
        d.put("android_id", androidId);
        d.put("openudid", sha1(androidId).substring(0, 16));
        d.put("clientudid", UUID.randomUUID().toString());
        d.put("sig_hash", randomHex(sr, 16));
        d.put("ipv6", "2001:" + randomHexGroup(sr));
        d.put("device_brand", brand);
        d.put("device_type", model);
        d.put("os_version", ver[0]);
        d.put("os_api", Integer.parseInt(ver[1]));
        d.put("release_build", ver[2] + "_20171120");
        d.put("rom_version", ver[2] + "+release-keys");
        d.put("rom", "V" + (1414 + r.nextInt(7)) + "IR");
        d.put("resolution", scr[0]);
        d.put("dpi", Integer.parseInt(scr[1]));
        d.put("display_density", scr[2]);
        d.put("host_abi", abis[r.nextInt(abis.length)]);
        d.put("cpu_abi", abis[r.nextInt(abis.length)]);
        d.put("cdid", UUID.randomUUID().toString());
        d.put("req_id", UUID.randomUUID().toString());
        d.put("apk_first_install_time",
                now - (86400000L + (long) (r.nextDouble() * 31413600000L)));
        d.put("install_id", "");
        d.put("device_id", "");
        d.put("gen_time", now);
        return d;
    }

    private static void ensureRegistered() throws Exception {
        JSONObject d = device();
        if (d.optString("device_id").isEmpty() || d.optString("device_id").equals("0")) {
            register(d);
        }
    }

    private static void register(JSONObject d) throws Exception {
        long now = System.currentTimeMillis();
        d.put("gen_time", now);

        JSONObject header = new JSONObject();
        header.put("display_name", "番茄小说");
        header.put("aid", 1967);
        header.put("channel", CHANNEL);
        header.put("package", PACKAGE);
        header.put("app_version", VERSION_NAME);
        header.put("version_code", Integer.parseInt(VERSION_CODE));
        header.put("update_version_code", Integer.parseInt(VERSION_CODE));
        header.put("manifest_version_code", Integer.parseInt(VERSION_CODE));
        header.put("app_version_minor", VERSION_NAME);
        header.put("sdk_version", "3.7.0-rc.25-fanqie-xiaoshuo-opt");
        header.put("sdk_target_version", 29);
        header.put("git_hash", "5b6a0d3");
        header.put("sdk_flavor", "china");
        header.put("guest_mode", 0);
        header.put("is_system_app", 0);
        header.put("pre_installed_channel", "");
        header.put("not_request_sender", 0);
        header.put("os", "Android");
        header.put("os_version", d.optString("os_version"));
        header.put("os_api", d.optInt("os_api"));
        header.put("device_model", d.optString("device_type"));
        header.put("device_brand", d.optString("device_brand"));
        header.put("device_manufacturer", d.optString("device_brand"));
        header.put("cpu_abi", d.optString("cpu_abi"));
        header.put("release_build", d.optString("release_build"));
        header.put("density_dpi", d.optInt("dpi"));
        header.put("display_density", d.optString("display_density"));
        header.put("resolution", d.optString("resolution").replace("*", "x"));
        header.put("language", "zh");
        header.put("timezone", 8);
        header.put("access", "wifi");
        header.put("rom", d.optString("rom"));
        header.put("rom_version", d.optString("rom_version").replace("+", " "));
        header.put("cdid", d.optString("cdid"));
        header.put("sig_hash", d.optString("sig_hash"));
        header.put("openudid", d.optString("openudid"));
        header.put("clientudid", d.optString("clientudid"));
        JSONArray ipv6 = new JSONArray();
        JSONObject ip = new JSONObject();
        ip.put("type", "client_anpi");
        ip.put("value", d.optString("ipv6"));
        ipv6.put(ip);
        header.put("ipv6_list", ipv6);
        header.put("region", "CN");
        header.put("tz_name", "Asia/Shanghai");
        header.put("tz_offset", 28800);
        header.put("sim_serial_number", new JSONArray());
        header.put("oaid_may_support", false);
        header.put("req_id", d.optString("req_id"));
        header.put("device_platform", "android");
        JSONObject custom = new JSONObject();
        custom.put("host_bit", 64);
        custom.put("account_region", "cn");
        custom.put("dragon_device_type", "phone");
        header.put("custom", custom);
        header.put("apk_first_install_time", d.optLong("apk_first_install_time"));

        JSONObject payload = new JSONObject();
        payload.put("magic_tag", "ss_app_log");
        payload.put("header", header);
        payload.put("_gen_time", now);

        String url = REGISTER_URL + "?aid=" + AID + "&version_code=" + VERSION_CODE
                + "&channel=" + CHANNEL + "&package=" + PACKAGE
                + "&_rticket=" + now + "&use_store_region_cookie=1"
                + "&okhttp_version=4.2.137.76-fanqie";
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept-Encoding", "gzip");
            c.setRequestProperty("x-ss-req-ticket", String.valueOf(now));
            c.setRequestProperty("x-vc-bdturing-sdk-version", "3.7.2.cn");
            c.setRequestProperty("User-Agent", userAgent(d));
            c.setRequestProperty("Cookie", cookie(d));
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
            int code = c.getResponseCode();
            byte[] raw = readAll(code == 200 ? c.getInputStream() : c.getErrorStream());
            String text = new String(maybeGunzip(raw), StandardCharsets.UTF_8);
            if (code != 200) {
                if (code == 429 || code == 403) {
                    throw new RateLimitException("设备注册 HTTP " + code + "：" + head(text));
                }
                throw new IOException("设备注册 HTTP " + code + "：" + head(text));
            }
            JSONObject root = new JSONObject(text);
            String did = root.optString("device_id");
            if (did.isEmpty() || did.equals("0")) {
                throw new RateLimitException("设备注册被拒（device_id=0），可能请求过于频繁");
            }
            d.put("device_id", did);
            d.put("install_id", root.optString("install_id"));
            saveDevice();
            aesKey = null;
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------ 签名请求

    private static String userAgent(JSONObject d) {
        String rom = d.optString("rom_version", "V417IR+release-keys");
        int plus = rom.indexOf('+');
        if (plus >= 0) rom = rom.substring(0, plus);
        return "com.dragon.read.oversea.gp/" + VERSION_CODE
                + " (Linux; U; Android " + d.optString("os_version") + "; zh_CN; "
                + d.optString("device_type") + "; Build/" + rom + ";tt-ok/3.12.13.4-tiktok)";
    }

    private static String cookie(JSONObject d) {
        return "store-region=cn-zj; store-region-src=did; install_id="
                + d.optString("install_id");
    }

    private static Map<String, String> signHeaders(String url, Map<String, String> headers)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sb.append(e.getKey()).append("\r\n").append(e.getValue()).append("\r\n");
        }
        if (sb.length() >= 2) sb.setLength(sb.length() - 2);
        String raw = NativeSigner.sign(url, sb.toString());
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        String[] lines = raw.split("\n");
        for (int i = 0; i + 1 < lines.length; i += 2) {
            String k = lines[i].trim();
            String v = lines[i + 1].trim();
            if (k.startsWith("X-") && !k.equals("X-Neptune")) out.put(k, v);
        }
        return out;
    }

    private static JSONObject request(String method, String path,
                                      Map<String, String> extra,
                                      JSONObject body) throws Exception {
        JSONObject d = device();
        ensureRegistered();
        long now = System.currentTimeMillis();
        LinkedHashMap<String, String> params = new LinkedHashMap<>(baseParams(d));
        if (extra != null) params.putAll(extra);
        params.put("_rticket", String.valueOf(now));

        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (query.length() > 0) query.append('&');
            query.append(e.getKey()).append('=').append(e.getValue());
        }
        String url = API_HOST + path + "?" + query;

        LinkedHashMap<String, String> base = new LinkedHashMap<>();
        base.put("Accept", "application/json; charset=utf-8,application/x-protobuf");
        base.put("Accept-Encoding", "gzip");
        base.put("User-Agent", userAgent(d));
        base.put("Cookie", cookie(d));
        base.put("x-xs-from-web", "0");
        base.put("x-ss-req-ticket", String.valueOf(now));
        base.put("x-reading-request", now + "-" + new Random().nextInt(2000000000));
        base.put("x-vc-bdturing-sdk-version", "3.7.2.cn");
        base.put("sdk-version", "2");
        base.put("lc", "101");
        base.put("passport-sdk-version", "50564");
        base.put("x-tt-store-region", "cn-zj");
        base.put("x-tt-store-region-src", "did");
        if (body != null) base.put("Content-Type", "application/json");

        throttleSignedCall();
        Map<String, String> sig = signHeaders(url, base);
        base.putAll(sig);

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestMethod(method);
            c.setInstanceFollowRedirects(true);
            for (Map.Entry<String, String> e : base.entrySet()) {
                c.setRequestProperty(e.getKey(), e.getValue());
            }
            if (body != null) {
                c.setDoOutput(true);
                byte[] raw = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(raw);
                }
            }
            int code = c.getResponseCode();
            byte[] raw = readAll(code == 200 ? c.getInputStream() : c.getErrorStream());
            String text = new String(maybeGunzip(raw), StandardCharsets.UTF_8);
            if (code != 200) {
                if (code == 429 || code == 403) {
                    throw new RateLimitException("HTTP " + code + "：" + head(text));
                }
                throw new IOException("HTTP " + code + "：" + head(text));
            }
            if (text.isEmpty()) {
                throw new RateLimitException("HTTP 200 但响应为空（签名或设备被拒/限流）");
            }
            return new JSONObject(text);
        } finally {
            c.disconnect();
        }
    }

    private static LinkedHashMap<String, String> baseParams(JSONObject d) {
        LinkedHashMap<String, String> p = new LinkedHashMap<>();
        p.put("aid", AID);
        p.put("app_name", "novelapp");
        p.put("version_code", VERSION_CODE);
        p.put("version_name", VERSION_NAME);
        p.put("device_platform", "android");
        p.put("os", "android");
        p.put("ssmix", "a");
        p.put("device_type", d.optString("device_type"));
        p.put("device_brand", d.optString("device_brand"));
        p.put("language", "zh");
        p.put("os_api", String.valueOf(d.optInt("os_api")));
        p.put("os_version", d.optString("os_version"));
        p.put("manifest_version_code", VERSION_CODE);
        p.put("resolution", d.optString("resolution"));
        p.put("dpi", String.valueOf(d.optInt("dpi")));
        p.put("update_version_code", VERSION_CODE);
        p.put("_rticket", String.valueOf(System.currentTimeMillis()));
        p.put("host_abi", d.optString("host_abi"));
        p.put("dragon_device_type", "phone");
        p.put("pv_player", VERSION_CODE);
        p.put("compliance_status", "0");
        p.put("need_personal_recommend", "1");
        p.put("player_so_load", "1");
        p.put("is_android_pad_screen", "0");
        p.put("rom_version", d.optString("rom_version"));
        p.put("cdid", d.optString("cdid"));
        p.put("channel", CHANNEL);
        p.put("ac", "wifi");
        p.put("device_id", d.optString("device_id"));
        p.put("iid", d.optString("install_id"));
        return p;
    }

    // ------------------------------------------------------------ 正文

    private static String registerKey() throws Exception {
        String did = device().optString("device_id");
        byte[] keyBytes = hexToBytes(REG_KEY_HEX);
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        ByteBuffer plain = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        plain.putLong(Long.parseLong(did));
        plain.putLong(0L);
        Cipher enc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"),
                new IvParameterSpec(iv));
        byte[] ct = enc.doFinal(plain.array());
        byte[] blob = new byte[16 + ct.length];
        System.arraycopy(iv, 0, blob, 0, 16);
        System.arraycopy(ct, 0, blob, 16, ct.length);

        JSONObject body = new JSONObject();
        body.put("content", Base64.encodeToString(blob, Base64.NO_WRAP));
        body.put("keyver", 1);
        LinkedHashMap<String, String> extra = new LinkedHashMap<>();
        extra.put("keyver", "1");
        JSONObject resp = request("POST", "/reading/crypt/registerkey", extra, body);
        String encKey = resp.optJSONObject("data") == null
                ? "" : resp.optJSONObject("data").optString("key");
        if (encKey.isEmpty()) {
            throw new IOException("registerkey 没返回 key：" + head(resp.toString()));
        }
        byte[] keyBlob = Base64.decode(encKey, Base64.DEFAULT);
        Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"),
                new IvParameterSpec(Arrays.copyOfRange(keyBlob, 0, 16)));
        byte[] decrypted = dec.doFinal(keyBlob, 16, keyBlob.length - 16);
        aesKey = hex(Arrays.copyOfRange(decrypted, 0, 16));
        SharedPreferences p = prefs();
        SharedPreferences.Editor ed = p.edit();
        ed.putString("mobile_key_" + did, aesKey);
        for (String k : new ArrayList<>(p.getAll().keySet())) {
            if (k.startsWith("mobile_key_") && !k.equals("mobile_key_" + did)) {
                ed.remove(k);
            }
        }
        ed.apply();
        return aesKey;
    }

    private static void fetchBatch(String bookId,
                                   List<Api.Chapter> chapters,
                                   String key, PuaDecoder decoder,
                                   BatchResult res) throws Exception {
        res.reset();
        LinkedHashMap<String, String> extra = new LinkedHashMap<>();
        StringBuilder ids = new StringBuilder();
        for (Api.Chapter c : chapters) {
            if (ids.length() > 0) ids.append(',');
            ids.append(c.itemId);
        }
        extra.put("item_ids", ids.toString());
        extra.put("key_register_ts", "0");
        extra.put("book_id", bookId);
        extra.put("req_type", "0");
        JSONObject resp = request("GET", "/reading/reader/batch_full/v", extra, null);
        int code = resp.optInt("code", -1);
        if (code != 0) {
            String msg = resp.optString("message");
            if (code == 110 || "ILLEGAL_ACCESS".equals(msg)) {
                throw new RateLimitException("正文接口拒绝访问（code=" + code
                        + " " + msg + "）");
            }
            throw new IOException("正文接口 code=" + code + " " + msg);
        }
        JSONObject data = resp.optJSONObject("data");
        if (data == null) {
            // 不能当成功返回空结果：否则上层只会当成限流暂停，
            // 既不刷新密钥也不换设备，自动续传会永远拿同一套被拒状态重试。
            throw new IOException("正文接口响应为空");
        }
        for (Api.Chapter ch : chapters) {
            JSONObject entry = data.optJSONObject(ch.itemId);
            if (entry == null) continue;
            String content = entry.optString("content");
            if (content.isEmpty() || content.equals("Invalid")) continue;
            try {
                res.contents.put(ch.itemId, decodeEntry(entry, ch.title, key, decoder));
            } catch (Exception e) {
                // 单章解密失败：记下来让调用方重试，不能静默丢掉
                res.decodeFailed.add(ch.itemId);
            }
        }
    }

    private static Api.Content decodeEntry(JSONObject entry, String chapterTitle,
                                           String key, PuaDecoder decoder) throws Exception {
        String content = entry.optString("content");
        byte[] blob = Base64.decode(content, Base64.DEFAULT);
        if (blob.length < 32) throw new IOException("正文密文长度异常");
        Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(hexToBytes(key), "AES"),
                new IvParameterSpec(Arrays.copyOfRange(blob, 0, 16)));
        byte[] plain = dec.doFinal(blob, 16, blob.length - 16);
        if (plain.length > 2 && (plain[0] & 0xff) == 0x1f && (plain[1] & 0xff) == 0x8b) {
            plain = gunzip(plain);
        }
        String html = new String(plain, StandardCharsets.UTF_8);
        String text = HtmlText.toText(html);
        if (decoder != null) text = decoder.decode(text);

        String title = entry.optString("title", "");
        if (title.isEmpty()) title = chapterTitle == null ? "" : chapterTitle;
        if (!title.isEmpty() && text.startsWith(title)) {
            text = text.substring(title.length()).trim();
        }
        if (text.isEmpty()) throw new IOException("解密后的正文为空");

        // 服务端偶尔把锁定章降级成试读（正文只剩一百来字）。这种必须认出来：
        // 当成完整正文写进缓存的话，就再也不会重取了，看起来就是「抓不全」。
        int expected = entryWordNumber(entry);
        boolean trial = expected > 0
                ? text.length() < expected * 0.9
                // 没有标称字数时按长度兜底：正常章节不会短到 300 字
                : text.length() < 300;

        Api.Content c = new Api.Content();
        c.title = title;
        c.text = text;
        c.wordNumber = expected > 0 ? expected : text.length();
        c.trial = trial;
        return c;
    }

    /** batch_full 的每条正文里可能带标称字数，字段名各版本不一致，挨个试。 */
    private static int entryWordNumber(JSONObject entry) {
        for (String k : new String[]{"chapterWordNumber", "wordNumber", "chapter_word_number"}) {
            String raw = entry.optString(k, "");
            if (raw.isEmpty()) continue;
            StringBuilder digits = new StringBuilder();
            for (int i = 0; i < raw.length(); i++) {
                char ch = raw.charAt(i);
                if (ch >= '0' && ch <= '9') digits.append(ch);
            }
            if (digits.length() == 0 || digits.length() > 9) continue;
            try {
                int n = Integer.parseInt(digits.toString());
                if (n > 0) return n;
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    // ------------------------------------------------------------ 工具

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        try (InputStream i = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static byte[] maybeGunzip(byte[] raw) throws IOException {
        if (raw.length > 2 && (raw[0] & 0xff) == 0x1f && (raw[1] & 0xff) == 0x8b) {
            return gunzip(raw);
        }
        return raw;
    }

    private static byte[] gunzip(byte[] raw) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(
                new java.io.ByteArrayInputStream(raw));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String randomHex(SecureRandom r, int bytes) {
        byte[] b = new byte[bytes];
        r.nextBytes(b);
        return hex(b);
    }

    private static String randomHexGroup(SecureRandom r) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if (i > 0) sb.append(':');
            sb.append(Integer.toHexString(r.nextInt(0x10000)));
        }
        return sb.toString();
    }

    private static String sha1(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static byte[] hexToBytes(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String head(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
