package com.vicsee.fanqiereader;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个书源。内置番茄（走现有 Api）、速读谷（Legado CSS 规则）、七猫（原生接口）。
 * 自定义书源同样实现这套接口。
 */
public abstract class BookSource {

    public static class TocItem {
        public final String title;
        public final String url;

        public TocItem(String title, String url) {
            this.title = title;
            this.url = url;
        }
    }

    public String id = "";
    public String name = "";
    /** fanqie / legado / qimao */
    public String type = "";
    public boolean builtin;
    public boolean enabled = true;
    public JSONObject config = new JSONObject();

    public abstract List<String> genres();

    public abstract List<Api.BookInfo> recommend(String genre, int page) throws Exception;

    public abstract List<Api.BookInfo> search(String keyword, int page) throws Exception;

    public abstract List<TocItem> toc(String bookUrl) throws Exception;

    /** 按书源自己保存的章节引用取正文。 */
    public abstract String content(String chapterRef) throws Exception;

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            o.put("type", type);
            o.put("builtin", builtin);
            o.put("enabled", enabled);
            o.put("config", config);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 统一补齐多书源字段，子类只填书名 / 作者 / 地址。 */
    protected Api.BookInfo hit(String bookName, String author, String bookUrl) {
        Api.BookInfo b = new Api.BookInfo();
        b.bookName = bookName == null ? "" : bookName.trim();
        b.author = author == null ? "" : author.trim();
        b.bookUrl = bookUrl == null ? "" : bookUrl.trim();
        b.sourceId = id;
        b.bookId = "src:" + id + ":" + b.bookUrl;
        return b;
    }

    /** 把逗号 / 竖线 / 顿号分开的分类串并成标签。 */
    protected static List<String> splitTags(String value) {
        List<String> out = new ArrayList<>();
        if (value == null) return out;
        for (String part : value.split("[,，、|/\\s]+")) {
            String t = part.trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    public static boolean isFanqieId(String sourceId) {
        return sourceId == null || sourceId.isEmpty() || "fanqie".equals(sourceId);
    }
}
