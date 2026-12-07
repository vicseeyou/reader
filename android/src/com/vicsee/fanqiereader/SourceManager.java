package com.vicsee.fanqiereader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 书源的持久化与内置书源初始化。
 * 数据存在 SharedPreferences 的 reader/book_sources_v1，不依赖外部文件。
 */
public final class SourceManager {

    private static final String PREFS = "reader";
    private static final String KEY = "book_sources_v1";
    private static final String KEY_SEEDED = "book_sources_seeded_v1";

    private static final Object LOCK = new Object();
    private static final List<BookSource> sources = new ArrayList<>();
    private static SharedPreferences prefs;

    private SourceManager() {
    }

    public static void init(Context context) {
        synchronized (LOCK) {
            if (prefs != null) return;
            prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sources.clear();
            String saved = prefs.getString(KEY, "");
            if (saved != null && !saved.isEmpty()) {
                try {
                    JSONArray arr = new JSONArray(saved);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        BookSource s = create(o);
                        if (s != null) sources.add(s);
                    }
                } catch (Exception ignored) {
                }
            }
            if (sources.isEmpty()) seed(context);
            boolean hasFanqie = false;
            for (BookSource s : sources) {
                if ("fanqie".equals(s.id)) hasFanqie = true;
            }
            if (!hasFanqie) sources.add(0, new FanqieSource());
            prefs.edit().putBoolean(KEY_SEEDED, true).apply();
            persist();
        }
    }

    /** 首次启动：写入番茄 / 速读谷 / 七猫三个内置源。 */
    private static void seed(Context context) {
        sources.add(new FanqieSource());
        try {
            JSONObject sudugu = readAsset(context, "sources/sudugu.json");
            JSONObject raw = new JSONObject();
            raw.put("id", "sudugu");
            raw.put("name", sudugu.optString("bookSourceName", "速读谷"));
            raw.put("type", "legado");
            raw.put("builtin", true);
            raw.put("enabled", true);
            raw.put("config", sudugu);
            BookSource s = create(raw);
            if (s != null) sources.add(s);
        } catch (Exception ignored) {
        }
        try {
            JSONObject qimao = readAsset(context, "sources/qimao.json");
            JSONObject raw = new JSONObject();
            raw.put("id", "qimao");
            raw.put("name", qimao.optString("bookSourceName", "七猫"));
            raw.put("type", "qimao");
            raw.put("builtin", true);
            raw.put("enabled", true);
            raw.put("config", qimao);
            BookSource s = create(raw);
            if (s != null) sources.add(s);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject readAsset(Context context, String path) throws Exception {
        InputStream in = context.getAssets().open(path);
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            return new JSONObject(new String(buf.toByteArray(), "UTF-8"));
        } finally {
            in.close();
        }
    }

    private static BookSource create(JSONObject o) {
        String type = o.optString("type", "");
        boolean builtin = o.optBoolean("builtin", false);
        boolean enabled = o.optBoolean("enabled", true);
        if ("fanqie".equals(type) || "fanqie".equals(o.optString("id"))) {
            FanqieSource s = new FanqieSource();
            s.enabled = enabled;
            s.builtin = true;
            return s;
        }
        if ("qimao".equals(type)) {
            QimaoSource s = new QimaoSource(o, builtin, enabled);
            return s.supported() ? s : null;
        }
        if ("legado".equals(type)) {
            return new LegadoSource(o, builtin, enabled);
        }
        // 兼容直接导入的 Legado 源（没有外层 id/type 包装）
        if (o.has("ruleSearch") && o.has("bookSourceUrl")) {
            JSONObject wrapped = new JSONObject();
            try {
                wrapped.put("type", "legado");
                wrapped.put("builtin", false);
                wrapped.put("enabled", true);
                wrapped.put("config", o);
            } catch (Exception ignored) {
            }
            return new LegadoSource(wrapped, false, true);
        }
        return null;
    }

    public static List<BookSource> all() {
        synchronized (LOCK) {
            return new ArrayList<>(sources);
        }
    }

    public static List<BookSource> enabled() {
        List<BookSource> out = new ArrayList<>();
        synchronized (LOCK) {
            for (BookSource s : sources) {
                if (s.enabled) out.add(s);
            }
        }
        return out;
    }

    public static BookSource get(String id) {
        if (id == null) return null;
        synchronized (LOCK) {
            for (BookSource s : sources) {
                if (id.equals(s.id)) return s;
            }
        }
        return null;
    }

    public static boolean setEnabled(String id, boolean enabled) {
        synchronized (LOCK) {
            BookSource s = get(id);
            if (s == null) return false;
            s.enabled = enabled;
            persist();
            return true;
        }
    }

    public static boolean remove(String id) {
        synchronized (LOCK) {
            BookSource s = get(id);
            if (s == null || s.builtin) return false;
            sources.remove(s);
            persist();
            return true;
        }
    }

    /**
     * 导入一份书源 JSON（数组或单个对象；支持 Legado 格式和七猫 HTML+JS 格式）。
     * 返回成功添加 / 更新的书名源名称。
     */
    public static String addFromJson(String text) throws Exception {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) throw new Exception("内容为空");
        List<JSONObject> objects = new ArrayList<>();
        if (raw.startsWith("[")) {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) objects.add(o);
            }
        } else {
            objects.add(new JSONObject(raw));
        }
        if (objects.isEmpty()) throw new Exception("没有读到书源");

        List<String> added = new ArrayList<>();
        synchronized (LOCK) {
            for (JSONObject o : objects) {
                JSONObject wrapped = normalize(o);
                if (wrapped == null) {
                    throw new Exception("暂不支持这种书源：缺少 CSS 搜索规则或七猫签名配置");
                }
                String id = wrapped.optString("id", "");
                BookSource existed = get(id);
                if (existed != null) {
                    existed.config = wrapped.optJSONObject("config");
                    existed.name = wrapped.optString("name", existed.name);
                    existed.enabled = true;
                    added.add(existed.name + "（已更新）");
                } else {
                    BookSource s = create(wrapped);
                    if (s == null) throw new Exception("暂不支持这种书源");
                    sources.add(s);
                    added.add(s.name);
                }
            }
            persist();
        }
        return join(added, "、");
    }

    /** 把外部 JSON 统一成 {id,name,type,builtin,enabled,config}。 */
    private static JSONObject normalize(JSONObject o) {
        try {
            String type = o.optString("type", "");
            if (("legado".equals(type) || "qimao".equals(type) || "fanqie".equals(type))
                    && o.has("config")) {
                return o;
            }
            String html = o.optString("html", "");
            if (html.contains("sign_key") || html.contains("wtzw.com")) {
                JSONObject config = QimaoSource.fromLegado(o);
                String name = config.optString("bookSourceName", "七猫");
                JSONObject wrapped = new JSONObject();
                wrapped.put("id", "qimao_" + Http.md5(name + "|" + o.optString("bookSourceUrl"))
                        .substring(0, 8));
                wrapped.put("name", name);
                wrapped.put("type", "qimao");
                wrapped.put("builtin", false);
                wrapped.put("enabled", true);
                wrapped.put("config", config);
                return wrapped;
            }
            if (o.has("ruleSearch") && o.has("bookSourceUrl")) {
                String url = o.optString("bookSourceUrl", "");
                String name = o.optString("bookSourceName", "自定义书源");
                JSONObject wrapped = new JSONObject();
                wrapped.put("id", "legado_" + Http.md5(url + "|" + name).substring(0, 10));
                wrapped.put("name", name);
                wrapped.put("type", "legado");
                wrapped.put("builtin", false);
                wrapped.put("enabled", true);
                wrapped.put("config", o);
                return wrapped;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void persist() {
        if (prefs == null) return;
        JSONArray arr = new JSONArray();
        for (BookSource s : sources) arr.put(s.toJson());
        prefs.edit().putString(KEY, arr.toString()).apply();
    }

    public static String statusText() {
        List<BookSource> list = enabled();
        if (list.isEmpty()) return "没有启用的书源";
        StringBuilder sb = new StringBuilder();
        for (BookSource s : list) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s.name);
        }
        return "已启用 " + list.size() + " 个 · " + sb;
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }
}
