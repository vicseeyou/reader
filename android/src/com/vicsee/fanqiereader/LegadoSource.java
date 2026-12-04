package com.vicsee.fanqiereader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * legado 书源：模型、持久化与导入。
 *
 * 书源文件是 legado 标准格式的 JSON（对象或数组，也兼容包在
 * bookSources / sources / data 字段里），存在 filesDir/legado_sources.json。
 */
public class LegadoSource {

    public String name = "";
    public String url = "";
    public JSONObject raw = new JSONObject();
    public boolean enabled = true;
    public int kind;   // 0=文本 1=音频 8=其它（沿袭 legado bookSourceType）

    public static LegadoSource fromRaw(JSONObject raw) throws Exception {
        String name = raw.optString("bookSourceName", raw.optString("name", "")).trim();
        String url = raw.optString("bookSourceUrl", raw.optString("url", "")).trim();
        if (name.isEmpty() || url.isEmpty()) {
            throw new Exception("书源缺少 bookSourceName 或 bookSourceUrl");
        }
        LegadoSource s = new LegadoSource();
        s.name = name;
        s.url = url.replaceAll("/+$", "");
        s.raw = raw;
        boolean en = raw.optBoolean("enabled", true);
        String enStr = raw.optString("enabled", "");
        if (!enStr.isEmpty()) {
            en = !"false".equalsIgnoreCase(enStr) && !"0".equals(enStr)
                    && !"no".equalsIgnoreCase(enStr);
        }
        s.enabled = en;
        try {
            s.kind = Integer.parseInt(raw.optString("bookSourceType", "0").trim());
        } catch (Exception e) {
            s.kind = 0;
        }
        return s;
    }

    /** 取 ruleGroup.ruleKey，统一转成字符串（列表规则原样拼接）。 */
    public String rule(String group, String key) {
        JSONObject g = raw.optJSONObject(group);
        if (g == null) return "";
        Object v = g.opt(key);
        if (v == null) return "";
        if (v instanceof org.json.JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray arr = (JSONArray) v;
            for (int i = 0; i < arr.length(); i++) {
                String line = arr.optString(i, "").trim();
                if (line.isEmpty()) continue;
                if (sb.length() > 0) sb.append("\n");
                sb.append(line);
            }
            return sb.toString();
        }
        return String.valueOf(v);
    }

    public boolean isJs() {
        return !raw.optString("html", "").trim().isEmpty()
                && raw.optString("searchUrl", "").trim().isEmpty();
    }

    // ------------------------------------------------------------- 持久化

    private static File file(android.content.Context ctx) {
        return new File(ctx.getFilesDir(), "legado_sources.json");
    }

    /** 全量书源列表（含停用的）。 */
    public static synchronized List<LegadoSource> load(android.content.Context ctx) {
        List<LegadoSource> out = new ArrayList<>();
        try {
            File f = file(ctx);
            if (!f.exists()) return out;
            JSONArray arr = new JSONArray(readText(f));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                try {
                    out.add(LegadoSource.fromRaw(o));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static synchronized void save(android.content.Context ctx,
                                         List<LegadoSource> sources) {
        try {
            JSONArray arr = new JSONArray();
            for (LegadoSource s : sources) arr.put(s.raw);
            FileOutputStream out = new FileOutputStream(file(ctx));
            out.write(arr.toString().getBytes("UTF-8"));
            out.close();
        } catch (Exception ignored) {
        }
    }

    public static List<LegadoSource> enabled(android.content.Context ctx) {
        List<LegadoSource> out = new ArrayList<>();
        for (LegadoSource s : load(ctx)) {
            if (s.enabled) out.add(s);
        }
        return out;
    }

    /**
     * 导入书源文本，返回 {added, updated, errors} 的 JSONObject。
     * 兼容数组、单个对象、包在 bookSources/sources/data 字段里的结构，
     * 以及粘贴内容里夹带的说明文字（自动截取第一个 [ 或 { 开始的 JSON）。
     */
    public static synchronized JSONObject importText(android.content.Context ctx,
                                                     String text) {
        JSONObject result = new JSONObject();
        int added = 0;
        int updated = 0;
        StringBuilder errors = new StringBuilder();
        try {
            String json = extractJson(text);
            if (json == null) throw new Exception("没找到书源 JSON");
            Object obj = parseLoose(json);
            List<JSONObject> rows = new ArrayList<>();
            if (obj instanceof JSONArray) {
                JSONArray arr = (JSONArray) obj;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) rows.add(o);
                }
            } else if (obj instanceof JSONObject) {
                JSONObject o = (JSONObject) obj;
                boolean wrapped = false;
                for (String key : new String[]{"bookSources", "sources", "data"}) {
                    JSONArray inner = o.optJSONArray(key);
                    if (inner != null) {
                        for (int i = 0; i < inner.length(); i++) {
                            JSONObject r = inner.optJSONObject(i);
                            if (r != null) rows.add(r);
                        }
                        wrapped = true;
                        break;
                    }
                }
                if (!wrapped) rows.add(o);
            }
            if (rows.isEmpty()) throw new Exception("书源格式不对，需要对象或数组");

            List<LegadoSource> current = load(ctx);
            java.util.Map<String, Integer> index = new java.util.HashMap<>();
            for (int i = 0; i < current.size(); i++) {
                index.put(current.get(i).url, i);
            }
            for (JSONObject o : rows) {
                try {
                    LegadoSource s = LegadoSource.fromRaw(o);
                    Integer at = index.get(s.url);
                    if (at == null) {
                        current.add(s);
                        index.put(s.url, current.size() - 1);
                        added++;
                    } else {
                        current.set(at, s);
                        updated++;
                    }
                } catch (Exception e) {
                    if (errors.length() > 0) errors.append("\n");
                    errors.append(e.getMessage());
                }
            }
            save(ctx, current);
        } catch (Exception e) {
            if (errors.length() > 0) errors.append("\n");
            errors.append(e.getMessage());
        }
        try {
            result.put("added", added);
            result.put("updated", updated);
            result.put("errors", errors.toString());
        } catch (Exception ignored) {
        }
        return result;
    }

    /** 从一段带杂质（说明文字 / 分享链接）的文本里截出 JSON 主体。 */
    static String extractJson(String text) {
        if (text == null) return null;
        text = text.trim();
        int start = text.indexOf('[');
        int startObj = text.indexOf('{');
        if (startObj >= 0 && (start < 0 || startObj < start)) start = startObj;
        if (start < 0) return null;
        char open = text.charAt(start);
        char close = open == '[' ? ']' : '}';
        int depth = 0;
        boolean inStr = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inStr) {
                if (c == '\\') i++;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == open) depth++;
            else if (c == close) {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return text.substring(start);
    }

    /** org.json 不支持尾逗号，先清掉再解析。 */
    static Object parseLoose(String json) throws Exception {
        try {
            return new org.json.JSONTokener(json).nextValue();
        } catch (Exception e) {
            String fixed = json.replaceAll(",\\s*([\\]}])", "$1");
            return new org.json.JSONTokener(fixed).nextValue();
        }
    }

    // ------------------------------------------------------------- 书库映射

    /**
     * 书源书在书源和书号之间的映射（相当于 Windows 版的 legado_books.json）。
     * bookId 是 "lg" 前缀 + 源名和 bookUrl 的哈希。
     */
    public static class BookStore {
        private static final Map<String, JSONObject> CACHE =
                new ConcurrentHashMap<>();
        private final File file;

        public BookStore(android.content.Context ctx) {
            file = new File(ctx.getFilesDir(), "legado_books.json");
        }

        public synchronized Map<String, JSONObject> load() {
            if (!CACHE.isEmpty()) return CACHE;
            try {
                if (file.exists()) {
                    JSONObject root = new JSONObject(readText(file));
                    java.util.Iterator<String> it = root.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        JSONObject v = root.optJSONObject(k);
                        if (v != null) CACHE.put(k, v);
                    }
                }
            } catch (Exception ignored) {
            }
            return CACHE;
        }

        public synchronized JSONObject get(String bookId) {
            return load().get(bookId);
        }

        public synchronized void put(String bookId, JSONObject info) {
            load().put(bookId, info);
            persist();
        }

        public synchronized void persist() {
            try {
                JSONObject root = new JSONObject();
                for (Map.Entry<String, JSONObject> e : load().entrySet()) {
                    root.put(e.getKey(), e.getValue());
                }
                FileOutputStream out = new FileOutputStream(file);
                out.write(root.toString().getBytes("UTF-8"));
                out.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 书源书的书号：lg + 16 位十六进制哈希，永不与番茄书号冲突。 */
    public static String bookId(String sourceName, String bookUrl) {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest((sourceName + "|" + bookUrl).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder("lg");
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "lg" + Integer.toHexString((sourceName + "|" + bookUrl).hashCode());
        }
    }

    public static boolean isLegadoId(String bookId) {
        return bookId != null && bookId.startsWith("lg") && bookId.length() > 4;
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        in.close();
        return new String(buf.toByteArray(), "UTF-8");
    }
}
