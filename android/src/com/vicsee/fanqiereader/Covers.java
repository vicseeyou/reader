package com.vicsee.fanqiereader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 封面：缓存（cacheDir/covers/<bookId>.jpg）+ 内存位图 + 异步下载。
 * 网络失败或没有封面时回退到按书名着色的占位图（与 Windows 版一致）。
 */
public class Covers {

    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final Map<String, Bitmap> MEM = new ConcurrentHashMap<>();

    private static final int[] PLACE_COLORS = {
            0xFFF5D5C8, 0xFFC8DCF5, 0xFFD8F0D0, 0xFFF2E6C4,
            0xFFE2D5F2, 0xFFF5D0E0, 0xFFD0E8E8, 0xFFE8E0D0};

    public static File coverFile(Context ctx, String bookId) {
        File dir = new File(ctx.getCacheDir(), "covers");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, (bookId == null ? "book" : bookId)
                .replaceAll("[^A-Za-z0-9_\\-]", "_") + ".jpg");
    }

    /** 按上限解码，省内存。 */
    private static Bitmap decode(File f, int maxW, int maxH) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int sample = 1;
            while (o.outWidth / sample > maxW * 2
                    || o.outHeight / sample > maxH * 2) {
                sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
        } catch (Exception e) {
            return null;
        }
    }

    /** 彩色占位图：底色按书名哈希挑，书名居中分两行。 */
    public static Bitmap placeholder(Context ctx, String title) {
        int w = 120;
        int h = 160;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        String t = title == null || title.trim().isEmpty() ? "书" : title.trim();
        int color = PLACE_COLORS[Math.abs(t.hashCode()) % PLACE_COLORS.length];
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setColor(Color.argb(60, 0, 0, 0));
        canvas.drawRect(0, 0, w, 4, paint);
        paint.setColor(Color.DKGRAY);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(15);
        String line1 = t.length() > 6 ? t.substring(0, 6) : t;
        String line2 = t.length() > 6 ? t.substring(6, Math.min(t.length(), 12)) : "";
        float cx = w / 2f;
        canvas.drawText(line1, cx, h / 2f - 6, paint);
        if (!line2.isEmpty()) canvas.drawText(line2, cx, h / 2f + 14, paint);
        return bmp;
    }

    /** 同步取封面（先内存、再磁盘、再网络下载落盘）。 */
    public static Bitmap getBitmap(Context ctx, String bookId, String url,
                                   String referer) {
        if (bookId != null && MEM.containsKey(bookId)) return MEM.get(bookId);
        File f = coverFile(ctx, bookId);
        Bitmap bmp = f.exists() ? decode(f, 200, 280) : null;
        if (bmp == null && url != null && !url.isEmpty()) {
            try {
                byte[] data = LegadoHttp.download(url, referer);
                if (data != null && data.length > 0) {
                    FileOutputStream out = new FileOutputStream(f);
                    out.write(data);
                    out.close();
                    bmp = decode(f, 200, 280);
                }
            } catch (Exception ignored) {
            }
        }
        if (bmp != null && bookId != null) MEM.put(bookId, bmp);
        return bmp;
    }

    /**
     * 异步绑定封面到 ImageView：
     * 有缓存立即显示，否则先放占位图，后台下载完回填（用 tag 防串位）。
     */
    public static void loadInto(Context ctx, final ImageView iv,
                                final String bookId, final String url,
                                final String referer, final String title) {
        final String tag = (bookId == null ? "" : bookId)
                + "|" + (url == null ? "" : url);
        iv.setTag(tag);
        Bitmap cached = bookId == null ? null : MEM.get(bookId);
        if (cached == null && bookId != null) {
            File f = coverFile(ctx, bookId);
            if (f.exists()) {
                cached = decode(f, 200, 280);
                if (cached != null) MEM.put(bookId, cached);
            }
        }
        if (cached != null) {
            iv.setImageBitmap(cached);
            return;
        }
        iv.setImageBitmap(placeholder(ctx, title));
        if (url == null || url.isEmpty()) return;
        POOL.execute(new Runnable() {
            @Override public void run() {
                final Bitmap bmp = getBitmap(ctx, bookId, url, referer);
                if (bmp == null) return;
                UI.post(new Runnable() {
                    @Override public void run() {
                        if (tag.equals(iv.getTag())) iv.setImageBitmap(bmp);
                    }
                });
            }
        });
    }
}
