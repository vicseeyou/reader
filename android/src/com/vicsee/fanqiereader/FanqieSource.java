package com.vicsee.fanqiereader;

import java.util.ArrayList;
import java.util.List;

/** 番茄：搜索 / 推荐 / 目录 / 正文都走现有 Api 和 MobileApi，这里只作为书源列表里的占位。 */
public class FanqieSource extends BookSource {

    public FanqieSource() {
        id = "fanqie";
        name = "番茄书城";
        type = "fanqie";
        builtin = true;
    }

    @Override
    public List<String> genres() {
        return new ArrayList<>();
    }

    @Override
    public List<Api.BookInfo> recommend(String genre, int page) throws Exception {
        throw new Exception("番茄推荐由内置页面加载");
    }

    @Override
    public List<Api.BookInfo> search(String keyword, int page) throws Exception {
        throw new Exception("番茄搜索由内置页面加载");
    }

    @Override
    public List<TocItem> toc(String bookUrl) throws Exception {
        Api.Book b = Api.directory(bookUrl);
        List<TocItem> out = new ArrayList<>();
        for (Api.Chapter c : b.chapters) {
            out.add(new TocItem(c.title, c.itemId));
        }
        return out;
    }

    @Override
    public String content(String chapterRef) throws Exception {
        Api.Content c = Api.chapter(chapterRef, null);
        return c == null ? "" : c.text;
    }
}
